package com.github.mercurievv.scalasemantic.wire.api

import com.github.mercurievv.scalasemantic.model
import io.circe.Encoder
import sttp.tapir.Schema
import sttp.tapir.Schema.annotations.description

// Wire shapes of the read-only edit-plan tools: each result is encoded from these types, and its
// `outputSchema` is derived from the same types. Each result's companion `from` projects the
// engine's plan onto it.

/** `rename_plan`. Each edit is `uri:line:startCol-endCol` (0-based). */
final case class RenamePlanResult(
    @description("the symbol being renamed") symbol: String,
    @description("`old -> new`") rename: String,
    @description("number of edits") editCount: Int,
    @description("`uri:line:startCol-endCol` per occurrence (0-based)") edits: List[String]
) derives Encoder.AsObject,
      Schema

object RenamePlanResult:
  /** The wire shape of a rename plan. */
  def from(p: model.RenamePlan): RenamePlanResult =
    RenamePlanResult(
      p.symbol,
      renaming(p),
      p.editCount,
      p.edits.map(e => Locations.formatEdit(e.uri, e.range))
    )

  private[api] def renaming(p: model.RenamePlan): String = s"${p.fromName} -> ${p.toName}"

final case class RenameSummary(
    @description("the symbol being renamed") symbol: String,
    @description("`old -> new`") rename: String,
    @description("number of edits for this symbol") editCount: Int
) derives Encoder.AsObject,
      Schema

final case class RenameConflict(
    @description("`uri:line:startCol-endCol` of the first overlapping edit") rangeA: String,
    @description("`uri:line:startCol-endCol` of the second overlapping edit") rangeB: String,
    @description("why they conflict") reason: String
) derives Encoder.AsObject,
      Schema

/** `batch_rename_plan`: one `rename_plan` per entry, plus literal edit-range conflicts. */
final case class BatchRenamePlanResult(
    @description("per-symbol summaries, in request order") perSymbol: List[RenameSummary],
    @description("number of edits across all renames") combinedEditCount: Int,
    @description("every edit, `uri:line:startCol-endCol`") combinedEdits: List[String],
    @description("number of overlapping edit ranges") conflictCount: Int,
    @description("overlapping edit ranges (absent when none)")
    conflicts: Option[List[RenameConflict]]
) derives Encoder.AsObject,
      Schema

object BatchRenamePlanResult:
  /** The wire shape of a batch of renames, with the edit ranges that conflict. */
  def from(b: model.BatchRenamePlan): BatchRenamePlanResult =
    BatchRenamePlanResult(
      perSymbol =
        b.perSymbol.map(p => RenameSummary(p.symbol, RenamePlanResult.renaming(p), p.editCount)),
      combinedEditCount = b.combinedEdits.size,
      combinedEdits = b.combinedEdits.map(e => Locations.formatEdit(e.uri, e.range)),
      conflictCount = b.conflicts.size,
      conflicts = OptionalList.of(b.conflicts)(c =>
        RenameConflict(
          Locations.formatEdit(c.uriA, c.rangeA),
          Locations.formatEdit(c.uriB, c.rangeB),
          c.reason
        )
      )
    )

final case class ImportEdit(
    @description("file to edit") uri: String,
    @description("import to remove") remove: Option[String],
    @description("import to add") add: Option[String]
) derives Encoder.AsObject,
      Schema

/** `move_plan`. */
final case class MovePlanResult(
    @description("the symbol being moved") symbol: String,
    @description("`old FQN -> new FQN`") move: String,
    @description("`uri:line:col` of the definition to cut") definition: Option[String],
    @description("number of references") referenceCount: Int,
    @description("`uri:line:col` of every reference (absent when none)")
    references: Option[List[String]],
    @description("per-file imports to add/remove (absent when none)")
    imports: Option[List[ImportEdit]]
) derives Encoder.AsObject,
      Schema

object MovePlanResult:
  /** The wire shape of a move plan. */
  def from(p: model.MovePlan): MovePlanResult =
    def present(s: String): Option[String] = Option.when(s.nonEmpty)(s)
    MovePlanResult(
      symbol = p.symbol,
      move = s"${p.fromFqn} -> ${p.toFqn}",
      definition = p.definition.map(Locations.format),
      referenceCount = p.references.size,
      references = OptionalList.of(p.references)(Locations.format),
      imports = OptionalList.of(p.imports)(i =>
        ImportEdit(i.uri, present(i.removeImport), present(i.addImport))
      )
    )

/** `extract_method_plan`. */
final case class ExtractMethodPlanResult(
    @description("document uri") uri: String,
    @description("name of the enclosing method") enclosingMethod: Option[String],
    @description("the method to insert in the enclosing scope") signature: String,
    @description("the call that replaces the selection") call: String,
    @description("`name: Type` of each parameter (absent when none)")
    parameters: Option[List[String]],
    @description("`name: Type` of each value later code still uses (absent when none)")
    returns: Option[List[String]],
    @description("the extracted method's return type") returnType: String
) derives Encoder.AsObject,
      Schema

object ExtractMethodPlanResult:
  /** The wire shape of an extract-method plan. */
  def from(p: model.ExtractMethodPlan): ExtractMethodPlanResult =
    ExtractMethodPlanResult(
      uri = p.uri,
      enclosingMethod = p.enclosingMethod.map(_.displayName),
      signature = p.signature,
      call = p.call,
      parameters = OptionalList.of(p.parameters)(b => s"${b.name}: ${b.tpe}"),
      returns = OptionalList.of(p.returns)(b => s"${b.name}: ${b.tpe}"),
      returnType = p.returnType
    )
