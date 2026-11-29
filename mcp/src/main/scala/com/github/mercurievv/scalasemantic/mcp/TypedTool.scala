package com.github.mercurievv.scalasemantic.mcp

import io.circe.CursorOp
import io.circe.Decoder
import io.circe.DecodingFailure
import io.circe.Encoder
import io.circe.Json
import sttp.tapir.Schema

/** Why a typed tool did not answer: `message` is the plain error text the client sees (an `isError`
  * result reading `error: <message>`).
  */
final case class ToolFailure(message: String)

/** A [[Tool]] whose arguments and result are typed values: circe decodes the request and encodes
  * the reply, tapir derives the `inputSchema` and the `outputSchema` from the same two types.
  * `None` fields are dropped from the wire; empty collections are kept unless the type models them
  * as `Option`.
  */
object TypedTool:

  /** The tool constructor. A field is `required` in the derived `inputSchema` unless it is an
    * `Option`; a missing or mistyped argument fails with one message naming the field. Arguments
    * the schema does not declare are ignored (and logged, see [[warnUnknownArgs]]). A `Left` answer
    * is a tool error (`isError: true`, text `error: <message>`), never a protocol error.
    */
  def of[In, Out](name: String, description: String)(run: In => Either[ToolFailure, Out])(using
      dec: Decoder[In],
      inSchema: Schema[In],
      enc: Encoder[Out],
      outSchema: Schema[Out]
  ): Tool =
    val inputSchema = OutputSchema.emit(inSchema)
    val declared: Set[String] =
      inputSchema.hcursor.downField("properties").keys.fold(Set.empty[String])(_.toSet)
    Tool(
      name,
      description,
      inputSchema,
      args =>
        warnUnknownArgs(name, args, declared)
        decodeArgs[In](name, args).flatMap(run).fold(failed, encode(_))
      ,
      Some(OutputSchema.of[Out])
    )

  def encode[A](a: A)(using enc: Encoder[A]): Json = enc(a).deepDropNullValues

  /** The one way a tool reports a failure: [[protocol.McpServer]] turns the exception into an
    * `isError` result.
    */
  private def failed(f: ToolFailure): Nothing =
    sys.error(f.message)

  /** Arguments every tool accepts without declaring them (see [[ResultShaping]]). */
  private val SharedArgs: Set[String] = Set("fields", "countOnly", "limit")

  /** `SCALASEMANTIC_WARN_UNKNOWN_ARGS=1` / `-Dscalasemantic.warnUnknownArgs=true`: one log line per
    * call naming the arguments a typed tool ignored. Off by default; never an error to the client.
    */
  private def warnUnknownArgs(tool: String, args: Json, declared: Set[String]): Unit =
    val on =
      sys.env.get("SCALASEMANTIC_WARN_UNKNOWN_ARGS").contains("1") ||
        sys.props.get("scalasemantic.warnUnknownArgs").contains("true")
    if on then
      val unknown =
        args.asObject.toList.flatMap(_.keys.toList).filterNot(k => declared(k) || SharedArgs(k))
      if unknown.nonEmpty then
        ServerState.log.get()(
          s"warning: $tool ignored unknown argument(s): ${unknown.sorted.mkString(", ")}"
        )

  private def decodeArgs[In](tool: String, args: Json)(using
      dec: Decoder[In]
  ): Either[ToolFailure, In] =
    dec.decodeJson(args).left.map(f => ToolFailure(s"$tool: invalid arguments: ${describe(f)}"))

  private def describe(f: DecodingFailure): String =
    val path = CursorOp.opsToPath(f.history)
    val where = if path.isEmpty then "" else s"`${path.stripPrefix(".")}`: "
    where + f.message
end TypedTool
