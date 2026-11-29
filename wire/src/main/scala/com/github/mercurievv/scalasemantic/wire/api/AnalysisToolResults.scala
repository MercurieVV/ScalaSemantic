package com.github.mercurievv.scalasemantic.wire.api

import com.github.mercurievv.scalasemantic.model
import com.github.mercurievv.scalasemantic.model.FileReferences
import io.circe.Encoder
import sttp.tapir.Schema
import sttp.tapir.Schema.annotations.description

// Deliberate: every Double in these results is written as before (a whole value without `.0`),
// so the typed outputs stay byte-identical to the hand-built JSON they replaced (golden parity).
import CompactNumbers.given

// Wire shapes of the analysis tools: each result is encoded from these types, and its
// `outputSchema` is derived from the same types.
//
// The tools that return an analysis-module model as it is (`literal_tokens`, `contract_clauses`,
// `resolve_references`, `hole_context`) take its encoder and schema from the `wire` module, the
// same derivation either way — nothing is mirrored here.

/** `structure`: one module of the rollup. */
final case class StructureModule(
    @description("module name") module: String,
    @description("number of types") types: Int,
    @description("dependency-chain depth, 0 = foundation") layer: Int,
    @description("afferent coupling (fan-in)") ca: Int,
    @description("efferent coupling (fan-out)") ce: Int,
    @description("Ce/(Ca+Ce)") instability: Double,
    @description("true when in a module cycle") inCycle: Option[Boolean]
) derives Encoder.AsObject,
      Schema

final case class StructureEdge(
    @description("depending symbol") from: String,
    @description("depended-on symbol") to: String,
    @description("edge dimensions: extends, typeRef, memberType, call, implicit") dimensions: List[
      String
    ],
    @description("number of dependency observations collapsed into the edge") weight: Int
) derives Encoder.AsObject,
      Schema

final case class DimensionMetrics(ca: Int, ce: Int, instability: Double)
    derives Encoder.AsObject,
      Schema

final case class StructureSymbol(
    @description("SemanticDB symbol string") symbol: String,
    @description("display name") name: String,
    @description("owning module") module: String,
    @description("dependency-chain depth, 0 = foundation") layer: Int,
    @description("afferent coupling (fan-in)") ca: Int,
    @description("efferent coupling (fan-out)") ce: Int,
    @description("Ce/(Ca+Ce)") instability: Double,
    @description("PageRank importance") centrality: Double,
    @description("true when in a dependency cycle") inCycle: Option[Boolean],
    @description("metrics per edge dimension (with detailed: true)")
    perDimension: Option[Map[String, DimensionMetrics]]
) derives Encoder.AsObject,
      Schema

final case class StructureCycle(
    @description("edge dimension the cycle lives in") dimension: String,
    @description("symbols in the cycle") members: List[String]
) derives Encoder.AsObject,
      Schema

final case class StructureResult(
    @description("dimension the metrics were taken over") dimension: String,
    @description("ranking key") sort: String,
    @description("module rollup") modules: List[StructureModule],
    @description("symbol-level edges among the returned symbols") dependencies: List[
      StructureEdge
    ],
    @description("`from->to (weight)`, with CYCLE for mutual dependencies (absent when none)")
    moduleEdges: Option[List[String]],
    @description("ranked symbols") symbols: List[StructureSymbol],
    @description("dependency cycles (absent when none)") cycles: Option[List[StructureCycle]],
    @description("mermaid `graph TD` of moduleEdges (with graph: true)") mermaid: Option[String]
) derives Encoder.AsObject,
      Schema

/** `value_flow`. */
final case class FlowNode(
    @description("SemanticDB symbol string") symbol: String,
    @description("display name") name: String,
    @description("rendered type") `type`: Option[String],
    @description("`uri:line:col` of the binding") at: Option[String],
    @description("hops from the root") depth: Int,
    @description("method the binding lives in") enclosingMethod: Option[String],
    @description("binding kind") kind: Option[String]
) derives Encoder.AsObject,
      Schema

object FlowNode:
  def from(n: model.ValueFlowNode): FlowNode =
    FlowNode(
      symbol = n.symbol,
      name = n.displayName,
      `type` = Option.when(n.tpe.nonEmpty)(n.tpe),
      at = n.location.map(Locations.format),
      depth = n.depth,
      enclosingMethod = n.enclosingMethod,
      kind = Option.when(n.kind.nonEmpty)(n.kind)
    )

final case class FlowEdge(
    @description("source symbol") from: String,
    @description("target symbol") to: String,
    @description("how the value moves") relation: String,
    @description("`uri:line:col` of the hop") at: String,
    @description("parameter the value enters") paramName: Option[String],
    @description("sibling parameters of the same call") coParameters: Option[List[String]]
) derives Encoder.AsObject,
      Schema

final case class FlowTerminal(
    @description("symbol where the flow ended") symbol: String,
    @description("how the value leaves: return, sink, widening, …") classification: String,
    @description("`uri:line:col`") at: Option[String]
) derives Encoder.AsObject,
      Schema

object FlowTerminal:
  def from(t: model.ValueFlowTerminal): FlowTerminal =
    FlowTerminal(t.symbol, t.classification, t.at.map(Locations.format))

final case class ValueFlowOut(
    @description("the traced binding") root: FlowNode,
    @description("every binding reached, including the root") nodes: List[FlowNode],
    @description("hops between bindings (absent when none)") edges: Option[List[FlowEdge]],
    @description("flows stopped at a type widening (absent when none)")
    stoppedAt: Option[List[FlowTerminal]],
    @description("flows cut off by maxDepth (absent when none)")
    truncatedAt: Option[List[FlowTerminal]]
) derives Encoder.AsObject,
      Schema

object ValueFlowOut:
  /** The traced flow, an empty edge or terminal list left out. */
  def from(r: model.ValueFlowResult): ValueFlowOut =
    def nonEmpty[A, B](xs: List[A])(f: A => B): Option[List[B]] =
      Option.when(xs.nonEmpty)(xs.map(f))
    ValueFlowOut(
      root = FlowNode.from(r.root),
      nodes = r.nodes.map(FlowNode.from),
      edges = nonEmpty(r.edges)(e =>
        FlowEdge(
          from = e.from,
          to = e.to,
          relation = e.relation,
          at = Locations.format(e.at),
          paramName = e.paramName,
          coParameters = Option.when(e.coParameters.nonEmpty)(e.coParameters)
        )
      ),
      stoppedAt = nonEmpty(r.stoppedAt)(FlowTerminal.from),
      truncatedAt = nonEmpty(r.truncatedAt)(FlowTerminal.from)
    )

/** `smart_code_duplications`. */
final case class DuplicateOccurrence(
    @description("`uri:line:col`") location: String,
    @description("method the clone sits in") enclosingMethod: Option[String]
) derives Encoder.AsObject,
      Schema

final case class DuplicateGroup(
    @description("number of clones") occurrencesCount: Int,
    @description("AST size of each clone") astNodeCount: Int,
    @description("where the clones are") occurrences: List[DuplicateOccurrence]
) derives Encoder.AsObject,
      Schema

final case class DuplicateSnippet(
    @description("`uri:line:col`") location: String,
    @description("gutter-numbered source lines") snippet: String
) derives Encoder.AsObject,
      Schema

final case class DuplicateSourceGroup(
    @description("AST size of each clone") astNodeCount: Int,
    @description("clones with their source") occurrences: List[DuplicateSnippet]
) derives Encoder.AsObject,
      Schema

final case class DuplicationsResult(
    @description("number of clone groups") groupsCount: Int,
    @description("clone groups") groups: List[DuplicateGroup],
    @description("the same groups with source (with showSource: true)")
    groupsSource: Option[List[DuplicateSourceGroup]]
) derives Encoder.AsObject,
      Schema

object DuplicationsResult:
  /** The clone groups; with `snippet`, each again with every clone's source. */
  def of(
      groups: List[model.DuplicationGroup],
      snippet: Option[model.Location => String]
  ): DuplicationsResult =
    DuplicationsResult(
      groupsCount = groups.size,
      groups = groups.map(g =>
        DuplicateGroup(
          g.size,
          g.astNodeCount,
          g.occurrences.map(o =>
            DuplicateOccurrence(Locations.format(o.location), o.enclosingMethod)
          )
        )
      ),
      groupsSource = snippet.map(source =>
        groups.map(g =>
          DuplicateSourceGroup(
            g.astNodeCount,
            g.occurrences.map(o =>
              DuplicateSnippet(Locations.format(o.location), source(o.location))
            )
          )
        )
      )
    )

/** `resolve_references`: a file the presentation compiler could not check at all. */
final case class FileWithoutPc(
    @description("document uri") uri: String,
    @description("always \"no presentation compiler\"") error: String
) derives Encoder.AsObject,
      Schema

/** `resolve_references`: one answer per requested file — its references (marked when read from an
  * unindexed file on disk), or no presentation compiler to check it with. Untagged.
  */
enum FileReferencesAnswer:
  case Checked(refs: PcFallback[FileReferences])
  case Unchecked(file: FileWithoutPc)

  /** Whether the presentation compiler checked this file. */
  def checked: Boolean = this match
    case Checked(_)   => true
    case Unchecked(_) => false

object FileReferencesAnswer:
  def noPresentationCompiler(uri: String): FileReferencesAnswer =
    Unchecked(FileWithoutPc(uri, "no presentation compiler"))

  given (using enc: Encoder.AsObject[FileReferences]): Encoder.AsObject[FileReferencesAnswer] =
    Encoder.AsObject.instance:
      case Checked(r)   => Encoder.AsObject[PcFallback[FileReferences]].encodeObject(r)
      case Unchecked(f) => Encoder.AsObject[FileWithoutPc].encodeObject(f)

  given (using s: Schema[FileReferences]): Schema[FileReferencesAnswer] =
    Untagged.schema(List(summon[Schema[PcFallback[FileReferences]]], Schema.derived[FileWithoutPc]))

final case class ResolveReferencesResult(
    @description("one entry per requested file, in order") files: List[FileReferencesAnswer]
)

object ResolveReferencesResult:
  given (using Encoder.AsObject[FileReferences]): Encoder.AsObject[ResolveReferencesResult] =
    Encoder.AsObject.derived

  given (using Schema[FileReferences]): Schema[ResolveReferencesResult] = Schema.derived
