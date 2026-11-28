package com.github.mercurievv.scalasemantic.analysis

import com.github.mercurievv.scalasemantic.analysis.callgraph.CallGraphService
import com.github.mercurievv.scalasemantic.analysis.graph.StructureMetrics
import com.github.mercurievv.scalasemantic.analysis.implicits.ImplicitService
import com.github.mercurievv.scalasemantic.analysis.plans.PlanService
import com.github.mercurievv.scalasemantic.analysis.symbols.SymbolQueries
import com.github.mercurievv.scalasemantic.analysis.source.SourceService
import com.github.mercurievv.scalasemantic.analysis.symbols.SymbolService
import com.github.mercurievv.scalasemantic.model.*
import com.github.mercurievv.scalasemantic.model.InputTypes.*
import stainless.annotation.pure

import java.net.URI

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
  * ([[ImplicitService]]), [[callGraph]] ([[CallGraphService]]) and [[plans]] ([[PlanService]]);
  * type and signature rendering lives in `render.TypeRenderer`. The methods still here are the
  * structure and duplication tools.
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

  /** True when no `*.semanticdb` file was found/loaded at all — SemanticDB likely isn't enabled or
    * the project hasn't been compiled yet, as opposed to a query simply matching nothing.
    */
  def isIndexEmpty: Boolean = index.documents.isEmpty

  /** True when the index holds a compiled document for `uri` — distinguishes "file not
    * compiled/indexed" from "compiled but nothing matched" without running the query.
    */
  def isDocumentIndexed(uri: DocumentUri): Boolean = index.document(uri.value).isDefined

  /** An analyzer whose index has `code` (the live contents of the file at `fileUri`) overlaid via
    * the presentation compiler, the overlaid document keyed by `docUri` so it replaces the matching
    * disk document. `fileUri` must point at a real on-disk path (the PC reads `code`, but needs a
    * resolvable file path); `docUri` is how the index addresses that file (relative to project
    * root). The returned analyzer answers every query against that fresher world; the
    * position-local tools ([[typeAtPosition]], [[methodSignature]]) benefit most, since they
    * describe a single file. Without a PC backend this is a no-op returning `this`.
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

  // --- smart-code-duplications ----------------------------------------------

  def analyzeDuplications(
      root: java.nio.file.Path,
      minSize: PositiveInt,
      pathFilter: Option[String] = None
  ): DuplicationsResult =
    DuplicationAnalyzer.analyze(index, root, minSize.value, pathFilter)

  // --- structure / dependency metrics ---------------------------------------

  /** Multi-relational dependency metrics for the whole project: per in-project type, the coupling
    * (Ca/Ce/instability), layer, centrality and cycle membership across the
    * `extends`/`memberType`/`call`/`implicit` graphs and their combined overlay, plus a module
    * rollup, the module coupling surface, and the list of dependency cycles. Memoised — the whole
    * graph is built once per analyzer and shared by [[structure]] and [[metricsOf]].
    */
  def structure(): StructureResult = structureResult

  @pure
  def rankedStructureSymbols(
      dimension: StructureDimension,
      sort: StructureSort,
      limit: PositiveInt,
      pathFilter: Option[String] = None
  ): List[(SymbolStructure, DimensionMetrics)] =
    val keepModule = SymbolQueries.globMatcher(pathFilter.filter(_.nonEmpty))
    structureResult.symbols
      .filter(sym => keepModule(sym.module))
      .map(sym => sym -> selectedMetrics(sym, dimension))
      .sortBy((_, metrics) => -rankStructureMetrics(metrics, sort))
      .take(limit.value)
      .ensuring(res => res.size <= limit.value)

  private lazy val structureResult: StructureResult = StructureMetrics(index).result()

  private lazy val structureBySymbol: Map[String, SymbolStructure] =
    structureResult.symbols.iterator.map(sym => sym.symbol -> sym).toMap

  @pure
  private def selectedMetrics(
      symbol: SymbolStructure,
      dimension: StructureDimension
  ): DimensionMetrics =
    dimension match
      case StructureDimension.Combined => symbol.combined
      case other => symbol.perDimension.getOrElse(other.value, symbol.combined)

  @pure
  private def rankStructureMetrics(metrics: DimensionMetrics, sort: StructureSort): Double =
    sort match
      case StructureSort.Afferent    => metrics.afferent.toDouble
      case StructureSort.Efferent    => metrics.efferent.toDouble
      case StructureSort.Instability => metrics.instability
      case StructureSort.Layer       => metrics.layer.toDouble
      case StructureSort.Centrality  => metrics.centrality
      case StructureSort.SccSize     => metrics.sccSize.toDouble

  /** The structural metrics for one type symbol, if it is an in-project type node — for badging the
    * results of other tools (find_symbol, class_hierarchy) with its layer/centrality/cycle status.
    */
  @pure
  def metricsOf(symbol: String): Option[SymbolStructure] = structureBySymbol.get(symbol)
