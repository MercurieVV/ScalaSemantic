package com.github.mercurievv.scalasemantic.mcp

import com.github.mercurievv.scalasemantic.mcp.tools.ToolRegistry
import com.github.mercurievv.scalasemantic.mcp.protocol.McpServer
import com.github.mercurievv.scalasemantic.analysis.AnalysisContext
import com.github.mercurievv.scalasemantic.analysis.Analyzer
import com.github.mercurievv.scalasemantic.mcp.TestJsonOps.*
import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex
import com.github.mercurievv.scalasemantic.wire.api.IndexCoverage
import com.github.mercurievv.scalasemantic.wire.api.WorkspaceRootResult
import io.circe.Json

import java.nio.file.Path
import java.nio.file.Paths

/** The workspace and meta tools (`set_workspace_root`, `refresh_workspace`, `get_workspace_root`,
  * `output_schema`, `batch`) as typed tools. Tools come from this suite's own `toolsFor`, and no
  * call here switches the active workspace root.
  */
class WorkspaceToolSchemaSuite extends munit.FunSuite:

  private val root: Path = Paths.get(".")
  private val tools: List[Tool] =
    McpServer.toolsFor(Analyzer(AnalysisContext(SemanticIndex.fromProject("."))), root)
  private def tool(name: String): Tool = tools.find(_.name == name).getOrElse(fail(s"no $name"))
  private def schemaOf(name: String): Json =
    tool(name).outputSchema.getOrElse(fail(s"$name has no outputSchema"))
  private def conforms(name: String, res: Json): Unit =
    assertEquals(
      SchemaConformance.violations(schemaOf(name), res),
      Nil,
      TestJson.write(res).take(300)
    )

  private val WorkspaceTools =
    List("set_workspace_root", "refresh_workspace", "get_workspace_root", "output_schema", "batch")

  test("every tool is typed: each one declares an outputSchema"):
    assertEquals(tools.filter(_.outputSchema.isEmpty).map(_.name), Nil)

  test("get_workspace_root conforms and keeps the coverage triple"):
    val res = tool("get_workspace_root").run(TestJson.obj())
    conforms("get_workspace_root", res)
    assert(res.obj.contains("root"), TestJson.write(res))
    assertEquals(res("coverage").obj.keySet.toSet, Set("sources", "indexed", "unindexed"))

  test("set_workspace_root and refresh_workspace declare the index they loaded"):
    val loaded =
      Set("root", "classpath", "semanticdbFileCount", "semanticdbNewestMtime", "coverage")
    List("set_workspace_root", "refresh_workspace").foreach: n =>
      val props = schemaOf(n)("properties").obj.keySet.toSet
      assert(loaded.subsetOf(props), s"$n: $props")
    val refresh = schemaOf("refresh_workspace")("properties").obj
    assert(refresh.contains("compileOutput") && refresh.contains("compileError"))

  test("a workspace answer keeps its wire order and leaves absent fields out"):
    val coverage = IndexCoverage(2, 1, List("A.scala"))
    val set =
      WorkspaceRootResult(
        "/r",
        Some(true),
        Some("cp.json"),
        Some(3),
        Some("t"),
        coverage,
        None,
        None
      )
    assertEquals(
      TypedTool.encode(set).noSpaces,
      """{"root":"/r","cached":true,"classpath":"cp.json","semanticdbFileCount":3,""" +
        """"semanticdbNewestMtime":"t","coverage":{"sources":2,"indexed":1,"unindexed":["A.scala"]}}"""
    )
    conforms("set_workspace_root", TypedTool.encode(set))
    val failedCompile = WorkspaceRootResult("/r", None, None, None, None, coverage, None, Some("x"))
    assertEquals(
      TypedTool.encode(failedCompile).noSpaces,
      """{"root":"/r","coverage":{"sources":2,"indexed":1,"unindexed":["A.scala"]},"compileError":"x"}"""
    )
    conforms("refresh_workspace", TypedTool.encode(failedCompile))

  test("output_schema conforms for one tool and for every tool"):
    conforms("output_schema", tool("output_schema").run(TestJson.obj("tool" -> "find_symbol")))
    conforms("output_schema", tool("output_schema").run(TestJson.obj()))

  test("batch conforms with an ok call and a failed one"):
    val res = tool("batch").run(
      TestJson.obj(
        "calls" -> TestJson.arr(
          TestJson.obj(
            "tool" -> "find_symbol",
            "args" -> TestJson.obj("query" -> "Analyzer", "limit" -> 1)
          ),
          TestJson.obj("tool" -> "no_such_tool")
        )
      )
    )
    conforms("batch", res)
    assertEquals(res("results").arr.toList.map(_("ok").bool), List(true, false))

  private def errorText(name: String, args: Json): String =
    val req = TestJson.obj(
      "jsonrpc" -> "2.0",
      "id" -> 1,
      "method" -> "tools/call",
      "params" -> TestJson.obj("name" -> name, "arguments" -> args)
    )
    val r = McpServer.handle(req, tools).getOrElse(fail("no response"))
    assert(r.obj.get("error").isEmpty, s"$name: ${TestJson.write(r)}")
    assertEquals(r("result")("isError").bool, true, s"$name: ${TestJson.write(r)}")
    r("result")("content")(0)("text").str

  test("workspace: a bad argument is an isError result, never a protocol error"):
    val missing = "/no/such/scalasemantic/dir"
    val aFile = root.toAbsolutePath.normalize.resolve("build.mill").toString
    assertEquals(
      errorText("set_workspace_root", TestJson.obj("path" -> "  ")),
      "error: path parameter cannot be empty"
    )
    assertEquals(
      errorText("set_workspace_root", TestJson.obj("path" -> missing)),
      s"error: Path does not exist: $missing"
    )
    assertEquals(
      errorText("set_workspace_root", TestJson.obj("path" -> aFile)),
      s"error: Path is not a directory: $aFile"
    )
    assertEquals(
      errorText("refresh_workspace", TestJson.obj("path" -> missing)),
      s"error: Path does not exist: $missing"
    )
    assert(errorText("output_schema", TestJson.obj("tool" -> "nope")).contains("nope"))
    assert(
      errorText("set_workspace_root", TestJson.obj()).startsWith("error: set_workspace_root: ")
    )
    val tooMany = TestJson.arrOf(List.fill(21)(TestJson.obj("tool" -> "get_workspace_root")))
    assertEquals(
      errorText("batch", TestJson.obj("calls" -> tooMany)),
      "error: at most 20 calls per batch (got 21)"
    )
    val notArray = errorText("batch", TestJson.obj("calls" -> "x"))
    assert(notArray.startsWith("error: ") && notArray.contains("calls"), notArray)

  test("the workspace and meta tools sit outside ToolRegistry.all"):
    val raw = ToolRegistry.all(Analyzer(AnalysisContext(SemanticIndex.fromProject("."))), root)
    assertEquals(raw.map(_.name).filter(WorkspaceTools.contains), Nil)
