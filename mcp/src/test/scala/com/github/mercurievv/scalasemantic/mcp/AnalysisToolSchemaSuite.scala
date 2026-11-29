package com.github.mercurievv.scalasemantic.mcp

import com.github.mercurievv.scalasemantic.mcp.tools.ToolRegistry
import com.github.mercurievv.scalasemantic.mcp.protocol.McpServer
import com.github.mercurievv.scalasemantic.analysis.AnalysisContext
import com.github.mercurievv.scalasemantic.analysis.Analyzer
import com.github.mercurievv.scalasemantic.mcp.TestJsonOps.*
import com.github.mercurievv.scalasemantic.model.*
import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex
import com.github.mercurievv.scalasemantic.wire.AnalysisCodecs.given
import com.github.mercurievv.scalasemantic.wire.api.FileReferencesAnswer
import com.github.mercurievv.scalasemantic.wire.api.PcFallback
import com.github.mercurievv.scalasemantic.wire.api.PositionHit
import io.circe.Json

import java.nio.file.Path
import java.nio.file.Paths

/** The analysis tools' `outputSchema` (types in `AnalysisToolResults`, models via the `wire`
  * module) against their real answers, from this suite's own tool instances (never
  * `McpServer.handle`). An absent optional is an absent key on the wire — never an explicit `null`.
  */
class AnalysisToolSchemaSuite extends munit.FunSuite:

  // `structure` with a call graph over the whole repo takes 30-40s on a CI runner (munit default: 30s).
  override val munitTimeout: scala.concurrent.duration.Duration =
    scala.concurrent.duration.Duration(180, "s")

  private val root: Path = Paths.get(".")
  private val az = Analyzer(AnalysisContext(SemanticIndex.fromProject(".")))
  private val tools: List[Tool] = McpServer.toolsFor(az, root)
  private val Parts =
    SemSym.mainFile("ToolResultParts.scala")

  private def tool(name: String): Tool = tools.find(_.name == name).getOrElse(fail(s"no $name"))

  private def check(name: String, args: (String, TestJson.V)*): Json =
    val schema = tool(name).outputSchema.getOrElse(fail(s"$name has no outputSchema"))
    val res = tool(name).run(TestJson.obj(args*))
    assertEquals(SchemaConformance.violations(schema, res), Nil, TestJson.write(res).take(300))
    res

  private def file(fields: (String, TestJson.V)*): Json = TestJson.obj(fields*)

  private def hasNull(v: Json): Boolean =
    v.fold(
      true,
      _ => false,
      _ => false,
      _ => false,
      a => a.exists(hasNull),
      o => o.values.exists(hasNull)
    )

  /** The answer, skipping the test when the tool needs a presentation compiler this server lacks;
    * any other failure (including a schema violation) still fails the test.
    */
  private def unlessNoPc(outcome: scala.util.Try[Json]): Json =
    outcome.fold(
      e =>
        if Option(e.getMessage).exists(_.contains("presentation compiler")) then
          assume(false, e.getMessage)
          Json.Null
        else fail(String.valueOf(e.getMessage), e),
      identity
    )

  test("structure conforms: default, and detailed with graph and a path filter"):
    val plain = check("structure", "limit" -> 5)
    assert(plain("symbols").arr.nonEmpty)
    val rich = check(
      "structure",
      "limit" -> 5,
      "detailed" -> true,
      "graph" -> true,
      "dimension" -> "call",
      "pathFilter" -> "*mcp*"
    )
    assert(rich("symbols")(0).obj.contains("perDimension"))

  test("value_flow conforms: a traced binding, and nothing to trace"):
    val flow = check(
      "value_flow",
      "symbol" -> "com/github/mercurievv/scalasemantic/mcp/BatchTool.runOne().(call)"
    )
    assert(flow.obj.contains("root"))
    assertEquals(check("value_flow")("found").bool, false)

  test("smart_code_duplications conforms, with and without source"):
    val args = List("minSize" -> TestJson.num(40), "pathFilter" -> TestJson.str("*mcp/src/main*"))
    check("smart_code_duplications", args*)
    check("smart_code_duplications", (args :+ ("showSource" -> TestJson.bool(true)))*)

  test("source_ranges conforms: a slice, an unknown target and an empty range"):
    val res = check("source_ranges", "query" -> s"$Parts[1-5]")
    assertEquals(res("results")(0)("found").bool, true)
    val miss = check("source_ranges", "query" -> "no/such/File.scala[1-3]")
    assertEquals(miss("results")(0)("found").bool, false)
    check("source_ranges", "query" -> s"$Parts[90000-90001]")

  test("literal_tokens conforms, including a file that is missing (error present, no nulls)"):
    val res = check(
      "literal_tokens",
      "files" -> TestJson.arr(file("uri" -> Parts), file("uri" -> "no/such/File.scala"))
    )
    assert(res("files")(0)("literals").arr.nonEmpty)
    assert(!res("files")(0).obj.contains("error"), "error is absent on success, not null")
    assert(res("files")(1)("error").strOpt.isDefined)
    assert(!hasNull(res), "an absent optional is an absent key")

  test("contract_clauses conforms: a file with contracts, a file with none, a missing file"):
    val src =
      "object A:\n  def f(x: Int): Int =\n    require(x > 0)\n    x\n  .ensuring(_ > 0)\n"
    val res = check(
      "contract_clauses",
      "files" -> TestJson.arr(
        file("uri" -> "A.scala", "source" -> src),
        file("uri" -> Parts),
        file("uri" -> "no/such/File.scala")
      )
    )
    assert(!hasNull(res), "an absent optional is an absent key")

  test("resolve_references conforms, with a resolved range and a missing file"):
    val outcome = scala.util.Try(
      check(
        "resolve_references",
        "files" -> TestJson.arr(
          file("uri" -> Parts, "ranges" -> TestJson.arr(TestJson.arr(8, 14))),
          file("uri" -> "no/such/File.scala", "ranges" -> TestJson.arr(TestJson.arr(0, 1)))
        )
      )
    )
    val res = unlessNoPc(outcome)
    assert(res("files")(0)("references").arr.nonEmpty)
    assert(!hasNull(res), "an absent optional is an absent key")

  test("hole_context conforms (needs the presentation compiler; skipped without a classpath)"):
    val src = "object A:\n  def f(x: Int): String = ???\n"
    val outcome = scala.util.Try(
      check("hole_context", "uri" -> "A.scala", "line" -> 1, "character" -> 27, "source" -> src)
    )
    val res = unlessNoPc(outcome)
    assert(!hasNull(res), "an absent optional is an absent key")

  test("the models, encoded by the wire module, conform to the schemas the tools declare"):
    val refs = TypedTool.encode(
      ReferenceResult(
        List(
          FileReferences(
            "a.scala",
            List(Reference(1, 2, "n", "term", "use", false, None, None, List("m"))),
            0,
            None
          ),
          FileReferences("b.scala", Nil, 0, Some("no source"))
        )
      )
    )
    val hole = TypedTool.encode(
      HoleContextResult(
        found = false,
        why = Some("no hole"),
        hole = None,
        expected = Some(HoleExpected(None, "low", "why")),
        bindings = Nil,
        producers = Nil,
        givens = Nil,
        types = List(HoleType("s", "project", "sig", None)),
        omitted = HoleOmitted(0, 0, 0, 0)
      )
    )
    val lits = TypedTool.encode(
      LiteralResult(
        List(
          FileLiterals(
            "x",
            List(
              Literal(1, 2, "int", "1", None),
              Literal(3, 4, "int", "2", Some(Enclosing("val", "v", 3)))
            ),
            0,
            None
          )
        )
      )
    )
    List("resolve_references" -> refs, "hole_context" -> hole, "literal_tokens" -> lits).foreach:
      (name, wire) =>
        val schema = tool(name).outputSchema.getOrElse(fail(s"$name has no schema"))
        assertEquals(
          SchemaConformance.violations(schema, wire),
          Nil,
          TestJson.write(wire).take(300)
        )
        assert(!hasNull(wire), name)

  test("schemas stay small"):
    List(
      "structure",
      "value_flow",
      "smart_code_duplications",
      "source_ranges",
      "literal_tokens",
      "contract_clauses",
      "resolve_references",
      "hole_context"
    ).foreach: n =>
      val chars = TestJson.write(tool(n).outputSchema.getOrElse(fail(n))).length
      println(s"$n outputSchema: $chars chars")
      assert(chars < 4000, s"$n schema is $chars chars")

  private val AnalysisTools = List(
    "type_at_position",
    "resolve_references",
    "literal_tokens",
    "contract_clauses",
    "hole_context",
    "structure",
    "value_flow",
    "smart_code_duplications",
    "search_text"
  )

  test("analysis tools derive their outputSchema from their result type (TypedTool.of)"):
    // ToolRegistry.all is the tool list before McpServer attaches any hand-written schema.
    val raw = ToolRegistry.all(az, root)
    AnalysisTools.foreach: n =>
      assert(raw.find(_.name == n).flatMap(_.outputSchema).isDefined, s"$n has no derived schema")

  test("the schemas of the PC-fallback answers declare the pcFallback fields"):
    List("type_at_position", "resolve_references", "hole_context").foreach: n =>
      val s = TestJson.write(tool(n).outputSchema.getOrElse(fail(n)))
      assert(s.contains("\"pcFallbackHint\""), s"$n: ${s.take(300)}")

  test("type_at_position: the PC-fallback marks come from PcFallback, after the hit's own fields"):
    val hit = PositionHit("a/B#", "B", "B")
    assertEquals(
      TestJson.write(TypedTool.encode(PcFallback.Plain(hit))),
      """{"symbol":"a/B#","name":"B","type":"B"}"""
    )
    assertEquals(
      TestJson.write(TypedTool.encode(PcFallback.Marked(hit, "hint"))),
      """{"symbol":"a/B#","name":"B","type":"B","pcFallback":true,"pcFallbackHint":"hint"}"""
    )

  test("resolve_references: an answer says whether its file was checked"):
    val refs = FileReferences("a.scala", Nil, 0, None)
    assert(FileReferencesAnswer.Checked(PcFallback.Plain(refs)).checked)
    assert(!FileReferencesAnswer.noPresentationCompiler("a.scala").checked)

  private def response(name: String, args: Json): Json =
    val req = TestJson.obj(
      "jsonrpc" -> "2.0",
      "id" -> 1,
      "method" -> "tools/call",
      "params" -> TestJson.obj("name" -> name, "arguments" -> args)
    )
    McpServer.handle(req, tools).getOrElse(fail("no response"))

  test("analysis tools: bad arguments are isError results, never protocol errors"):
    List(
      "type_at_position" -> TestJson.obj("uri" -> "", "line" -> 0, "character" -> 0),
      "resolve_references" -> TestJson.obj("files" -> TestJson.arr()),
      "literal_tokens" -> TestJson.obj("files" -> TestJson.arr()),
      "contract_clauses" -> TestJson.obj("files" -> TestJson.arr()),
      "hole_context" -> TestJson.obj("uri" -> "", "line" -> 0, "character" -> 0),
      "structure" -> TestJson.obj("limit" -> 0),
      "value_flow" -> TestJson.obj("symbol" -> Parts, "maxDepth" -> 0),
      "smart_code_duplications" -> TestJson.obj("minSize" -> 0),
      "search_text" -> TestJson.obj("query" -> "(", "regex" -> true)
    ).foreach { (name, args) =>
      val r = response(name, args)
      assert(r.obj.get("error").isEmpty, s"$name: ${TestJson.write(r)}")
      assertEquals(r("result")("isError").bool, true, name)
      assert(r("result")("content")(0)("text").str.startsWith("error: "), name)
    }

  test("analysis tools: a failure's text is unchanged by typing the result"):
    def text(name: String, args: Json): String =
      response(name, args)("result")("content")(0)("text").str
    assertEquals(
      text("resolve_references", TestJson.obj("files" -> TestJson.arr())),
      "error: resolve_references: `files` must hold at least one {uri, ranges} object"
    )
    assertEquals(
      text("literal_tokens", TestJson.obj("files" -> TestJson.arr())),
      "error: literal_tokens: `files` must hold at least one {uri} object"
    )
    assertEquals(
      text("contract_clauses", TestJson.obj("files" -> TestJson.arr())),
      "error: contract_clauses: `files` must hold at least one {uri} object"
    )
    assert(
      text("search_text", TestJson.obj("query" -> "(", "regex" -> true))
        .startsWith("error: invalid regex '(': ")
    )
