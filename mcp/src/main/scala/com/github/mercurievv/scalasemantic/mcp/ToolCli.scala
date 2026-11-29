package com.github.mercurievv.scalasemantic.mcp

import com.github.mercurievv.scalasemantic.analysis.Analyzer
import com.github.mercurievv.scalasemantic.analysis.ProjectIndex
import com.github.mercurievv.scalasemantic.mcp.protocol.JsonText
import com.github.mercurievv.scalasemantic.mcp.tools.ToolRegistry
import io.circe.Json
import io.circe.JsonObject
import io.circe.parser

import java.nio.file.Files
import java.nio.file.Paths

object ToolCli:
  def main(args: Array[String]): Unit =
    val m = parse(args)
    val indexDir = m("index")
    val toolName = m("tool")
    val argsObject = argsObjectOf(m.getOrElse("args", "{}")).fold(exitWith, identity)
    val argsJson = Json.fromJsonObject(argsObject)
    val root = Paths.get(m.getOrElse("root", "."))

    val ctx = ProjectIndex.fromDirs(Seq(indexDir))

    // Runs the named tool against `analyzer` and returns the pretty JSON. Kept as a local so the
    // presentation-compiler branch can call it INSIDE `withCurrentJvmPc` — the PC backend is torn down
    // when that block returns, so the tool must run before then (running it after threw
    // CancellationException).
    def runTool(analyzer: Analyzer, args: Json): String =
      val tools = ToolRegistry.all(analyzer, root)
      val tool = tools
        .find(_.name == toolName)
        .getOrElse(sys.error(s"unknown tool: $toolName (have: ${tools.map(_.name).mkString(",")})"))
      JsonText.pretty(tool.run(args))

    // `--describe` short-circuits before running any tool and dumps EVERY tool's live
    // `description` (the same string an MCP client sees via `tools/list`) as one JSON array, in one
    // subprocess call — instead of a hand-maintained blurb that can drift from what the server
    // actually reports, and instead of one JVM spin-up per tool (multiplies badly across a doc
    // build with dozens of tool sections).
    if m.contains("describe") then
      val tools = ToolRegistry.all(Analyzer(ctx), root)
      val descriptions = tools.map(t =>
        Json.obj("name" -> Json.fromString(t.name), "description" -> Json.fromString(t.description))
      )
      println(JsonText.pretty(Json.fromValues(descriptions)))
    else
      val output = m.get("source") match
        case Some(sourcePath) =>
          val uri = m("uri")
          val sourceText = new String(Files.readAllBytes(Paths.get(sourcePath)))
          val withSource = Json.fromJsonObject(
            argsObject.add("source", Json.fromString(sourceText)).add("uri", Json.fromString(uri))
          )
          ctx.withCurrentJvmPc(root) { withPc =>
            runTool(Analyzer(withPc), withSource)
          }
        case None =>
          runTool(Analyzer(ctx), argsJson)

      println(output)

  /** `--args` as a JSON object. Unparsable text, an array or a scalar is an error: silently running
    * the tool with no arguments would answer a different question than the one asked.
    */
  private[mcp] def argsObjectOf(raw: String): Either[String, JsonObject] =
    parser
      .parse(raw)
      .left
      .map(e => s"--args is not JSON: ${e.getMessage}")
      .flatMap(_.asObject.toRight("--args must be a JSON object"))

  private def exitWith(message: String): Nothing =
    System.err.println(message)
    sys.exit(2)

  private def parse(args: Array[String]): Map[String, String] =
    def loop(idx: Int, acc: Map[String, String]): Map[String, String] =
      if idx >= args.length then acc
      else if args(idx).startsWith("--") then
        val key = args(idx).drop(2)
        if idx + 1 < args.length && !args(idx + 1).startsWith("--") then
          loop(idx + 2, acc + (key -> args(idx + 1)))
        else loop(idx + 1, acc + (key -> ""))
      else loop(idx + 1, acc)
    loop(0, Map.empty)
