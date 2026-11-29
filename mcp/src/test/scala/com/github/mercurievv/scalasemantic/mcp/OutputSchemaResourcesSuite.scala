package com.github.mercurievv.scalasemantic.mcp

import com.github.mercurievv.scalasemantic.analysis.AnalysisContext
import com.github.mercurievv.scalasemantic.analysis.Analyzer
import com.github.mercurievv.scalasemantic.mcp.TestJsonOps.*
import com.github.mercurievv.scalasemantic.mcp.protocol.McpServer
import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex
import io.circe.Json

import java.nio.file.Path
import java.nio.file.Paths

/** Output schemas are served on demand (resources + `output_schema` tool), not in `tools/list`.
  * `outputSchema` in the catalog and `structuredContent` in results are opt-in.
  */
class OutputSchemaResourcesSuite extends munit.FunSuite:

  private val root: Path = Paths.get(".")
  private val tools: List[Tool] =
    McpServer.toolsFor(Analyzer(AnalysisContext(SemanticIndex.fromProject("."))), root)
  private val typed = List(
    "find_symbol",
    "find_usages",
    "method_signature",
    "class_hierarchy",
    "find_overloads",
    "members",
    "resolve_implicits",
    "call_path",
    "method_call_hierarchy",
    "trace_implicit_chain",
    "type_at_position",
    "search_text",
    "document_outline",
    "annotated_source",
    "symbol_source",
    "source_around_position",
    "rename_plan",
    "batch_rename_plan",
    "move_plan",
    "extract_method_plan",
    "structure",
    "value_flow",
    "smart_code_duplications",
    "source_ranges",
    "literal_tokens",
    "contract_clauses",
    "resolve_references",
    "hole_context"
  )
  // Typed too, but outside ToolRegistry.all. The resources read the finished tool list, so they serve
  // every schema; the output_schema tool and batch are built over the list without themselves.
  private val workspace = List("set_workspace_root", "get_workspace_root", "refresh_workspace")
  private val served = typed ++ workspace
  private val meta = List("output_schema", "batch")
  private val Loc = "com/github/mercurievv/scalasemantic/mcp/tools/ToolResults.loc()."

  private def rpc(method: String, params: Json, structured: Boolean = false): Json =
    McpServer
      .handle(
        TestJson.obj("jsonrpc" -> "2.0", "id" -> 1, "method" -> method, "params" -> params),
        tools,
        (_, _) => (),
        structured
      )
      .getOrElse(fail(s"no response to $method"))

  private def schemaOf(name: String): Json =
    tools.find(_.name == name).flatMap(_.outputSchema).getOrElse(fail(s"$name has no schema"))

  test("default: tools/list carries no outputSchema, tools/call no structuredContent"):
    val listed = rpc("tools/list", TestJson.obj())("result")("tools").arr.toList
    assert(listed.forall(!_.obj.contains("outputSchema")))
    val res = rpc(
      "tools/call",
      TestJson.obj("name" -> "find_symbol", "arguments" -> TestJson.obj("query" -> "Analyzer"))
    )("result")
    assert(!res.obj.contains("structuredContent"))
    assert(res("content")(0)("text").str.nonEmpty)

  test(
    "opt-in: tools/list advertises outputSchema for typed tools and calls add structuredContent"
  ):
    val listed = rpc("tools/list", TestJson.obj(), structured = true)("result")("tools").arr.toList
    assertEquals(
      listed.filter(_.obj.contains("outputSchema")).map(_("name").str).toSet,
      (served ++ meta).toSet
    )
    val res = rpc(
      "tools/call",
      TestJson.obj("name" -> "find_symbol", "arguments" -> TestJson.obj("query" -> "Analyzer")),
      structured = true
    )("result")
    assertEquals(res("structuredContent"), TestJson.read(res("content")(0)("text").str))

  test("initialize advertises the resources capability"):
    val caps = rpc("initialize", TestJson.obj())("result")("capabilities")
    assert(caps.obj.contains("tools") && caps.obj.contains("resources"))

  test("resources/templates/list exposes the per-tool template; resources/list the `all` bundle"):
    val template = rpc("resources/templates/list", TestJson.obj())("result")("resourceTemplates")(0)
    assertEquals(template("uriTemplate").str, "scalasemantic://output-schema/{tool}")
    val resource = rpc("resources/list", TestJson.obj())("result")("resources")(0)
    assertEquals(resource("uri").str, OutputSchemaResources.AllUri)

  test("resources/read returns one tool's schema"):
    val res =
      rpc(
        "resources/read",
        TestJson.obj("uri" -> (OutputSchemaResources.UriPrefix + "find_usages"))
      )
    val content = res("result")("contents")(0)
    assertEquals(content("mimeType").str, "application/json")
    assertEquals(TestJson.read(content("text").str), schemaOf("find_usages"))

  test("resources/read `all` returns every typed tool's schema keyed by name"):
    val res = rpc("resources/read", TestJson.obj("uri" -> OutputSchemaResources.AllUri))
    val all = TestJson.read(res("result")("contents")(0)("text").str)
    assertEquals(all.obj.keySet.toSet, (served ++ meta).toSet)
    (served ++ meta).foreach(n => assertEquals(all(n), schemaOf(n)))

  test("resources/read of an unknown tool or uri is a -32002 error naming the typed tools"):
    val missing =
      rpc("resources/read", TestJson.obj("uri" -> (OutputSchemaResources.UriPrefix + "nope")))
    assertEquals(missing("error")("code").num.toInt, -32002)
    assert(missing("error")("message").str.contains("find_usages"))
    val foreign = rpc("resources/read", TestJson.obj("uri" -> "file:///etc/passwd"))
    assertEquals(foreign("error")("code").num.toInt, -32002)

  test("output_schema tool: one tool by name, all without argument, error for unknown"):
    val tool = tools.find(_.name == "output_schema").getOrElse(fail("no output_schema tool"))
    assertEquals(tool.run(TestJson.obj("tool" -> "method_signature")), schemaOf("method_signature"))
    assertEquals(tool.run(TestJson.obj()).obj.keySet.toSet, served.toSet)
    val e = intercept[Throwable](tool.run(TestJson.obj("tool" -> "nope")))
    assert(e.getMessage.contains("nope"))

  test("the lean default keeps tools/list small: output_schema adds one short definition"):
    val withTool = TestJson.write(rpc("tools/list", TestJson.obj())("result")("tools")).length
    val own = tools
      .find(_.name == "output_schema")
      .map(t =>
        TestJson
          .write(
            TestJson
              .obj("name" -> t.name, "description" -> t.description, "inputSchema" -> t.inputSchema)
          )
          .length
      )
    assert(own.exists(_ < 600), s"output_schema definition is $own chars")
    println(s"tools/list default: $withTool chars; output_schema definition: ${own.getOrElse(-1)}")

  test("find_usages result is still served and conforms when structured output is on"):
    val res = rpc(
      "tools/call",
      TestJson
        .obj("name" -> "find_usages", "arguments" -> TestJson.obj("symbol" -> Loc, "limit" -> 2)),
      structured = true
    )("result")
    assertEquals(
      SchemaConformance.violations(schemaOf("find_usages"), res("structuredContent")),
      Nil
    )
