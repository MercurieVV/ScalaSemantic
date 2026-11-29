package com.github.mercurievv.scalasemantic.mcp.protocol

import com.github.mercurievv.scalasemantic.analysis.Analyzer
import com.github.mercurievv.scalasemantic.analysis.PcBackendPool
import com.github.mercurievv.scalasemantic.analysis.ProjectIndex
import com.github.mercurievv.scalasemantic.mcp.BatchTool
import com.github.mercurievv.scalasemantic.mcp.Logging
import com.github.mercurievv.scalasemantic.mcp.Logging.LogConfig
import com.github.mercurievv.scalasemantic.mcp.McpState
import com.github.mercurievv.scalasemantic.mcp.McpTools
import com.github.mercurievv.scalasemantic.mcp.OutputSchemaResources
import com.github.mercurievv.scalasemantic.mcp.ResultShaping
import com.github.mercurievv.scalasemantic.mcp.ServerState
import com.github.mercurievv.scalasemantic.mcp.Tool
import com.github.mercurievv.scalasemantic.mcp.workspace.WorkspaceTools
import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex
import io.circe.Json
import io.circe.JsonObject
import io.circe.parser
import io.circe.syntax.*

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicReference
import scala.jdk.CollectionConverters.*

/** Hand-rolled MCP server over stdio JSON-RPC (no Scala MCP SDK exists). Newline-delimited JSON-RPC
  * 2.0: one message per line in, one per line out, logs to a file.
  *
  * Token discipline: every result is minimal by default — locations collapse to `uri:line:col`
  * strings, signatures to a single rendered line, related symbols to display names. Callers opt
  * into structured detail with `"detailed": true`, and `find_usages` is paged. Empty fields are
  * dropped rather than serialized as `null`/`[]`.
  */
object McpServer:

  val ProtocolVersion = "2025-06-18"
  val ServerName = "scala-semantic-mcp"
  // dynver-derived at build time (see mcp/buildInfoKeys), so it tracks the published version.
  val ServerVersion = com.github.mercurievv.scalasemantic.buildinfo.BuildInfo.version

  /** How a workspace root's [[McpState]] is built. `serve` installs one that carries the server's
    * classpath; until then (tests, `set_workspace_root` without `serve`) states are index-only.
    */
  private[mcp] val stateFactory = new AtomicReference[Path => McpState](stateOf(_, None))

  private[mcp] def toolsFor(
      az: Analyzer,
      root: Path,
      coverage: SemanticIndex.Coverage = SemanticIndex.Coverage.empty
  ): List[Tool] =
    val base = McpTools.all(az, root, coverage) ++ workspaceTools(ServerState.log.get())
    base ++ List(OutputSchemaResources.tool(base), BatchTool.tool(base))

  /** `set_workspace_root`, `get_workspace_root` and `refresh_workspace`, wired to [[ServerState]]
    * and the current [[stateFactory]].
    */
  private[mcp] def workspaceTools(log: String => Unit): List[Tool] =
    List(
      WorkspaceTools.setWorkspaceRootTool(
        () => ServerState.currentRoot,
        ServerState.selectRoot(_, log, stateFactory.get())
      ),
      WorkspaceTools.getWorkspaceRootTool(
        () => ServerState.currentRoot,
        () => ServerState.currentState
      ),
      WorkspaceTools.refreshWorkspaceTool(
        log,
        () => ServerState.currentRoot,
        ServerState.rebuildState(_, _, log, stateFactory.get())
      )
    )

  /** The full tool surface, but answering with `message` instead of querying an index. Used when
    * the launch directory is not a Scala project: the server stays connectable (ADR-0004, amending
    * ADR-0003 §3) and says why on each call, rather than exiting and showing as a failed server in
    * every non-Scala repository. Building the list against an empty scratch directory keeps tool
    * names and JSON schemas identical to the healthy server, so a client sees no difference until
    * it calls something. The workspace-root tools stay live: they are the in-band fix.
    */
  private[mcp] def unresolvedRootTools(scratch: Path, message: String): List[Tool] =
    val passthrough = Set("set_workspace_root", "get_workspace_root")
    buildState(scratch, None, _ => ()).tools.map { tool =>
      if passthrough.contains(tool.name) then tool
      else tool.copy(run = _ => ContentBlock.text(message).asJson)
    }

  /** The state for `rootPath` under the already-chosen classpath `classpath` (see
    * [[ProjectIndex.classpathSpecFor]]); without one, classpath metadata is discovered under the
    * root, and with none found the state is index-only.
    */
  private[mcp] def buildState(
      rootPath: Path,
      classpath: Option[String],
      log: String => Unit
  ): McpState =
    val pc = ProjectIndex.pcBackends(classpath, rootPath, log)
    if pc.isEmpty then log(s"PC backend disabled for $rootPath; no classpath metadata found")
    stateOf(rootPath, pc)

  /** The state over the index under `root`, routing documents to `pc`'s backends when given (with
    * where their classpath came from).
    */
  private def stateOf(root: Path, pc: Option[(PcBackendPool, String)]): McpState =
    val ctx = ProjectIndex.load(root.toString, pc.map(p => (uri: String) => p._1.backendFor(uri)))
    val az = Analyzer(ctx)
    val cov = ProjectIndex.coverage(root, ctx)
    McpState(
      root,
      az,
      toolsFor(az, root, cov),
      pc.map(_._1),
      pc.map(_._2),
      ProjectIndex.fingerprint(root),
      cov
    )

  /** Pure request handler (no I/O by default) so it can be unit-tested. `onToolCall(name, args)` is
    * invoked just before a tool runs — `serve` passes a file debug logger; tests use the no-op
    * default. Returns `None` for notifications.
    */
  def handle(
      req: Json,
      tools: List[Tool],
      onToolCall: (String, Json) => Unit = (_, _) => (),
      structured: Boolean = OutputSchemaResources.structuredDefault
  ): Option[Json] =
    req.as[RpcRequest] match
      case Left(failure) =>
        requestId(req).map(id =>
          err(id, RpcError.InvalidRequest, s"Invalid request: ${failure.getMessage}")
        )
      case Right(request) => respond(request, tools, onToolCall, structured)

  private def respond(
      req: RpcRequest,
      tools: List[Tool],
      onToolCall: (String, Json) => Unit,
      structured: Boolean
  ): Option[Json] =
    val method = req.method
    val idOpt = req.id.filterNot(_.isNull)
    val params = req.params.getOrElse(JsonObject.empty)
    // A string parameter: absent or `Json.Null` is `None`; any other non-string is a bad request
    // whose message names the parameter (not a silent fallback to "").
    def param(key: String): Either[String, Option[String]] =
      Json
        .fromJsonObject(params)
        .hcursor
        .get[Option[String]](key)
        .left
        .map(_ => s"$key must be a string")
    // Every answering request re-checks the index against disk first: a stale answer is
    // indistinguishable from a correct one, so the check cannot be left to the caller (#290).
    if method == "tools/call" || method == "tools/list" then
      ServerState.ensureFresh(stateFactory.get())
    val currentTools = ServerState.activeTools(tools)

    method match
      case "initialize" =>
        val pv = param("protocolVersion").toOption.flatten.getOrElse(ProtocolVersion)
        idOpt.map(id =>
          ok(
            id,
            Json.obj(
              "protocolVersion" -> pv.asJson,
              "capabilities" -> Json.obj("tools" -> Json.obj(), "resources" -> Json.obj()),
              "serverInfo" -> Json.obj(
                "name" -> ServerName.asJson,
                "version" -> ServerVersion.asJson
              ),
              "instructions" -> Instructions.text.asJson
            )
          )
        )

      case "tools/list" =>
        val list = currentTools.map(t =>
          Json.fromFields(
            List(
              "name" -> t.name.asJson,
              "description" -> t.description.asJson,
              "inputSchema" -> t.inputSchema
            ) ++ t.outputSchema.filter(_ => structured).map("outputSchema" -> _)
          )
        )
        idOpt.map(id => ok(id, Json.obj("tools" -> Json.fromValues(list))))

      case "tools/call" =>
        idOpt.map { id =>
          val args = params("arguments").getOrElse(Json.obj())
          param("name") match
            case Left(msg)   => err(id, RpcError.InvalidParams, msg)
            case Right(name) =>
              val toolName = name.getOrElse("")
              currentTools.find(_.name == toolName) match
                case None       => err(id, RpcError.InvalidParams, s"Unknown tool: $toolName")
                case Some(tool) =>
                  onToolCall(toolName, args)
                  runToolGuarded(id, toolName, tool, args, structured)
        }

      case "resources/list"           => idOpt.map(id => ok(id, OutputSchemaResources.list))
      case "resources/templates/list" => idOpt.map(id => ok(id, OutputSchemaResources.templates))
      case "resources/read"           =>
        idOpt.map: id =>
          param("uri") match
            case Left(msg)  => err(id, RpcError.InvalidParams, msg)
            case Right(uri) =>
              OutputSchemaResources
                .read(uri.getOrElse(""), currentTools)
                .fold(msg => err(id, RpcError.ResourceNotFound, msg), result => ok(id, result))
      case "ping"                              => idOpt.map(id => ok(id, Json.obj()))
      case m if m.startsWith("notifications/") => None
      case _ => idOpt.map(id => err(id, RpcError.MethodNotFound, s"Method not found: $method"))

  /** Map a stream of newline-delimited request lines to response lines: blanks and unparseable
    * lines are skipped, notifications produce no output. `onToolCall` is forwarded to [[handle]]
    * (no-op by default). Pure, so the loop itself is testable.
    */
  def process(
      lines: Iterator[String],
      tools: List[Tool],
      onToolCall: (String, Json) => Unit = (_, _) => ()
  ): Iterator[String] =
    lines
      .filter(_.nonEmpty)
      .flatMap { line =>
        // Guarded twice over: `handle` already converts a failing tool into an isError response,
        // and this catches anything thrown outside it (parsing, dispatch, serialization) so one bad
        // line ends a request rather than the iterator — and with it the whole stdio loop (#292).
        val parsed = parser.parse(line).toOption
        guarded("request", ServerState.log.get())(
          parsed.flatMap(handle(_, tools, onToolCall))
        ) match
          case Right(response) => response
          // A request that carried an `id` MUST be answered. Dropping it leaves the client blocked
          // on a reply that will never come, which it reports as a dead or closed transport — the
          // very symptom this guard exists to remove (#292). Only a notification or an unparseable
          // line, neither of which has an id to answer, may legitimately produce nothing.
          case Left(t) =>
            parsed.flatMap(requestId).map(id => err(id, RpcError.InternalError, internalError(t)))
      }
      .flatMap(response =>
        // Serializing the envelope can itself fail (an OutOfMemoryError on a very large payload),
        // and an unwritten response is again an unanswered request, so fall back to an envelope
        // small enough that writing it cannot plausibly fail.
        guarded("response", ServerState.log.get())(response.noSpaces).toOption
          .orElse(
            requestId(response)
              .map(id => err(id, RpcError.InternalError, "response too large").noSpaces)
          )
      )

  /** The `id` of a request or response, when it has one that can be echoed back. */
  private[mcp] def requestId(value: Json): Option[Json] =
    value.asObject.flatMap(_("id")).filterNot(_.isNull)

  private def internalError(t: Throwable): String =
    s"internal error: ${t.getClass.getName}: ${Option(t.getMessage).getOrElse("")}"

  /** Run `body`, converting ANY throwable — including fatal ones — into `None` plus a logged stack
    * trace.
    *
    * A `StackOverflowError` from a deep graph walk or an `OutOfMemoryError` on a large index is
    * fatal, so `scala.util.Try` (which catches `NonFatal` only) lets it escape, unwind the stdio
    * loop and kill the process; the client sees the transport close mid-call with nothing to
    * diagnose. A server must not die because one request was too expensive.
    */
  private[mcp] def guarded[A](what: String, log: String => Unit)(body: => A): Either[Throwable, A] =
    try Right(body)
    catch
      case t: Throwable =>
        val sw = java.io.StringWriter()
        t.printStackTrace(java.io.PrintWriter(sw))
        log(s"$what failed with ${t.getClass.getName}: ${t.getMessage}\n$sw")
        Left(t)

  /** Success payload: the JSON as a text block (all clients), plus `structuredContent` when the
    * tool declares an `outputSchema` and produced an object — MCP requires the two to agree.
    */
  /** Runs the tool and applies the caller's `fields` / `countOnly` / `limit` ([[ResultShaping]]). A
    * shaped result no longer matches the tool's `outputSchema`, so it never carries
    * `structuredContent`.
    */
  private[mcp] def shapedResult(tool: Tool, args: Json, structured: Boolean): Json =
    val spec = ResultShaping.specOf(tool, args)
    toolResult(tool, ResultShaping.shape(spec, tool.run(args)), structured && spec.isNoop)

  private def toolResult(tool: Tool, result: Json, structured: Boolean): Json =
    ToolCallResult
      .text(result.noSpaces, Option.when(structured && tool.outputSchema.isDefined)(result))
      .asJson

  private def runToolGuarded(
      id: Json,
      name: String,
      tool: Tool,
      args: Json,
      structured: Boolean
  ): Json =
    guarded(s"tool $name", ServerState.log.get())(
      ok(id, shapedResult(tool, args, structured))
    ) match
      case Right(res) => res
      case Left(t)    =>
        val detail = Option(t.getMessage).getOrElse(t.getClass.getName)
        ok(id, ToolCallResult.error(detail).asJson)

  /** Blocking stdio loop. Loads the SemanticDB index for `root` once, then serves requests.
    *
    * `classpath`, when given, enables the presentation-compiler second backend (live overlay of
    * uncompiled buffers via the tools' `source` argument). It is the target project's compile
    * classpath, supplied as either a path-separated string, a path to a flat classpath file, or a
    * module-aware `.scala-semantic/classpath-<tool>.json` metadata file. Falls back to the
    * `SCALASEMANTIC_CLASSPATH` env var. Absent, the server is index-only and `source` arguments are
    * ignored.
    *
    * `logging` controls the (opt-in) file log; see [[LogConfig]]. Default: no log file at all.
    */
  // Throw: the loop's last-resort handler logs why the server died and then rethrows, so the
  // process still exits non-zero instead of looking like a clean shutdown.
  @SuppressWarnings(Array("org.wartremover.warts.Throw"))
  def serve(
      root: String,
      classpath: Option[String] = None,
      logging: LogConfig = LogConfig.off,
      unresolvedRoot: Option[String] = None
  ): Unit =
    val rootPath = Paths.get(root).toAbsolutePath.nn
    val currentLog: String => Unit =
      if logging.active then Logging.fileLogger(rootPath, ServerName) else (_ => ())
    ServerState.log.set(currentLog)
    // Every state built from here on is cached in `stateCache`; the `finally` below closes the
    // presentation-compiler backends of each one when the loop ends (EOF or an unhandled throwable).
    ServerState.stateCache.clear()
    stateFactory.set(path =>
      buildState(path, ProjectIndex.classpathSpecFor(rootPath, classpath, path), currentLog)
    )
    try
      unresolvedRoot match
        // With an unresolved root there is nothing safe to index: building state over cwd is
        // exactly the silently-wrong-index failure ADR-0003 exists to prevent. Serve tools that
        // explain themselves instead.
        case Some(message) =>
          val scratch = Files.createTempDirectory("scalasemantic-unresolved")
          scratch.toFile.deleteOnExit()
          currentLog(s"root unresolved: $message")
          runLoopWithTools(unresolvedRootTools(scratch, message), currentLog, logging)
        case None =>
          val initialState = stateFactory.get()(rootPath)
          ServerState.activateState(initialState)
          ServerState.stateCache.put(rootPath, initialState)
          runLoop(root, rootPath, initialState.pcBackends, currentLog, logging)
      currentLog("stdin closed; shutting down")
    catch
      case t: Throwable =>
        // Nothing above should throw any more (see `guarded`); if it does, say why in the log
        // instead of letting the client observe only a closed transport (#292).
        val sw = java.io.StringWriter()
        t.printStackTrace(java.io.PrintWriter(sw))
        currentLog(s"server loop terminated by ${t.getClass.getName}: ${t.getMessage}\n$sw")
        // Rethrow so the process still exits non-zero rather than looking like a clean shutdown.
        throw t // scalafix:ok DisableSyntax.throw
    finally ServerState.stateCache.values().asScala.foreach(_.pcBackends.foreach(_.close()))

  /** Run ONE tool and return its result — the entry a shell hook uses, which cannot talk to the
    * agent session's own server (that server belongs to the agent's process). Builds the same state
    * `serve` builds (index from `root`, classpath discovery, presentation-compiler backends), runs
    * the tool, and tears the backends down before returning.
    */
  def callOnce(
      root: String,
      classpath: Option[String],
      tool: String,
      args: Json
  ): Either[String, Json] =
    val rootPath = Paths.get(root).toAbsolutePath.nn
    val builtState =
      buildState(rootPath, ProjectIndex.classpathSpecFor(rootPath, classpath, rootPath), _ => ())
    try
      builtState.tools.find(_.name == tool) match
        case Some(t) =>
          // The stdio server wraps dispatch in a `Try`; this entry must too. A tool's argument
          // parsing (`resolve_references` reads `r.arr` and `_.num`) throws on a malformed shape,
          // and a shell hook must get a message on stderr and exit 1, not a stack trace out of
          // `main`.
          scala.util.Try(t.run(args)).toEither.left.map(e => s"$tool failed: $e")
        case None =>
          Left(s"unknown tool: $tool (have: ${builtState.tools.map(_.name).mkString(",")})")
    finally builtState.pcBackends.foreach(_.close())

  /** The read/eval/write loop, parameterized over the (already-opened, optional) PC backends. Split
    * out of [[serve]], which closes the backends when the loop ends.
    */
  private def runLoop(
      root: String,
      rootPath: Path,
      pcBackends: Option[PcBackendPool],
      log: String => Unit,
      logging: LogConfig
  ): Unit =
    val tools = ServerState.currentState
      .map(_.tools)
      .getOrElse(
        toolsFor(
          Analyzer(ProjectIndex.load(root, pcBackends.map(_.backendFor))),
          rootPath
        )
      )
    log(
      s"serving from '$root' with ${tools.size} tools" +
        (if pcBackends.isEmpty then " (index-only; pass a classpath to enable live buffers)"
         else "")
    )
    runLoopWithTools(tools, log, logging)

  /** The stdio JSON-RPC loop itself, over a tool list someone else chose. */
  private def runLoopWithTools(
      tools: List[Tool],
      log: String => Unit,
      logging: LogConfig
  ): Unit =
    val reader = java.io.BufferedReader(java.io.InputStreamReader(System.in, "UTF-8"))
    val out = java.io.PrintStream(System.out, true, "UTF-8")
    val lines = Iterator.continually(Option(reader.readLine())).takeWhile(_.isDefined).flatten
    // logToolCall logs inputs (when `enabled`); the tap below logs outputs (when `logOutputs`).
    val onCall = if logging.enabled then Logging.logToolCall(log) else (_: String, _: Json) => ()
    process(lines, tools, onCall).foreach { line =>
      if logging.logOutputs then log(s"out $line")
      out.println(line)
    }

  // --- JSON-RPC envelope helpers --------------------------------------------

  private def ok(id: Json, result: Json): Json = RpcResponse.ok(id, result).asJson

  private def err(id: Json, code: Int, message: String): Json =
    RpcResponse.failure(id, code, message).asJson
