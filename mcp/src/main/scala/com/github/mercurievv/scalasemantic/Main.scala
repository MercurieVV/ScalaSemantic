package com.github.mercurievv.scalasemantic

import com.github.mercurievv.scalasemantic.mcp.Logging
import com.github.mercurievv.scalasemantic.mcp.protocol.McpServer
import com.github.mercurievv.scalasemantic.mcp.protocol.JsonText
import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex

import io.circe.parser

import java.nio.file.Path

/** Start the MCP server over stdio. Usage: `runMain com.github.mercurievv.scalasemantic.mcpServer
  * [semanticdbRoot] [classpath] [--log] [--log-output]`.
  *   - `semanticdbRoot` (default `.`): where it recursively finds emitted `*.semanticdb` files.
  *   - `classpath` (optional): explicit compile classpath metadata, a flat classpath file, or a
  *     path-separated classpath. When omitted, the server discovers project-local
  *     `.scala-semantic/classpath-*.json` metadata from the active root or its submodules. Also
  *     read from `SCALASEMANTIC_CLASSPATH`.
  *
  * Logging is OFF by default (no log file is written). Enable via flags — passed straight through
  * the launcher from your `.mcp.json` args — or the matching env vars:
  *   - `--log` (or `SCALASEMANTIC_LOG=1`): diagnostic log (startup + per-tool-call lines).
  *   - `--log-output` (or `SCALASEMANTIC_LOG_OUTPUT=1`): also log each JSON-RPC response sent to
  *     the LLM. Implies a sink, so it works on its own. Flags are positional-order-independent.
  */
@main def mcpServer(args: String*): Unit =
  Launcher.run(args)(serveMcp, callTool)

/** One-shot tool invocation for a shell hook: no MCP session, no stdio loop — build the index (and
  * optional PC backends), run one tool, print its JSON, exit. Usage: `call <tool> '<json-args>'
  * [root] [classpath]`.
  */
private[scalasemantic] def callTool(args: Seq[String]): Unit =
  val (flags, positional) = args.partition(_.startsWith("--"))
  val _ = flags
  (positional.lift(0), positional.lift(1)) match
    case (Some(tool), Some(argsJson)) =>
      parser
        .parse(argsJson)
        .left
        .map(e => s"$tool: arguments are not JSON: ${e.getMessage}")
        .flatMap(args =>
          McpServer.callOnce(positional.lift(2).getOrElse("."), positional.lift(3), tool, args)
        ) match
        case Right(result) => println(JsonText.pretty(result))
        case Left(err)     =>
          System.err.println(err)
          sys.exit(1)
    case _ =>
      System.err.println("usage: scalasemantic-mcp call <tool> '<json-args>' [root] [classpath]")
      sys.exit(2)

private[scalasemantic] def serveMcp(args: Seq[String]): Unit =
  val (flags, positional) = args.partition(_.startsWith("--"))
  def envOn(name: String): Boolean =
    sys.env.get(name).map(_.trim.toLowerCase).exists(Set("1", "true", "yes", "on"))
  val logOutputs = flags.contains("--log-output") || envOn("SCALASEMANTIC_LOG_OUTPUT")
  val logEnabled = flags.contains("--log") || envOn("SCALASEMANTIC_LOG") || logOutputs
  val rootArg = positional.headOption.getOrElse(".")
  // A failed discovery is reported per tool call, not by exiting: a user-scope registration must
  // stay connectable in every non-Scala repository on the machine. See ADR-0004.
  val (root, unresolved) =
    if rootArg != "." then (rootArg, None)
    else
      ProjectRootDiscovery.resolveDefaultRoot(
        Path.of("."),
        envOn("SCALASEMANTIC_SKIP_ROOT_CHECK")
      ) match
        case Right(resolved) => (resolved.toString, None)
        case Left(error)     =>
          System.err.println(error)
          (".", Some(error))
  McpServer.serve(
    root,
    positional.drop(1).headOption,
    Logging.LogConfig(enabled = logEnabled, logOutputs = logOutputs),
    unresolved
  )

/** Throwaway entrypoint: load a project's SemanticDB and print a summary. Usage: `run
  * [semanticdbRoot]` (defaults to `target`, i.e. dogfood on this build).
  */
@main def main(args: String*): Unit =
  val root = args.headOption.getOrElse("target")
  val idx = SemanticIndex.fromProject(root)
  println(s"Loaded ${idx.documents.size} documents, ${idx.symbols.size} symbols")
  idx.symbols.keys.toVector.sorted
    .filter(_.startsWith("com/github/mercurievv/scalasemantic"))
    .take(30)
    .foreach(sym => println(s"  $sym  name=${idx.displayName(sym)} owner=${idx.owner(sym)}"))
