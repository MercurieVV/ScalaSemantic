package com.github.mercurievv.scalasemantic.mcp.workspace

import com.github.mercurievv.scalasemantic.mcp.McpState
import com.github.mercurievv.scalasemantic.mcp.Tool
import com.github.mercurievv.scalasemantic.mcp.ToolFailure
import com.github.mercurievv.scalasemantic.mcp.TypedTool
import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex
import com.github.mercurievv.scalasemantic.wire.api.*

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicReference
import scala.jdk.CollectionConverters.*
import scala.sys.process.Process
import scala.sys.process.ProcessLogger
import scala.util.Using

/** The workspace-root tools (`set_workspace_root`, `get_workspace_root`, `refresh_workspace`) and
  * the build detection behind `refresh_workspace(compile = true)`. The tools take the server state
  * operations they need as functions (see `McpServer.workspaceTools`), so this object does not
  * depend on the state that holds them.
  */
object WorkspaceTools:

  /** `set_workspace_root`: `select` activates a root and says whether its state was cached. */
  private[mcp] def setWorkspaceRootTool(
      currentRoot: () => Path,
      select: Path => (McpState, Boolean)
  ): Tool =
    TypedTool.of[SetWorkspaceRootArgs, WorkspaceRootResult](
      "set_workspace_root",
      "Update the stateful current workspace root for semantic analysis. Relocates the indexed root dynamically."
    ) { args =>
      for
        rawPath <- Either.cond(
          args.path.trim.nonEmpty,
          args.path,
          ToolFailure("path parameter cannot be empty")
        )
        resolvedPath <- existingDirectory(currentRoot(), Paths.get(rawPath))
      yield
        val (newState, isCached) = select(resolvedPath)
        workspaceRoot(resolvedPath, Some(newState)).copy(cached = Some(isCached))
    }

  /** `refresh_workspace`: `rebuild(root, reason)` drops and rebuilds a root's state. */
  private[mcp] def refreshWorkspaceTool(
      log: String => Unit,
      currentRoot: () => Path,
      rebuild: (Path, String) => McpState
  ): Tool =
    TypedTool.of[RefreshWorkspaceArgs, WorkspaceRootResult](
      "refresh_workspace",
      "Force-rebuild the semantic index for the current (or given) workspace root, dropping any cached copy. Not needed after a normal recompile — every tool call re-checks the *.semanticdb files on disk and rebuilds itself. Use this only to force a rebuild the on-disk check cannot see, or to rebuild a root other than the active one. Pass compile=true to also run the project's build compile task first (mill/sbt/scala-cli, auto-detected) — use this when the index is empty or stale and you have no other way to run the build yourself (e.g. a session that cannot shell out)."
    ) { args =>
      val rawPath = args.path.getOrElse("")
      val targetPath = if (rawPath.trim.isEmpty) currentRoot() else Paths.get(rawPath)
      existingDirectory(currentRoot(), targetPath).map { resolvedPath =>
        val doCompile = args.compile.getOrElse(false)
        val compileResult = if (doCompile) Some(runCompile(resolvedPath, log)) else None
        val newState = rebuild(resolvedPath, "forced by refresh_workspace")
        workspaceRoot(resolvedPath, Some(newState)).copy(
          compileOutput = compileResult.flatMap(_.toOption),
          compileError = compileResult.flatMap(_.left.toOption)
        )
      }
    }

  private[mcp] def getWorkspaceRootTool(
      currentRoot: () => Path,
      currentState: () => Option[McpState]
  ): Tool =
    TypedTool.of[NoArgs, WorkspaceRootResult](
      "get_workspace_root",
      "Get the current stateful workspace root path."
    )(_ => Right(workspaceRoot(currentRoot(), currentState())))

  /** `path` resolved against `base` (the current root), when it names an existing directory. */
  private def existingDirectory(base: Path, path: Path): Either[ToolFailure, Path] =
    val resolved = (if (path.isAbsolute) path else base.resolve(path)).normalize().nn
    if !Files.exists(resolved) then Left(ToolFailure(s"Path does not exist: $resolved"))
    else if !Files.isDirectory(resolved) then
      Left(ToolFailure(s"Path is not a directory: $resolved"))
    else Right(resolved)

  /** The workspace-root answer for `root` and the index `st` loaded for it (`None`: none yet). */
  private def workspaceRoot(root: Path, st: Option[McpState]): WorkspaceRootResult =
    WorkspaceRootResult(
      root = root.toString,
      cached = None,
      classpath = st.flatMap(_.classpathSource),
      semanticdbFileCount = st.map(_.fingerprint.fileCount),
      semanticdbNewestMtime =
        st.map(s => java.time.Instant.ofEpochMilli(s.fingerprint.newestMtimeMillis).toString),
      coverage = indexCoverage(st.fold(SemanticIndex.Coverage.empty)(_.coverage)),
      compileOutput = None,
      compileError = None
    )

  /** How much of the project's Scala source the loaded index covers. Informational on its own —
    * standalone scripts and files outside the build are legitimately unindexed — but it is what
    * turns an empty result into "possibly a coverage gap" rather than "does not exist" (#291).
    */
  private def indexCoverage(c: SemanticIndex.Coverage): IndexCoverage =
    IndexCoverage(c.sources, c.indexed, c.unindexed.toList)

  /** The build command that would populate `root`'s SemanticDB, auto-detected from files on disk —
    * mirrors the detection `LauncherSetup.ensureSemanticdbConfig` uses when writing the SemanticDB
    * config, but for actually invoking the build rather than configuring it. `None` when no
    * recognized build exists (nothing to run).
    */
  def detectCompileCommand(root: Path): Option[Seq[String]] =
    def isExec(p: Path) = Files.isRegularFile(p) && Files.isExecutable(p)
    def hasSuffix(suffix: String): Boolean =
      Files.exists(root) && Using
        .resource(Files.list(root))(
          _.iterator().asScala.exists(p =>
            Files.isRegularFile(p) && p.getFileName.toString.endsWith(suffix)
          )
        )
    val hasBuildMill =
      Files.exists(root.resolve("build.mill")) || Files.exists(root.resolve("build.sc"))
    val hasSbtFiles = hasSuffix(".sbt")
    if hasBuildMill then
      val cmd = if isExec(root.resolve("mill")) then "./mill" else "mill"
      Some(Seq(cmd, "__.compile"))
    else if hasSbtFiles then
      val cmd = if isExec(root.resolve("sbt")) then "./sbt" else "sbt"
      Some(Seq(cmd, "compile", "Test/compile"))
    else if Files.exists(root.resolve("project.scala")) || hasSuffix(".scala") || hasSuffix(".sc")
    then Some(Seq("scala-cli", "compile", ".", "--test"))
    else None

  /** Run the auto-detected build's compile task in `root`, so `refresh_workspace(compile = true)`
    * can populate a never-compiled or stale SemanticDB index itself instead of asking the caller to
    * shell out — which, unlike this MCP tool call, a restricted session (e.g. Claude Code plan
    * mode) may not be allowed to do at all (#296). Output is captured and trimmed to its last 4000
    * chars — a compile failure's useful detail is at the end, not the start.
    */
  def runCompile(root: Path, log: String => Unit): Either[String, String] =
    detectCompileCommand(root) match
      case None =>
        Left(
          s"could not detect a build to compile at $root (no build.mill/build.sc, *.sbt, or " +
            "project.scala/*.scala found); compile it manually, then call refresh_workspace again"
        )
      case Some(cmd) =>
        try
          log(s"refresh_workspace(compile=true): running ${cmd.mkString(" ")} (cwd=$root)")
          val outputRef = new AtomicReference[Vector[String]](Vector.empty)
          def capture(line: String): Unit = { val _ = outputRef.updateAndGet(_ :+ line) }
          val logger = ProcessLogger(capture, capture)
          val exit = Process(cmd, root.toFile).!(logger)
          val tail = outputRef.get().mkString("\n").takeRight(4000)
          if exit == 0 then Right(tail)
          else Left(s"compile failed (exit $exit) running '${cmd.mkString(" ")}':\n$tail")
        catch
          case e: Exception =>
            Left(s"failed to run '${cmd.mkString(" ")}': ${e.getMessage}")
