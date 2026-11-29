package com.github.mercurievv.scalasemantic.mcp

import com.github.mercurievv.scalasemantic.analysis.AnalysisContext
import com.github.mercurievv.scalasemantic.analysis.Analyzer
import com.github.mercurievv.scalasemantic.mcp.TestJsonOps.*
import com.github.mercurievv.scalasemantic.mcp.protocol.McpServer
import com.github.mercurievv.scalasemantic.mcp.tools.ToolRegistry
import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex
import com.github.mercurievv.scalasemantic.wire.api.*
import io.circe.Json

import java.nio.file.Path
import java.nio.file.Paths

/** The edit-plan tools' `outputSchema` (types in `PlanToolResults`) against their real answers,
  * from this suite's own tool instances (never `McpServer.handle`).
  */
class PlanToolSchemaSuite extends munit.FunSuite:

  private val root: Path = Paths.get(".")
  private val az = Analyzer(AnalysisContext(SemanticIndex.fromProject(".")))
  private val tools: List[Tool] = McpServer.toolsFor(az, root)
  private val Parts =
    SemSym.mainFile("ToolResultParts.scala")
  private val Sym = SemSym.typeOf[NotFoundResult]

  private def check(name: String, args: (String, TestJson.V)*): Json =
    val t = tools.find(_.name == name).getOrElse(fail(s"no $name"))
    val schema = t.outputSchema.getOrElse(fail(s"$name has no outputSchema"))
    val res = t.run(TestJson.obj(args*))
    assertEquals(SchemaConformance.violations(schema, res), Nil, TestJson.write(res).take(300))
    res

  test("rename_plan conforms, also for a symbol with no occurrences"):
    val res = check("rename_plan", "symbol" -> Sym, "newName" -> "NotFoundOut")
    assert(res("editCount").num > 0)
    check("rename_plan", "symbol" -> "no/such/Symbol#", "newName" -> "Other")

  test("batch_rename_plan conforms: clean batch and one with overlapping edits"):
    def req(s: String, n: String) = TestJson.obj("symbol" -> s, "newName" -> n)
    val clean = check("batch_rename_plan", "renames" -> TestJson.arr(req(Sym, "A")))
    assertEquals(clean("conflictCount").num.toInt, 0)
    val clash = check("batch_rename_plan", "renames" -> TestJson.arr(req(Sym, "A"), req(Sym, "B")))
    assert(clash("conflictCount").num > 0, "same symbol renamed twice must conflict")

  test("move_plan conforms, with and without references"):
    val res = check("move_plan", "symbol" -> Sym, "newOwner" -> "com/github/mercurievv/other/")
    assert(res("referenceCount").num > 0)
    check("move_plan", "symbol" -> "no/such/Symbol#", "newOwner" -> "com/github/mercurievv/other/")

  test("extract_method_plan conforms: a range and an unknown file"):
    check(
      "extract_method_plan",
      "uri" -> Parts,
      "startLine" -> 44,
      "startCharacter" -> 4,
      "endLine" -> 45,
      "endCharacter" -> 40
    )
    val missing = check(
      "extract_method_plan",
      "uri" -> "no/such/File.scala",
      "startLine" -> 0,
      "startCharacter" -> 0,
      "endLine" -> 1,
      "endCharacter" -> 0
    )
    assertEquals(missing("found").bool, false)

  private val PlanTools =
    List("rename_plan", "batch_rename_plan", "move_plan", "extract_method_plan")

  test("plan tools derive their outputSchema from their result type (TypedTool.of)"):
    // ToolRegistry.all is the plan tools as built, before McpServer adds the workspace and meta tools.
    val raw = ToolRegistry.all(az, root)
    PlanTools.foreach: n =>
      assert(raw.find(_.name == n).flatMap(_.outputSchema).isDefined, s"$n has no derived schema")

  private def response(name: String, args: Json): Json =
    val req = TestJson.obj(
      "jsonrpc" -> "2.0",
      "id" -> 1,
      "method" -> "tools/call",
      "params" -> TestJson.obj("name" -> name, "arguments" -> args)
    )
    McpServer.handle(req, tools).getOrElse(fail("no response"))

  private def errorText(name: String, args: Json): String =
    val r = response(name, args)
    assert(r.obj.get("error").isEmpty, s"$name: ${TestJson.write(r)}")
    assertEquals(r("result")("isError").bool, true, s"$name: ${TestJson.write(r)}")
    r("result")("content")(0)("text").str

  private def rename(symbol: String, newName: String): Json =
    TestJson.obj("symbol" -> symbol, "newName" -> newName)

  test("plans: a bad symbol or argument is an isError result, never a protocol error"):
    List(
      "rename_plan" -> rename("", "Other"),
      "rename_plan" -> rename(Sym, "class"),
      "batch_rename_plan" -> TestJson.obj("renames" -> TestJson.arr(rename("", "Other"))),
      "batch_rename_plan" -> TestJson.obj(
        "renames" -> TestJson.arr(rename(Sym, "A"), rename(Sym, "class"))
      ),
      "move_plan" -> TestJson.obj("symbol" -> "", "newOwner" -> "com/github/mercurievv/other/"),
      "move_plan" -> TestJson.obj("symbol" -> Sym, "newOwner" -> "not.a.package"),
      "extract_method_plan" -> TestJson.obj(
        "uri" -> Parts,
        "startLine" -> 5,
        "startCharacter" -> 0,
        "endLine" -> 1,
        "endCharacter" -> 0
      )
    ).foreach { (name, args) =>
      assert(errorText(name, args).startsWith("error: "), name)
    }

  test("batch_rename_plan: an invalid entry fails with the text rename_plan gives for it"):
    assertEquals(
      errorText(
        "batch_rename_plan",
        TestJson.obj("renames" -> TestJson.arr(rename(Sym, "A"), rename(Sym, "class")))
      ),
      errorText("rename_plan", rename(Sym, "class"))
    )
    assertEquals(
      errorText("batch_rename_plan", TestJson.obj("renames" -> TestJson.arr(rename("", "Other")))),
      errorText("rename_plan", rename("", "Other"))
    )

  test("plan schemas stay small"):
    PlanTools.foreach: n =>
      val chars =
        TestJson.write(tools.find(_.name == n).flatMap(_.outputSchema).getOrElse(fail(n))).length
      println(s"$n outputSchema: $chars chars")
      assert(chars < 2500, s"$n schema is $chars chars")
