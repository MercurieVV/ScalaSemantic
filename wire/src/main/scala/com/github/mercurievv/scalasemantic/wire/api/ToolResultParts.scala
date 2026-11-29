package com.github.mercurievv.scalasemantic.wire.api

import io.circe.Encoder
import io.circe.Json
import sttp.tapir.FieldName
import sttp.tapir.Schema
import sttp.tapir.Schema.annotations.description
import sttp.tapir.SchemaType

/** `{symbol, found:false}` — the symbol did not resolve. `found` is always `false`; server wrappers
  * key empty-result hints off it.
  */
final case class NotFoundResult(
    @description("the symbol that did not resolve") symbol: String,
    @description("always false") found: Boolean
) derives Encoder.AsObject,
      Schema

/** `{candidates, note}` — a file path matched several symbols; re-call with one of them. */
final case class CandidatesResult(
    @description("symbols defined by the file; re-call with exactly one") candidates: List[String],
    @description("how to proceed") note: String
) derives Encoder.AsObject,
      Schema

object CandidatesResult:
  def of(symbols: List[String]): CandidatesResult =
    CandidatesResult(symbols, "file defines multiple symbols; re-call with one symbol")

/** One reference location, with surrounding source lines when `contextLines` > 0. */
final case class UsageHitOut(
    @description("uri:line:col") location: String,
    @description("surrounding source lines") context: Option[List[String]]
) derives Encoder.AsObject,
      Schema

/** The three outcomes of a tool that accepts a symbol or a file path: nothing resolved, the file is
  * ambiguous, or exactly one symbol answered. Encoded untagged — the wire shape is each variant's
  * own object, discriminated by its fields (`found:false`, `candidates`).
  */
enum Lookup[+A]:
  case Found(value: A)
  case Missing(symbol: String)
  case Ambiguous(candidates: List[String])

object Lookup:
  given [A](using enc: Encoder[A]): Encoder[Lookup[A]] = Encoder.instance:
    case Found(a)         => enc(a)
    case Missing(s)       => Encoder[NotFoundResult].apply(NotFoundResult(s, found = false))
    case Ambiguous(names) => Encoder[CandidatesResult].apply(CandidatesResult.of(names))

  given [A](using found: Schema[A]): Schema[Lookup[A]] =
    Untagged.schema(
      List(found, Schema.derived[NotFoundResult], Schema.derived[CandidatesResult])
    )

/** The two outcomes of a tool whose miss is an answer, not an error: the value, or
  * `{symbol, found:false}`. Untagged, like [[Lookup]] without its ambiguous case.
  */
enum OrNotFound[+A]:
  case Found(value: A)
  case Missing(symbol: String)

object OrNotFound:
  given [A](using enc: Encoder[A]): Encoder[OrNotFound[A]] = Encoder.instance:
    case Found(a)   => enc(a)
    case Missing(s) => Encoder[NotFoundResult].apply(NotFoundResult(s, found = false))

  given [A](using found: Schema[A]): Schema[OrNotFound[A]] =
    Untagged.schema(List(found, Schema.derived[NotFoundResult]))

/** The answer of a tool whose miss is `{found:false}` with nothing else to say: the value, or
  * [[PositionMissing]]. Untagged.
  */
enum Presence[+A]:
  case Found(value: A)
  case Absent

object Presence:
  given [A](using enc: Encoder[A]): Encoder[Presence[A]] = Encoder.instance:
    case Found(a) => enc(a)
    case Absent   => Encoder[PositionMissing].apply(PositionMissing(found = false))

  given [A](using found: Schema[A]): Schema[Presence[A]] =
    Untagged.schema(List(found, Schema.derived[PositionMissing]))

/** `value` as answered, or answered by the presentation compiler from the on-disk text of a file
  * the index does not hold: then `pcFallback: true` and the hint follow the value's own fields.
  */
enum PcFallback[+A]:
  case Plain(value: A)
  case Marked(value: A, pcFallbackHint: String)

object PcFallback:
  /** `value`, marked when `pcFallbackHint` is set. */
  def of[A](value: A, pcFallbackHint: Option[String]): PcFallback[A] =
    pcFallbackHint.fold[PcFallback[A]](Plain(value))(Marked(value, _))

  /** Why a PC-fallback answer about `uri` may have gaps (`pcFallbackHint` on the wire). */
  def hint(uri: String): String =
    s"'$uri' has no compiled SemanticDB entry (it may not compile, or hasn't been built yet), " +
      "so this answer comes from the presentation compiler's best-effort typecheck of the file " +
      "alone, not the project's compiled index — expect gaps where the PC also can't resolve a " +
      "type."

  given [A](using enc: Encoder.AsObject[A]): Encoder.AsObject[PcFallback[A]] =
    Encoder.AsObject.instance:
      case Plain(v)     => enc.encodeObject(v)
      case Marked(v, h) =>
        enc.encodeObject(v).add("pcFallback", Json.True).add("pcFallbackHint", Json.fromString(h))

  /** `A`'s fields followed by the two optional marks. */
  given [A](using s: Schema[A]): Schema[PcFallback[A]] = s.schemaType match
    case SchemaType.SProduct(fields) =>
      val own = fields.map(f =>
        SchemaType.SProductField[PcFallback[A], f.FieldType](f.name, f.schema, _ => None)
      )
      Schema(SchemaType.SProduct(own ++ marks[PcFallback[A]]), description = s.description)
    case _ => s.as[PcFallback[A]]

  private def marks[T]: List[SchemaType.SProductField[T]] = List(
    SchemaType.SProductField[T, Option[Boolean]](
      FieldName("pcFallback"),
      Schema.schemaForBoolean.asOption
        .description("true when answered by the presentation compiler (file not in the index)"),
      _ => None
    ),
    SchemaType.SProductField[T, Option[String]](
      FieldName("pcFallbackHint"),
      Schema.schemaForString.asOption.description("why the answer may have gaps (with pcFallback)"),
      _ => None
    )
  )

/** A `Double` as the results have always been written: a whole value without its `.0`. */
object CompactNumbers:
  /** `d` rounded to three decimals, as metrics such as `centrality` are reported. */
  def round3(d: Double): Double = math.round(d * 1000.0) / 1000.0

  given Encoder[Double] = Encoder.instance(d =>
    if d.isWhole && math.abs(d) < 1e15 then Json.fromLong(d.toLong) else Json.fromDoubleOrNull(d)
  )

/** The schema of an untagged union: the wire value is exactly one of the alternatives' own objects.
  * An alternative that is itself a union contributes its alternatives, so nesting two untagged
  * unions stays one flat `oneOf`.
  */
object Untagged:
  def schema[A](alts: List[Schema[?]]): Schema[A] =
    val flat = alts.flatMap(s =>
      s.schemaType match
        case SchemaType.SCoproduct(subs, _) => subs
        case _                              => List(s)
    )
    Schema(SchemaType.SCoproduct[A](flat, None)(_ => None))

/** How a source location is written on the wire, as a compact string (0-based). */
object Locations:
  /** `uri:line:col`: where the location starts. */
  def format(l: com.github.mercurievv.scalasemantic.model.Location): String =
    s"${l.uri}:${l.range.start.line}:${l.range.start.character}"

  /** `uri:line:startCol-endCol`: an edit's start line and the columns it spans. */
  def formatEdit(uri: String, r: com.github.mercurievv.scalasemantic.model.Range): String =
    s"$uri:${r.start.line}:${r.start.character}-${r.end.character}"

/** A list that is absent on the wire when it is empty. */
object OptionalList:
  def of[A, B](xs: List[A])(f: A => B): Option[List[B]] = Option.when(xs.nonEmpty)(xs.map(f))
