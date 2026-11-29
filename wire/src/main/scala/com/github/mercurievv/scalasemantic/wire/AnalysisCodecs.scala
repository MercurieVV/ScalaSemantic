package com.github.mercurievv.scalasemantic.wire

import com.github.mercurievv.scalasemantic.model
import com.github.mercurievv.scalasemantic.model.Clause
import com.github.mercurievv.scalasemantic.model.Contract
import com.github.mercurievv.scalasemantic.model.ContractResult
import com.github.mercurievv.scalasemantic.model.Enclosing
import com.github.mercurievv.scalasemantic.model.FileContracts
import com.github.mercurievv.scalasemantic.model.FileLiterals
import com.github.mercurievv.scalasemantic.model.FileReferences
import com.github.mercurievv.scalasemantic.model.HoleBinding
import com.github.mercurievv.scalasemantic.model.HoleContextResult
import com.github.mercurievv.scalasemantic.model.HoleExpected
import com.github.mercurievv.scalasemantic.model.HoleGiven
import com.github.mercurievv.scalasemantic.model.HoleMarker
import com.github.mercurievv.scalasemantic.model.HoleOmitted
import com.github.mercurievv.scalasemantic.model.HoleProducer
import com.github.mercurievv.scalasemantic.model.HoleType
import com.github.mercurievv.scalasemantic.model.Literal
import com.github.mercurievv.scalasemantic.model.LiteralResult
import com.github.mercurievv.scalasemantic.model.Reference
import com.github.mercurievv.scalasemantic.model.ReferenceResult
import com.github.mercurievv.scalasemantic.model.RenderedFile
import com.github.mercurievv.scalasemantic.model.RenderedRange
import com.github.mercurievv.scalasemantic.model.RenderedView
import io.circe.Encoder
import sttp.tapir.Schema

/** The JSON wire shape of the analysis models that tools return as they are (ADR 0006): circe
  * `Encoder`s and tapir `Schema`s, each derived once here so the encoder that writes a result and
  * the `outputSchema` that describes it cannot disagree. `analysis` itself stays JSON-free.
  *
  * Derivation is bottom-up: neither circe nor tapir derives a nested type on its own, so each type
  * is defined after the types it contains. An absent `Option` is an absent key on the wire (the
  * server's shared encode step drops `null`s), not an explicit `null`.
  */
object AnalysisCodecs:

  // ---- literal_tokens -----------------------------------------------------------------------
  given Encoder.AsObject[Enclosing] = Encoder.AsObject.derived
  given Schema[Enclosing] = Schema.derived
  given Encoder.AsObject[Literal] = Encoder.AsObject.derived
  given Schema[Literal] = Schema.derived
  given Encoder.AsObject[FileLiterals] = Encoder.AsObject.derived
  given Schema[FileLiterals] = Schema.derived
  given Encoder.AsObject[LiteralResult] = Encoder.AsObject.derived
  given Schema[LiteralResult] = Schema.derived

  // ---- contract_clauses ---------------------------------------------------------------------
  given Encoder.AsObject[Clause] = Encoder.AsObject.derived
  given Schema[Clause] = Schema.derived
  given Encoder.AsObject[Contract] = Encoder.AsObject.derived
  given Schema[Contract] = Schema.derived
  given Encoder.AsObject[FileContracts] = Encoder.AsObject.derived
  given Schema[FileContracts] = Schema.derived
  given Encoder.AsObject[ContractResult] = Encoder.AsObject.derived
  given Schema[ContractResult] = Schema.derived

  // ---- resolve_references -------------------------------------------------------------------
  given Encoder.AsObject[Reference] = Encoder.AsObject.derived
  given Schema[Reference] = Schema.derived
  given Encoder.AsObject[FileReferences] = Encoder.AsObject.derived
  given Schema[FileReferences] = Schema.derived
  given Encoder.AsObject[ReferenceResult] = Encoder.AsObject.derived
  given Schema[ReferenceResult] = Schema.derived

  // ---- hole_context -------------------------------------------------------------------------
  given Encoder.AsObject[HoleExpected] = Encoder.AsObject.derived
  given Schema[HoleExpected] = Schema.derived
  given Encoder.AsObject[HoleBinding] = Encoder.AsObject.derived
  given Schema[HoleBinding] = Schema.derived
  given Encoder.AsObject[HoleProducer] = Encoder.AsObject.derived
  given Schema[HoleProducer] = Schema.derived
  given Encoder.AsObject[HoleGiven] = Encoder.AsObject.derived
  given Schema[HoleGiven] = Schema.derived
  given Encoder.AsObject[HoleType] = Encoder.AsObject.derived
  given Schema[HoleType] = Schema.derived
  given Encoder.AsObject[HoleOmitted] = Encoder.AsObject.derived
  given Schema[HoleOmitted] = Schema.derived
  given Encoder.AsObject[HoleMarker] = Encoder.AsObject.derived
  given Schema[HoleMarker] = Schema.derived
  given Encoder.AsObject[HoleContextResult] = Encoder.AsObject.derived
  given Schema[HoleContextResult] = Schema.derived

  // ---- source views (annotated_source, symbol_source, source_around_position, source_ranges) --
  // A rendered view on the wire is an `api.SourceViewResult` (its encoder and schema derive from
  // that one type); each flag carries its reader-facing hint and is absent when it does not apply.

  /** The wire shape of a rendered slice of a file. */
  def sourceView(r: RenderedRange): api.SourceViewResult =
    sourceViewOut(r.view, r.pcFallback, None, None)

  /** The wire shape of a rendered whole file, with its digest and staleness. */
  def sourceView(f: RenderedFile): api.SourceViewResult =
    sourceViewOut(f.view, f.pcFallback, Some(f.sha256), f.stale)

  private def sourceViewOut(
      v: RenderedView,
      pcFallback: Boolean,
      sha256: Option[String],
      stale: Option[Boolean]
  ): api.SourceViewResult =
    api.SourceViewResult(
      uri = v.uri,
      format = v.format,
      annotationCount = v.annotationCount,
      legend = v.legend,
      source = v.source,
      sha256 = sha256,
      staleIndex = stale,
      staleHint = stale.filter(identity).map(_ => staleHint(v.uri)),
      pcFallback = Option.when(pcFallback)(true),
      pcFallbackHint = Option.when(pcFallback)(pcFallbackHint(v.uri)),
      note = None
    )

  // ---- edit plans (rename_plan, batch_rename_plan, move_plan, extract_method_plan) -----------
  // A plan on the wire is its compact `api` result: edits as `uri:line:startCol-endCol`, locations
  // as `uri:line:col`, and an empty list (or import side) absent.

  /** The wire shape of a rename plan. */
  def plan(p: model.RenamePlan): api.RenamePlanResult =
    api.RenamePlanResult(
      p.symbol,
      renaming(p),
      p.editCount,
      p.edits.map(e => editRange(e.uri, e.range))
    )

  /** The wire shape of a batch of renames, with the edit ranges that conflict. */
  def plan(b: model.BatchRenamePlan): api.BatchRenamePlanResult =
    api.BatchRenamePlanResult(
      perSymbol = b.perSymbol.map(p => api.RenameSummary(p.symbol, renaming(p), p.editCount)),
      combinedEditCount = b.combinedEdits.size,
      combinedEdits = b.combinedEdits.map(e => editRange(e.uri, e.range)),
      conflictCount = b.conflicts.size,
      conflicts = nonEmpty(b.conflicts)(c =>
        api.RenameConflict(editRange(c.uriA, c.rangeA), editRange(c.uriB, c.rangeB), c.reason)
      )
    )

  /** The wire shape of a move plan. */
  def plan(p: model.MovePlan): api.MovePlanResult =
    def present(s: String): Option[String] = Option.when(s.nonEmpty)(s)
    api.MovePlanResult(
      symbol = p.symbol,
      move = s"${p.fromFqn} -> ${p.toFqn}",
      definition = p.definition.map(api.Locations.format),
      referenceCount = p.references.size,
      references = nonEmpty(p.references)(api.Locations.format),
      imports = nonEmpty(p.imports)(i =>
        api.ImportEdit(i.uri, present(i.removeImport), present(i.addImport))
      )
    )

  /** The wire shape of an extract-method plan. */
  def plan(p: model.ExtractMethodPlan): api.ExtractMethodPlanResult =
    api.ExtractMethodPlanResult(
      uri = p.uri,
      enclosingMethod = p.enclosingMethod.map(_.displayName),
      signature = p.signature,
      call = p.call,
      parameters = nonEmpty(p.parameters)(b => s"${b.name}: ${b.tpe}"),
      returns = nonEmpty(p.returns)(b => s"${b.name}: ${b.tpe}"),
      returnType = p.returnType
    )

  /** `uri:line:startCol-endCol` (0-based): the start line, and the columns the edit spans. */
  private def editRange(uri: String, r: model.Range): String =
    s"$uri:${r.start.line}:${r.start.character}-${r.end.character}"

  private def renaming(p: model.RenamePlan): String = s"${p.fromName} -> ${p.toName}"

  private def nonEmpty[A, B](xs: List[A])(f: A => B): Option[List[B]] =
    Option.when(xs.nonEmpty)(xs.map(f))

  /** Why a PC-fallback answer about `uri` may have gaps (`pcFallbackHint` on the wire). */
  def pcFallbackHint(uri: String): String =
    s"'$uri' has no compiled SemanticDB entry (it may not compile, or hasn't been built yet), " +
      "so this answer comes from the presentation compiler's best-effort typecheck of the file " +
      "alone, not the project's compiled index — expect gaps where the PC also can't resolve a " +
      "type."

  /** What a stale index means for the notes on `uri` (`staleHint` on the wire). */
  def staleHint(uri: String): String =
    s"'$uri' has changed since it was last compiled: these " +
      "annotations describe the compiled version, so a note may name code " +
      "the file no longer contains. Recompile and call refresh_workspace " +
      "for annotations that match this text."
