package com.github.mercurievv.scalasemantic.analysis.structure

import com.github.mercurievv.scalasemantic.analysis.AnalysisContext
import com.github.mercurievv.scalasemantic.analysis.symbols.SymbolQueries
import com.github.mercurievv.scalasemantic.model.*
import com.github.mercurievv.scalasemantic.model.InputTypes.*
import stainless.annotation.pure

/** The project-wide structure tools: code duplications and the multi-relational dependency metrics.
  * Everything it reads is its [[AnalysisContext]], so a rebuilt or buffer-overlaid context yields
  * fresh metrics. The graph is built once per service by [[StructureMetrics]] and shared by
  * [[structure]], [[rankedStructureSymbols]] and [[metricsOf]].
  */
final class StructureService(val ctx: AnalysisContext):

  import ctx.index

  // --- smart-code-duplications ----------------------------------------------

  def analyzeDuplications(
      root: java.nio.file.Path,
      minSize: PositiveInt,
      pathFilter: Option[String] = None
  ): DuplicationsResult =
    DuplicationsResult(DuplicationAnalyzer.analyze(index, root, minSize.value, pathFilter))

  // --- structure / dependency metrics ---------------------------------------

  /** Multi-relational dependency metrics for the whole project: per in-project type, the coupling
    * (Ca/Ce/instability), layer, centrality and cycle membership across the
    * `extends`/`memberType`/`call`/`implicit` graphs and their combined overlay, plus a module
    * rollup, the module coupling surface, and the list of dependency cycles. Memoised — the whole
    * graph is built once per service and shared by [[structure]] and [[metricsOf]].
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
