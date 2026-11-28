package com.github.mercurievv.scalasemantic.wire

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
import com.github.mercurievv.scalasemantic.model.ResolutionError
import io.circe.Encoder
import io.circe.Json
import io.circe.JsonObject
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
  // Encoded through their `outputSchema` type `api.SourceViewResult`, so the two cannot disagree;
  // each flag carries its reader-facing hint and is an absent key when it does not apply.
  given Encoder.AsObject[api.SourceViewResult] =
    Encoder.AsObject.derived[api.SourceViewResult].mapJsonObject(_.filter((_, v) => !v.isNull))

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

  given Encoder.AsObject[RenderedRange] =
    Encoder
      .AsObject[api.SourceViewResult]
      .contramapObject(r => sourceViewOut(r.view, r.pcFallback, None, None))

  given Encoder.AsObject[RenderedFile] =
    Encoder
      .AsObject[api.SourceViewResult]
      .contramapObject(f => sourceViewOut(f.view, f.pcFallback, Some(f.sha256), f.stale))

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

  // ---- symbol-argument resolution -----------------------------------------------------------

  /** A [[ResolutionError]] on the wire: `{error}` holding the message a tool error has always
    * carried, plus the symbols it names (`candidates` of a file, else `suggestions`), if any.
    */
  given Encoder.AsObject[ResolutionError] = Encoder.AsObject.instance: e =>
    JsonObject.fromIterable(
      ("error" -> Json.fromString(ResolutionError.message(e))) ::
        ResolutionError
          .named(e)
          .toList
          .map((key, symbols) => key -> Json.fromValues(symbols.map(Json.fromString)))
    )
