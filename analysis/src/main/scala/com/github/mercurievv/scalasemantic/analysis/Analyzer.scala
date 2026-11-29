package com.github.mercurievv.scalasemantic.analysis

import com.github.mercurievv.scalasemantic.analysis.callgraph.CallGraphService
import com.github.mercurievv.scalasemantic.analysis.implicits.ImplicitService
import com.github.mercurievv.scalasemantic.analysis.plans.PlanService
import com.github.mercurievv.scalasemantic.analysis.source.SourceContext
import com.github.mercurievv.scalasemantic.analysis.source.SourceService
import com.github.mercurievv.scalasemantic.analysis.structure.StructureService
import com.github.mercurievv.scalasemantic.analysis.symbols.SymbolService
import com.github.mercurievv.scalasemantic.model.InputTypes.*

import java.net.URI
import java.nio.file.Path

/** The semantic query engine: turns a [[SemanticIndex]] into the result models that back the MCP
  * tools.
  *
  * The index is the primary backend — disk SemanticDB from the last clean compile. An optional
  * presentation-compiler `pc` is the second backend: [[withBuffer]] regenerates one file's
  * SemanticDB in memory (error-tolerant, no compile needed) and overlays it, so the position-local
  * tools can answer about a buffer that has been edited since — or never — compiled.
  *
  * Everything it reads is its [[AnalysisContext]]; [[withBuffer]] / [[bufferOnly]] return a new
  * analyzer over a new context, so every query sees the buffer. The tools are grouped into
  * services: [[symbols]] ([[SymbolService]]), [[source]] ([[SourceService]]), [[implicits]]
  * ([[ImplicitService]]), [[callGraph]] ([[CallGraphService]]), [[plans]] ([[PlanService]]) and
  * [[structure]] ([[StructureService]]); type and signature rendering lives in
  * `render.TypeRenderer`. Only the index probes and the buffer overlays stay here.
  */
final class Analyzer(val ctx: AnalysisContext):

  import ctx.index

  /** Symbol lookup, usages, signatures, hierarchy, members and name resolution. */
  lazy val symbols: SymbolService = SymbolService(ctx)

  /** Outline, definition spans, source annotations and the typed-hole query. */
  lazy val source: SourceService = SourceService(ctx)

  /** Given/implicit resolution: producers of a type, the implicit chain and the resolution tree. */
  lazy val implicits: ImplicitService = ImplicitService(ctx)

  /** Call path, call hierarchy and value flow over the caller -> callee graph. */
  lazy val callGraph: CallGraphService = CallGraphService(ctx)

  /** Refactoring plans: rename, batch rename, move to another package and extract method. */
  lazy val plans: PlanService = PlanService(ctx)

  /** Code duplications and the whole-project dependency/structure metrics. */
  lazy val structure: StructureService = StructureService(ctx)

  /** True when no `*.semanticdb` file was found/loaded at all — SemanticDB likely isn't enabled or
    * the project hasn't been compiled yet, as opposed to a query simply matching nothing.
    */
  def isIndexEmpty: Boolean = index.documents.isEmpty

  /** True when the index holds a compiled document for `uri` — distinguishes "file not
    * compiled/indexed" from "compiled but nothing matched" without running the query.
    */
  def isDocumentIndexed(uri: DocumentUri): Boolean = SourceContext.isIndexed(ctx, uri)

  /** An analyzer whose index has `code` (the live contents of the file at `fileUri`) overlaid via
    * the presentation compiler, the overlaid document keyed by `docUri` so it replaces the matching
    * disk document. `fileUri` must point at a real on-disk path (the PC reads `code`, but needs a
    * resolvable file path); `docUri` is how the index addresses that file (relative to project
    * root). The returned analyzer answers every query against that fresher world; the
    * position-local tools ([[symbols.SymbolService.typeAtPosition]],
    * [[symbols.SymbolService.methodSignature]]) benefit most, since they describe a single file.
    * Without a PC backend this is a no-op returning `this`.
    */
  def withBuffer(fileUri: URI, code: String, docUri: String): Analyzer =
    ctx.overlay(fileUri, code, docUri) match
      case Some(overlaid) => Analyzer(overlaid)
      case None           => this

  /** [[withBuffer]] keyed by the file's own uri (the simple single-file case). */
  def withBuffer(uri: URI, code: String): Analyzer =
    withBuffer(uri, code, uri.toString)

  /** PC-only: an analyzer over JUST the presentation compiler's regenerated document for `fileUri`
    * (keyed by `docUri`) — the disk index is NOT consulted or merged. For position/buffer-local
    * queries where the PC is authoritative for the file and the whole-project index adds nothing;
    * cheaper than [[withBuffer]], which recomputes the full index's derived state to overlay one
    * document. `None` when there is no PC backend (the caller falls back to the disk index).
    */
  def bufferOnly(fileUri: URI, code: String, docUri: String): Option[Analyzer] =
    ctx.bufferOnly(fileUri, code, docUri).map(Analyzer(_))

  /** PC-only: the analyzer that answers about `uri` when the compiled index does not hold it — a
    * typecheck of the on-disk text under `root`. `None` when the index holds the document, or when
    * no fallback is possible (see [[SourceContext.unindexedFallback]]: the file must exist and a PC
    * backend must be available); a `Some` answer is PC-derived and should be marked `pcFallback`.
    */
  def unindexedFallback(root: Path, uri: DocumentUri): Option[Analyzer] =
    SourceContext.unindexedFallback(ctx, root, uri).map(Analyzer(_))
