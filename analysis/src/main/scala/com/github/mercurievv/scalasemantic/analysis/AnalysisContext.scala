package com.github.mercurievv.scalasemantic.analysis

import com.github.mercurievv.scalasemantic.model.IndexFingerprint
import com.github.mercurievv.scalasemantic.model.SourceCoverage
import com.github.mercurievv.scalasemantic.pc.HoleContext
import com.github.mercurievv.scalasemantic.pc.PresentationCompilerBackend
import com.github.mercurievv.scalasemantic.pc.classpath.ClasspathResolver
import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex

import java.net.URI
import java.nio.file.Path
import java.nio.file.Paths

/** Everything an analysis service reads: the SemanticDB index it answers from, and the optional
  * presentation-compiler backends that regenerate SemanticDB for a live buffer. One immutable value
  * per [[Analyzer]] — a rebuild or a buffer overlay makes a new context, so no service can keep
  * reading a stale index. The presentation compiler is reached only through this value.
  *
  * @param pc
  *   the single PC backend, used for every document when no `pcSelector` is given
  * @param pcSelector
  *   routes a document uri to its module's PC backend (multi-module builds); overrides `pc`
  */
final class AnalysisContext(
    val index: SemanticIndex,
    val pc: Option[PresentationCompilerBackend] = None,
    val pcSelector: Option[String => Option[PresentationCompilerBackend]] = None
):

  /** The PC backend that can regenerate SemanticDB for the document at `docUri`, if any. */
  def backendFor(docUri: String): Option[PresentationCompilerBackend] =
    pcSelector.fold(pc)(_(docUri))

  /** This context with `code` (the live contents of the file at `fileUri`) overlaid onto the index
    * as the document `docUri`, keeping the PC backends. `None` without a backend for `docUri`.
    */
  def overlay(fileUri: URI, code: String, docUri: String): Option[AnalysisContext] =
    backendFor(docUri).map(backend =>
      AnalysisContext(backend.overlay(index, fileUri, code, docUri), pc, pcSelector)
    )

  /** A context over JUST the PC's regenerated document for `fileUri` (keyed `docUri`), without the
    * disk index or any PC backend. `None` without a backend for `docUri`.
    */
  def bufferOnly(fileUri: URI, code: String, docUri: String): Option[AnalysisContext] =
    backendFor(docUri).map(backend =>
      AnalysisContext(SemanticIndex(Vector(backend.semanticdb(fileUri, code, docUri))))
    )

  /** The PC's typed-hole answer for `code` at a 0-based character `offset`. `None` without a
    * backend for `docUri`.
    */
  def holesAt(fileUri: URI, code: String, docUri: String, offset: Int): Option[HoleContext.Result] =
    backendFor(docUri).map(_.holes.at(fileUri, code, offset))

  /** Runs `body` on this index with a presentation compiler over the current JVM's own classpath
    * (live buffers without build metadata, e.g. the tool CLI), and shuts that compiler down when
    * `body` returns — so whatever needs the backend must happen inside `body`.
    */
  def withCurrentJvmPc[A](workspace: Path)(body: AnalysisContext => A): A =
    PresentationCompilerBackend.useCurrentJvm(workspace = Some(workspace)) { backend =>
      body(AnalysisContext(index, Some(backend)))
    }

/** The project's on-disk SemanticDB index as the server loads and watches it: the
  * [[AnalysisContext]] over it, the fingerprint that tells a recompile, and how much of the source
  * it covers, and the presentation-compiler backends of the build it was compiled from. The server
  * loads, fingerprints and measures the index through here.
  *
  * Its own object because those three belong together: they are the lifecycle of the index on disk
  * (load it, notice it changed, report what it misses), while an [[AnalysisContext]] is one loaded
  * index being queried.
  */
object ProjectIndex:

  /** A context over the index under `root`, routing documents to `pcSelector`'s PC backends. */
  def load(
      root: String,
      pcSelector: Option[String => Option[PresentationCompilerBackend]] = None
  ): AnalysisContext =
    AnalysisContext(SemanticIndex.fromProject(root), pcSelector = pcSelector)

  /** A context over exactly the `*.semanticdb` files under `dirs` (no project-layout discovery),
    * e.g. an index directory handed to the tool CLI.
    */
  def fromDirs(dirs: Seq[String]): AnalysisContext =
    AnalysisContext(SemanticIndex.fromRoots(dirs.map(Paths.get(_))))

  /** What changes when the `*.semanticdb` files under `root` do. */
  def fingerprint(root: Path): IndexFingerprint =
    val f = SemanticIndex.fingerprint(Seq(root))
    IndexFingerprint(f.fileCount, f.newestMtimeMillis)

  /** How many of the Scala sources under `root` `ctx`'s index holds. */
  def coverage(root: Path, ctx: AnalysisContext): SourceCoverage =
    val c = SemanticIndex.coverage(Seq(root), ctx.index)
    SourceCoverage(c.sources, c.indexed, c.unindexed.toList)

  /** The backends of the build at `root` for a server started on `startRoot` with the classpath
    * argument `classpathArg` (else `SCALASEMANTIC_CLASSPATH`), paired with where that classpath
    * came from; `None` when no classpath resolves. An explicit classpath applies to `startRoot`
    * only; every other root discovers its own `.scala-semantic` metadata (see
    * [[ClasspathResolver.classpathSpecFor]]).
    */
  def pcBackends(
      startRoot: Path,
      classpathArg: Option[String],
      root: Path,
      log: String => Unit
  ): Option[(PcBackendPool, String)] =
    val spec = ClasspathResolver.classpathSpecFor(
      startRoot,
      ClasspathResolver.explicitClasspathSpec(classpathArg),
      root
    )
    ClasspathResolver.resolveClasspathWithSource(spec, root).map { resolved =>
      val cp = resolved.classpath
      log(
        s"PC backend enabled from ${resolved.source} (${cp.modules.size} modules, ${cp.merged.size} merged classpath entries)"
      )
      val pool = PcBackendPool(
        uri => cp.moduleFor(uri, root).map(m => PcModule(m.id, m.classpath)),
        root,
        log
      )
      (pool, resolved.source)
    }
