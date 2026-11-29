package com.github.mercurievv.scalasemantic.wire.api

import com.github.mercurievv.scalasemantic.model.OutlineEntry
import com.github.mercurievv.scalasemantic.model.RenderedFile
import com.github.mercurievv.scalasemantic.model.RenderedRange
import com.github.mercurievv.scalasemantic.model.RenderedView
import com.github.mercurievv.scalasemantic.model.TextMatch
import io.circe.Encoder
import sttp.tapir.Schema
import sttp.tapir.Schema.annotations.description

// Wire shapes of the source/position tools: each result is encoded from these types, and its
// `outputSchema` is derived from the same types.

/** `type_at_position` hit: the most specific symbol at the position. Always wrapped in
  * [[PcFallback]]; marked only when the presentation compiler answered.
  */
final case class PositionHit(
    @description("SemanticDB symbol string — pass it to the other tools") symbol: String,
    @description("display name") name: String,
    @description("rendered type of the symbol at the position") `type`: String
) derives Encoder.AsObject,
      Schema

/** `{found:false}` — nothing at that position. */
final case class PositionMissing(@description("always false") found: Boolean)
    derives Encoder.AsObject,
      Schema

final case class SearchHit(
    @description("document uri") uri: String,
    @description("0-based line") line: Int,
    @description("the matching line's text") text: String
) derives Encoder.AsObject,
      Schema

object SearchHit:
  def from(m: TextMatch): SearchHit = SearchHit(m.uri, m.line, m.text)

final case class SearchTextResult(
    @description("the query as given") query: String,
    @description("number of hits returned") count: Int,
    @description("hits in file order, capped by `limit`") hits: List[SearchHit]
) derives Encoder.AsObject,
      Schema

/** A read of (a slice of) a file: `annotated_source`, `symbol_source`, `source_around_position`.
  * Built from the engine's rendered views by `SourceViewResult.from`.
  */
final case class SourceViewResult(
    @description("document uri") uri: String,
    @description("annotated | compilable | plain | diff | enriched") format: String,
    @description("number of compiler notes in `source`") annotationCount: Int,
    @description("how to read `source`") legend: String,
    @description("the rendered source") source: String,
    @description("sha256 of the whole file; pass as baseHash when writing it back")
    sha256: Option[String],
    @description("false/true: whether the file changed since the compile the notes come from")
    staleIndex: Option[Boolean],
    @description("what a stale index means (with staleIndex: true)") staleHint: Option[String],
    @description("true when answered by the presentation compiler (file not in the index)")
    pcFallback: Option[Boolean],
    @description("why the answer may have gaps (with pcFallback)") pcFallbackHint: Option[String],
    @description("an ambiguous name resolved to its first match (symbol_source)")
    note: Option[String]
) derives Encoder.AsObject,
      Schema

object SourceViewResult:

  /** The wire shape of a rendered slice of a file. */
  def from(r: RenderedRange): SourceViewResult =
    of(r.view, r.pcFallback, None, None)

  /** The wire shape of a rendered whole file, with its digest and staleness. */
  def from(f: RenderedFile): SourceViewResult =
    of(f.view, f.pcFallback, Some(f.sha256), f.stale)

  // Each flag carries its reader-facing hint and is absent when it does not apply.
  private def of(
      v: RenderedView,
      pcFallback: Boolean,
      sha256: Option[String],
      stale: Option[Boolean]
  ): SourceViewResult =
    SourceViewResult(
      uri = v.uri,
      format = v.format,
      annotationCount = v.annotationCount,
      legend = v.legend,
      source = v.source,
      sha256 = sha256,
      staleIndex = stale,
      staleHint = stale.filter(identity).map(_ => staleHint(v.uri)),
      pcFallback = Option.when(pcFallback)(true),
      pcFallbackHint = Option.when(pcFallback)(PcFallback.hint(v.uri)),
      note = None
    )

  /** What a stale index means for the notes on `uri` (`staleHint` on the wire). */
  def staleHint(uri: String): String =
    s"'$uri' has changed since it was last compiled: these " +
      "annotations describe the compiled version, so a note may name code " +
      "the file no longer contains. Recompile and call refresh_workspace " +
      "for annotations that match this text."

/** `annotated_source` in write mode. */
final case class SourceWriteResult(
    @description("document uri") uri: String,
    @description("always true") written: Boolean,
    @description("bytes saved") bytesWritten: Int,
    @description("sha256 of the saved file") sha256: String,
    @description("whether the text differs from before") changed: Boolean,
    @description("unified diff of the change") diff: String
) derives Encoder.AsObject,
      Schema

/** `annotated_source`'s two modes: the file read, or the edited text written back. Untagged. */
enum SourceAccess:
  case Read(view: SourceViewResult)
  case Written(write: SourceWriteResult)

object SourceAccess:
  given Encoder.AsObject[SourceAccess] = Encoder.AsObject.instance:
    case Read(v)    => Encoder.AsObject[SourceViewResult].encodeObject(v)
    case Written(w) => Encoder.AsObject[SourceWriteResult].encodeObject(w)

  given Schema[SourceAccess] =
    Untagged.schema(List(Schema.derived[SourceViewResult], Schema.derived[SourceWriteResult]))

/** `{uri, found:false}` — the file is unknown or missing on disk. */
final case class UriNotFound(
    @description("the uri that did not resolve") uri: String,
    @description("always false") found: Boolean,
    @description("true when answered by the presentation compiler") pcFallback: Option[Boolean],
    @description("why the answer may have gaps (with pcFallback)") pcFallbackHint: Option[String]
) derives Encoder.AsObject,
      Schema

object UriNotFound:
  /** `uri` is unknown or missing on disk; `pcFallbackHint` set when the PC fallback was tried. */
  def of(uri: String, pcFallbackHint: Option[String] = None): UriNotFound =
    UriNotFound(uri, found = false, pcFallbackHint.map(_ => true), pcFallbackHint)

/** The answer of a tool that reads one file: the value, or `{uri, found:false}` when the file is
  * unknown or missing on disk. Encoded untagged — the wire shape is each variant's own object.
  */
enum FileAnswer[+A]:
  case Found(value: A)
  case Missing(missing: UriNotFound)

object FileAnswer:
  /** `uri` is unknown or missing on disk; `pcFallbackHint` set when the PC fallback was tried. */
  def missing(uri: String, pcFallbackHint: Option[String] = None): FileAnswer[Nothing] =
    Missing(UriNotFound.of(uri, pcFallbackHint))

  given [A](using enc: Encoder.AsObject[A]): Encoder.AsObject[FileAnswer[A]] =
    Encoder.AsObject.instance:
      case Found(a)   => enc.encodeObject(a)
      case Missing(m) => Encoder.AsObject[UriNotFound].encodeObject(m)

  given [A](using found: Schema[A]): Schema[FileAnswer[A]] =
    Untagged.schema(List(found, Schema.derived[UriNotFound]))

/** `document_outline`. Entries nest through [[OutlineEntryOut]]. */
final case class DocumentOutlineResult(
    @description("document uri") uri: String,
    @description("true when outlined from the supplied `source` buffer") liveSource: Option[
      Boolean
    ],
    @description("true when narrowed by query/symbol/kind/maxDepth") filtered: Option[Boolean],
    @description("declarations nested by scope") outline: List[OutlineEntryOut],
    @description("true when answered by the presentation compiler") pcFallback: Option[Boolean],
    @description("why the answer may have gaps (with pcFallback)") pcFallbackHint: Option[String]
) derives Encoder.AsObject

object DocumentOutlineResult:
  /** The outline of `uri`: `entries` projected for the wire, the flags set only when true. */
  def of(
      uri: String,
      liveSource: Boolean,
      filtered: Boolean,
      entries: List[OutlineEntry],
      pcFallbackHint: Option[String]
  ): DocumentOutlineResult =
    DocumentOutlineResult(
      uri = uri,
      liveSource = Option.when(liveSource)(true),
      filtered = Option.when(filtered)(true),
      outline = entries.map(OutlineEntryOut.from),
      pcFallback = pcFallbackHint.map(_ => true),
      pcFallbackHint = pcFallbackHint
    )

  given Schema[DocumentOutlineResult] =
    import OutlineSchemas.given
    Schema.derived

/** One outline node. Recursive: must not `derives Schema` (see [[RecursiveSchemaDerivation]]). */
final case class OutlineEntryOut(
    @description("display name") name: String,
    @description("CLASS, TRAIT, OBJECT, METHOD, …") kind: String,
    @description("0-based definition line") line: Int,
    @description("rendered signature") signature: Option[String],
    @description("SemanticDB symbol string") symbol: String,
    @description("nested declarations") children: Option[List[OutlineEntryOut]]
) derives Encoder.AsObject

object OutlineEntryOut:
  /** An outline entry and its nested ones, an empty signature or child list left out. */
  def from(e: OutlineEntry): OutlineEntryOut =
    OutlineEntryOut(
      name = e.name,
      kind = e.kind.value,
      line = e.line,
      signature = Option.when(e.signature.nonEmpty)(e.signature),
      symbol = e.symbol,
      children = Option.when(e.children.nonEmpty)(e.children.map(from))
    )

/** `source_ranges`: one answer per requested range. Encoded untagged, discriminated by `found`. */
sealed trait RangeAnswer derives Schema

object RangeAnswer:
  /** The rendered `view` of a range, answering the `target`/`requestedRange` asked for. */
  def slice(v: SourceViewResult, target: String, requestedRange: String): RangeAnswer =
    RangeSlice(
      uri = v.uri,
      format = v.format,
      annotationCount = v.annotationCount,
      legend = v.legend,
      source = v.source,
      pcFallback = v.pcFallback,
      pcFallbackHint = v.pcFallbackHint,
      target = target,
      requestedRange = requestedRange,
      found = true
    )

  /** A target (or one of its ranges) that did not resolve, and why. */
  def missing(target: String, requestedRange: Option[String], error: String): RangeAnswer =
    RangeMissing(target, requestedRange, found = false, error)

  given Encoder.AsObject[RangeAnswer] = Encoder.AsObject.instance:
    case s: RangeSlice   => Encoder.AsObject[RangeSlice].encodeObject(s)
    case m: RangeMissing => Encoder.AsObject[RangeMissing].encodeObject(m)

/** A resolved slice: the rendered view of the range, then what was asked for. */
final case class RangeSlice(
    @description("document uri") uri: String,
    @description("always enriched") format: String,
    @description("number of compiler notes in `source`") annotationCount: Int,
    @description("how to read `source`") legend: String,
    @description("the gutter-numbered, annotated lines") source: String,
    @description("true when answered by the presentation compiler") pcFallback: Option[Boolean],
    @description("why the answer may have gaps (with pcFallback)") pcFallbackHint: Option[String],
    @description("the target as requested") target: String,
    @description("`start-end` as requested") requestedRange: String,
    @description("always true") found: Boolean
) extends RangeAnswer derives Encoder.AsObject, Schema

/** A target or range that did not resolve. */
final case class RangeMissing(
    @description("the target as requested") target: String,
    @description("`start-end` as requested") requestedRange: Option[String],
    @description("always false") found: Boolean,
    @description("why it did not resolve") error: String
) extends RangeAnswer derives Encoder.AsObject, Schema

final case class SourceRangesResult(
    @description("the query as given") query: String,
    @description("one entry per requested range, in order") results: List[RangeAnswer]
) derives Encoder.AsObject,
      Schema
