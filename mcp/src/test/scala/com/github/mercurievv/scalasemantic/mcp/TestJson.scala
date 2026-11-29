package com.github.mercurievv.scalasemantic.mcp

import com.github.mercurievv.scalasemantic.mcp.protocol.JsonText
import io.circe.Json
import io.circe.parser

import scala.collection.immutable.ListMap

/** Test-only JSON ergonomics: terse construction of requests (`TestJson.obj("symbol" -> s)`) and
  * reads that fail the test loudly (`res("key")`, `.str`, `.arr`; import `TestJsonOps.*`).
  * Production code uses circe directly and the typed protocol in [[protocol]].
  */
object TestJson:

  /** Anything that can sit in a hand-built object or array. */
  type V = Json | String | Int | Long | Double | Boolean

  val Null: Json = Json.Null

  private def toJson(v: V): Json = v match
    case j: Json    => j
    case s: String  => Json.fromString(s)
    case i: Int     => Json.fromInt(i)
    case l: Long    => Json.fromLong(l)
    case d: Double  => num(d)
    case b: Boolean => Json.fromBoolean(b)

  def obj(fields: (String, V)*): Json = Json.fromFields(fields.map((k, v) => k -> toJson(v)))

  def objOf(fields: Iterable[(String, Json)]): Json = Json.fromFields(fields)

  def arr(items: V*): Json = Json.fromValues(items.map(toJson))

  def arrOf(items: Iterable[Json]): Json = Json.fromValues(items)

  def str(s: String): Json = Json.fromString(s)

  def bool(b: Boolean): Json = Json.fromBoolean(b)

  def num(i: Int): Json = Json.fromInt(i)

  def num(l: Long): Json = Json.fromLong(l)

  /** A whole `Double` as an integer (`2`, not `2.0`), as the results are written. */
  def num(d: Double): Json =
    if d.isWhole && math.abs(d) < 1e15 then Json.fromLong(d.toLong) else Json.fromDoubleOrNull(d)

  def write(j: Json): String = j.noSpaces

  /** `indent > 0`: the server's human-facing text ([[JsonText.pretty]], two-space indent). */
  def write(j: Json, indent: Int): String = if indent <= 0 then j.noSpaces else JsonText.pretty(j)

  def read(s: String): Json = parser.parse(s).fold(e => sys.error(e.getMessage), identity)

end TestJson

/** Read helpers on `Json` that fail the test loudly; import `TestJsonOps.*`. */
object TestJsonOps:

  private def bad(what: String, j: Json): Nothing =
    sys.error(s"expected $what, got: ${j.noSpaces.take(80)}")

  extension (j: Json)
    def isNullValue: Boolean = j.isNull

    def pretty: String = JsonText.pretty(j)
    def strOpt: Option[String] = j.asString
    def str: String = j.asString.getOrElse(bad("a string", j))
    def boolOpt: Option[Boolean] = j.asBoolean
    def bool: Boolean = j.asBoolean.getOrElse(bad("a boolean", j))
    def numOpt: Option[Double] = j.asNumber.map(_.toDouble)
    def num: Double = j.asNumber.map(_.toDouble).getOrElse(bad("a number", j))
    def arrOpt: Option[List[Json]] = j.asArray.map(_.toList)
    def arr: List[Json] = j.asArray.map(_.toList).getOrElse(bad("an array", j))
    def objOpt: Option[ListMap[String, Json]] = j.asObject.map(o => ListMap.from(o.toList))
    def obj: ListMap[String, Json] = objOpt.getOrElse(bad("an object", j))
    def get(key: String): Option[Json] = j.asObject.flatMap(_(key))
    def apply(key: String): Json = get(key).getOrElse(bad(s"key '$key'", j))
    def apply(i: Int): Json = j.asArray.flatMap(_.lift(i)).getOrElse(bad(s"position $i", j))

    /** This object with `extra` fields appended (a later duplicate replaces an earlier key). */
    def withFields(extra: Iterable[(String, Json)]): Json =
      Json.fromFields(ListMap.from(j.obj.toList ++ extra))
end TestJsonOps
