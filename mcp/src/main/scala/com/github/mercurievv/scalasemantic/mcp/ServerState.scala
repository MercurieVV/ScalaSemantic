package com.github.mercurievv.scalasemantic.mcp

import com.github.mercurievv.scalasemantic.analysis.ProjectIndex

import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicReference

/** The server's process-wide state: the active workspace root, every root loaded so far and the log
  * sink, with the transitions between them. How a root's [[McpState]] is built is the server's
  * business (`McpServer.stateFactory`): each transition that builds a state takes the builder.
  * Still mutable globals (`AtomicReference`, `ConcurrentHashMap`); Phase 2 turns them into a `Ref`.
  */
object ServerState:

  private[mcp] val state = new AtomicReference[Option[McpState]](None)
  private[mcp] val stateCache = new java.util.concurrent.ConcurrentHashMap[Path, McpState]()
  private[mcp] val log = new AtomicReference[String => Unit](_ => ())

  private[mcp] def currentState: Option[McpState] = state.get()

  private[mcp] def currentRoot: Path =
    currentState.map(_.root).getOrElse(Paths.get(".").toAbsolutePath.normalize().nn)

  private[mcp] def activeTools(fallback: List[Tool]): List[Tool] =
    currentState.map(_.tools).getOrElse(fallback)

  private[mcp] def activateState(next: McpState): Unit =
    state.set(Some(next))

  /** Drop any cached state for `root` and build a fresh one, activating it.
    *
    * Closing the dropped state's presentation-compiler backends is part of the contract: `serve`'s
    * `finally` only closes what is still in `stateCache`, so a replaced entry would otherwise leak
    * its backends for the lifetime of the process.
    */
  private[mcp] def rebuildState(
      root: Path,
      reason: String,
      log: String => Unit,
      build: Path => McpState
  ): McpState =
    // PcBackendPool.close logs and survives a failing backend, so no guard is needed here.
    Option(stateCache.remove(root)).foreach(_.pcBackends.foreach(_.close()))
    log(s"Rebuilding Analyzer for workspace root: $root ($reason)")
    val next = build(root)
    val _ = stateCache.put(root, next)
    activateState(next)
    next

  /** Re-check the active root's `*.semanticdb` fingerprint against disk and rebuild if it moved.
    *
    * Runs on every answering request. `ProjectIndex.fingerprint` walks the tree without parsing
    * anything, and correctness is the point: before this, a recompile left every tool answering
    * from the previous index indefinitely, with no signal that it was doing so (#290). A failure to
    * walk degrades to serving the existing state — never to a failed request.
    */
  private[mcp] def ensureFresh(build: Path => McpState): Unit =
    val _ = scala.util.Try {
      currentState.foreach { st =>
        val diskFingerprint = ProjectIndex.fingerprint(st.root)
        if diskFingerprint != st.fingerprint then
          val _ = rebuildState(st.root, "semanticdb files changed on disk", log.get(), build)
      }
    }

  /** Make `root` the active workspace, reusing its cached state unless the `*.semanticdb` files
    * changed on disk since it was built. Returns the active state and whether it came from the
    * cache.
    */
  private[mcp] def selectRoot(
      root: Path,
      log: String => Unit,
      build: Path => McpState
  ): (McpState, Boolean) =
    val diskFingerprint = ProjectIndex.fingerprint(root)
    val stale = Option(stateCache.get(root)).exists(_.fingerprint != diskFingerprint)
    if (stale) {
      log(s"Stale index detected for $root (semanticdb files changed on disk); rebuilding")
      stateCache.remove(root)
    }
    val isCached = !stale && stateCache.containsKey(root)
    val next = stateCache.computeIfAbsent(
      root,
      r => {
        log(s"Initializing Analyzer for new workspace root: $r")
        build(r)
      }
    )
    activateState(next)
    (next, isCached)
