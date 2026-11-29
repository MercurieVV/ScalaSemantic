package com.github.mercurievv.scalasemantic.mcp

import com.github.mercurievv.scalasemantic.mcp.protocol.McpServer
import com.github.mercurievv.scalasemantic.analysis.AnalysisContext
import com.github.mercurievv.scalasemantic.analysis.Analyzer
import com.github.mercurievv.scalasemantic.mcp.TestJsonOps.*
import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex
import com.github.mercurievv.scalasemantic.wire.api.*
import io.circe.Json

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** The position/source tools build their JSON with shared helpers; their `outputSchema` comes from
  * the types in `SourceToolResults`. These tests run the real tools (this suite's own instances,
  * never `McpServer.handle`) and check every answer against the declared schema.
  */
class SourceToolSchemaSuite extends munit.FunSuite:

  private val root: Path = Paths.get(".")
  private val tools: List[Tool] =
    McpServer.toolsFor(Analyzer(AnalysisContext(SemanticIndex.fromProject("."))), root)
  private val Parts =
    SemSym.mainFile("ToolResultParts.scala")
  private val NotFoundSym = SemSym.typeOf[NotFoundResult]

  private def tool(name: String): Tool = tools.find(_.name == name).getOrElse(fail(s"no $name"))

  private def check(name: String, args: (String, TestJson.V)*): Json =
    val t = tool(name)
    val schema = t.outputSchema.getOrElse(fail(s"$name has no outputSchema"))
    val res = t.run(TestJson.obj(args*))
    assertEquals(SchemaConformance.violations(schema, res), Nil, TestJson.write(res).take(300))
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
    assert(hit.obj.contains("symbol") || hit.obj.get("found").contains(TestJson.bool(false)))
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
    val s = TestJson.write(tool("symbol_source").outputSchema.getOrElse(fail("no schema")))
    assert(!s.contains("candidates"), s.take(400))
    assert(s.contains("\"found\""), s.take(400))

  test("document_outline's schema is recursive through a $ref into $defs"):
    val s = TestJson.write(tool("document_outline").outputSchema.getOrElse(fail("no schema")))
    assert(s.contains("$defs") && s.contains("$ref"), s.take(400))

  test("schemas stay small (they ship in the on-demand output_schema resource)"):
    List("type_at_position", "search_text", "document_outline", "annotated_source").foreach: n =>
      val chars = TestJson.write(tool(n).outputSchema.getOrElse(fail(n))).length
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
    val req = TestJson.obj(
      "jsonrpc" -> "2.0",
      "id" -> 1,
      "method" -> "tools/call",
      "params" -> TestJson.obj("name" -> name, "arguments" -> args)
    )
    McpServer.handle(req, tools).getOrElse(fail("no response"))

  test("a typed tool's Left(ToolFailure) is an isError result carrying the plain message"):
    val failing = TypedTool.of[SourceRangesArgs, SourceRangesResult]("failing", "always fails")(_ =>
      Left(ToolFailure("boom: no such thing"))
    )
    val raised = intercept[RuntimeException](failing.run(TestJson.obj("query" -> "x")))
    assertEquals(raised.getMessage, "boom: no such thing")
    // …and through the server, a real tool's Left is an error result with exactly that text.
    val r = response(tools, "source_ranges", TestJson.obj("query" -> "Foo.scala[oops"))
    assertEquals(r("result")("isError").bool, true)
    assert(
      r("result")("content")(0)("text").str.startsWith("error: source_ranges: "),
      TestJson.write(r)
    )

  test("source tools: bad arguments are isError results, never protocol errors"):
    List(
      "source_ranges" -> TestJson.obj("query" -> "Foo.scala[oops"),
      "document_outline" -> TestJson.obj("uri" -> Parts, "maxDepth" -> 0),
      "source_around_position" -> TestJson.obj("file" -> Parts, "line" -> -1, "column" -> 0),
      "annotated_source" -> TestJson.obj("uri" -> ""),
      "symbol_source" -> TestJson.obj("symbol" -> 5)
    ).foreach { (name, args) =>
      val r = response(tools, name, args)
      assert(r.obj.get("error").isEmpty, s"$name: ${TestJson.write(r)}")
      assertEquals(r("result")("isError").bool, true, name)
      assert(r("result")("content")(0)("text").str.startsWith("error: "), name)
    }

  test("empty index → typed result carries emptyIndexHint"):
    val tmp = Files.createTempDirectory("empty-index").nn
    try
      val empty =
        McpServer.toolsFor(Analyzer(AnalysisContext(SemanticIndex.fromProject(tmp.toString))), tmp)
      List(
        "document_outline" -> TestJson.obj("uri" -> "Missing.scala"),
        "annotated_source" -> TestJson.obj("uri" -> "Missing.scala"),
        "symbol_source" -> TestJson.obj("symbol" -> "no/such/Symbol#"),
        "source_around_position" -> TestJson.obj(
          "file" -> "Missing.scala",
          "line" -> 1,
          "column" -> 1
        ),
        "source_ranges" -> TestJson.obj("query" -> "Missing.scala[1-2]")
      ).foreach { (name, args) =>
        val t = empty.find(_.name == name).getOrElse(fail(s"no $name"))
        val res = t.run(args)
        assert(res.obj.contains("indexEmptyHint"), s"$name: ${TestJson.write(res).take(300)}")
        val schema = t.outputSchema.getOrElse(fail(s"$name has no outputSchema"))
        assertEquals(SchemaConformance.violations(schema, res), Nil, name)
      }
    finally
      val _ = Files.deleteIfExists(tmp)
