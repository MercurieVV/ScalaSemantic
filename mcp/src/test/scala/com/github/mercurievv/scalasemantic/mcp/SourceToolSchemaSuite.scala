package com.github.mercurievv.scalasemantic.mcp

import com.github.mercurievv.scalasemantic.analysis.AnalysisContext
import com.github.mercurievv.scalasemantic.analysis.Analyzer
import com.github.mercurievv.scalasemantic.mcp.JOps.*
import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex
import com.github.mercurievv.scalasemantic.wire.api.*
import io.circe.Json

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** The position/source tools build their JSON with shared helpers; their `outputSchema` comes from
  * the types in `SourceToolResults`. These tests run the real tools (this suite's own instances,
  * never `Mcp.handle`) and check every answer against the declared schema.
  */
class SourceToolSchemaSuite extends munit.FunSuite:

  private val root: Path = Paths.get(".")
  private val tools: List[Tool] =
    Mcp.toolsFor(Analyzer(AnalysisContext(SemanticIndex.fromProject("."))), root)
  private val Parts =
    SemSym.mainFile("ToolResultParts.scala")
  private val NotFoundSym = SemSym.typeOf[NotFoundResult]

  private def tool(name: String): Tool = tools.find(_.name == name).getOrElse(fail(s"no $name"))

  private def check(name: String, args: (String, J.V)*): Json =
    val t = tool(name)
    val schema = t.outputSchema.getOrElse(fail(s"$name has no outputSchema"))
    val res = t.run(J.obj(args*))
    assertEquals(SchemaConformance.violations(schema, res), Nil, J.write(res).take(300))
    res

  test("every source/position tool declares an outputSchema"):
    List(
      "type_at_position",
      "search_text",
      "document_outline",
      "annotated_source",
      "symbol_source",
      "source_around_position",
      "source_ranges"
    ).foreach(n => assert(tool(n).outputSchema.isDefined, n))

  test("type_at_position: a hit and a miss conform"):
    val hit =
      check("type_at_position", "uri" -> Parts, "line" -> 8, "character" -> 17)
    assert(hit.obj.contains("symbol") || hit.obj.get("found").contains(J.bool(false)))
    val miss = check("type_at_position", "uri" -> Parts, "line" -> 9000, "character" -> 0)
    assertEquals(miss("found").bool, false)

  test("search_text conforms, with hits and with none"):
    val some = check("search_text", "query" -> "NotFoundResult", "limit" -> 5)
    assert(some("hits").arr.nonEmpty)
    val none = check("search_text", "query" -> ("no_such_text" + "_anywhere_zz9"))
    assertEquals(none("hits").arr.size, 0)

  test("document_outline conforms: whole file, narrowed, and unknown uri"):
    val whole = check("document_outline", "uri" -> Parts)
    assert(whole("outline").arr.nonEmpty)
    check("document_outline", "uri" -> Parts, "query" -> "Lookup", "maxDepth" -> 1)
    assertEquals(check("document_outline", "uri" -> "no/such/File.scala")("found").bool, false)

  test("annotated_source conforms in every format, and for an unknown uri"):
    List("annotated", "compilable", "plain", "diff").foreach(f =>
      check("annotated_source", "uri" -> Parts, "format" -> f)
    )
    check("annotated_source", "uri" -> Parts, "annotationsOnly" -> true, "symbols" -> true)
    assertEquals(check("annotated_source", "uri" -> "no/such/File.scala")("found").bool, false)

  test("symbol_source conforms: found, FQN with note-free answer, and not found"):
    val found = check("symbol_source", "symbol" -> NotFoundSym)
    assert(found("source").str.nonEmpty)
    check("symbol_source", "symbol" -> "no/such/Symbol#")

  test("source_around_position conforms: inside a definition and for an unknown file"):
    check("source_around_position", "file" -> Parts, "line" -> 9, "column" -> 5)
    check("source_around_position", "file" -> "no/such/File.scala", "line" -> 1, "column" -> 1)

  test("symbol_source's schema lists only what it answers: no candidates alternative"):
    val s = J.write(tool("symbol_source").outputSchema.getOrElse(fail("no schema")))
    assert(!s.contains("candidates"), s.take(400))
    assert(s.contains("\"found\""), s.take(400))

  test("document_outline's schema is recursive through a $ref into $defs"):
    val s = J.write(tool("document_outline").outputSchema.getOrElse(fail("no schema")))
    assert(s.contains("$defs") && s.contains("$ref"), s.take(400))

  test("schemas stay small (they ship in the on-demand output_schema resource)"):
    List("type_at_position", "search_text", "document_outline", "annotated_source").foreach: n =>
      val chars = J.write(tool(n).outputSchema.getOrElse(fail(n))).length
      println(s"$n outputSchema: $chars chars")
      assert(chars < 3500, s"$n schema is $chars chars")

  test("source_ranges conforms: a slice, a bad range and an unresolved target in one query"):
    val res = check("source_ranges", "query" -> s"$Parts[9-12;0-0];no.such.Target[1-2]")
    val found = res("results").arr.map(_("found").bool).toList
    assertEquals(found, List(true, false, false))

  test("source_ranges: an unresolved target does not fail the others"):
    val res = check("source_ranges", "query" -> s"no/such/File.scala[1-2];$Parts[1-1]")
    assertEquals(res("results").arr.map(_("found").bool).toList, List(false, true))

  private def response(tools: List[Tool], name: String, args: Json): Json =
    val req = J.obj(
      "jsonrpc" -> "2.0",
      "id" -> 1,
      "method" -> "tools/call",
      "params" -> J.obj("name" -> name, "arguments" -> args)
    )
    Mcp.handle(req, tools).getOrElse(fail("no response"))

  test("a typed tool's Left(ToolFailure) is an isError result carrying the plain message"):
    val failing = TypedTool.of[SourceRangesArgs, SourceRangesResult]("failing", "always fails")(_ =>
      Left(ToolFailure("boom: no such thing"))
    )
    val raised = intercept[RuntimeException](failing.run(J.obj("query" -> "x")))
    assertEquals(raised.getMessage, "boom: no such thing")
    // …and through the server, a real tool's Left is an error result with exactly that text.
    val r = response(tools, "source_ranges", J.obj("query" -> "Foo.scala[oops"))
    assertEquals(r("result")("isError").bool, true)
    assert(r("result")("content")(0)("text").str.startsWith("error: source_ranges: "), J.write(r))

  test("source tools: bad arguments are isError results, never protocol errors"):
    List(
      "source_ranges" -> J.obj("query" -> "Foo.scala[oops"),
      "document_outline" -> J.obj("uri" -> Parts, "maxDepth" -> 0),
      "source_around_position" -> J.obj("file" -> Parts, "line" -> -1, "column" -> 0),
      "annotated_source" -> J.obj("uri" -> ""),
      "symbol_source" -> J.obj("symbol" -> 5)
    ).foreach { (name, args) =>
      val r = response(tools, name, args)
      assert(r.obj.get("error").isEmpty, s"$name: ${J.write(r)}")
      assertEquals(r("result")("isError").bool, true, name)
      assert(r("result")("content")(0)("text").str.startsWith("error: "), name)
    }

  test("empty index → typed result carries emptyIndexHint"):
    val tmp = Files.createTempDirectory("empty-index").nn
    try
      val empty =
        Mcp.toolsFor(Analyzer(AnalysisContext(SemanticIndex.fromProject(tmp.toString))), tmp)
      List(
        "document_outline" -> J.obj("uri" -> "Missing.scala"),
        "annotated_source" -> J.obj("uri" -> "Missing.scala"),
        "symbol_source" -> J.obj("symbol" -> "no/such/Symbol#"),
        "source_around_position" -> J.obj("file" -> "Missing.scala", "line" -> 1, "column" -> 1),
        "source_ranges" -> J.obj("query" -> "Missing.scala[1-2]")
      ).foreach { (name, args) =>
        val t = empty.find(_.name == name).getOrElse(fail(s"no $name"))
        val res = t.run(args)
        assert(res.obj.contains("indexEmptyHint"), s"$name: ${J.write(res).take(300)}")
        val schema = t.outputSchema.getOrElse(fail(s"$name has no outputSchema"))
        assertEquals(SchemaConformance.violations(schema, res), Nil, name)
      }
    finally
      val _ = Files.deleteIfExists(tmp)
