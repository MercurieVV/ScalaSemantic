package com.github.mercurievv.scalasemantic.mcp.protocol

import io.circe.Decoder
import io.circe.Encoder
import io.circe.Json
import io.circe.JsonObject
import io.circe.Printer

// The JSON-RPC 2.0 envelopes and the MCP `tools/call` payload, as typed values with derived circe
// codecs. An absent `Option` is an absent key on the wire, never an explicit `null`.

/** One request or notification line (a notification has no `id`). */
final case class RpcRequest(
    jsonrpc: String,
    id: Option[Json],
    method: String,
    params: Option[JsonObject]
) derives Decoder

/** A JSON-RPC error object. */
final case class RpcError(code: Int, message: String, data: Option[Json])

object RpcError:
  val ParseError: Int = -32700
  val InvalidRequest: Int = -32600
  val MethodNotFound: Int = -32601
  val InvalidParams: Int = -32602
  val InternalError: Int = -32603

  /** MCP: `resources/read` of an unknown resource. */
  val ResourceNotFound: Int = -32002

  given Encoder.AsObject[RpcError] = Encoder.AsObject.derived[RpcError].mapJsonObject(present)

/** The answer to a request: exactly one of `result` and `error`. */
final case class RpcResponse(
    jsonrpc: String,
    id: Json,
    result: Option[Json],
    error: Option[RpcError]
)

object RpcResponse:
  val Version: String = "2.0"

  def ok(id: Json, result: Json): RpcResponse = RpcResponse(Version, id, Some(result), None)

  def failure(id: Json, code: Int, message: String): RpcResponse =
    RpcResponse(Version, id, None, Some(RpcError(code, message, None)))

  given Encoder.AsObject[RpcResponse] =
    Encoder.AsObject.derived[RpcResponse].mapJsonObject(present)

/** An MCP content block; the server only sends text. */
final case class ContentBlock(`type`: String, text: String) derives Encoder.AsObject

object ContentBlock:
  def text(text: String): ContentBlock = ContentBlock("text", text)

/** The `tools/call` result: the answer as a text block, plus `structuredContent` when the tool
  * declares an `outputSchema`, or `isError: true` when the tool failed.
  */
final case class ToolCallResult(
    content: List[ContentBlock],
    structuredContent: Option[Json],
    isError: Option[Boolean]
)

object ToolCallResult:
  def text(text: String, structuredContent: Option[Json] = None): ToolCallResult =
    ToolCallResult(List(ContentBlock.text(text)), structuredContent, None)

  def error(message: String): ToolCallResult =
    ToolCallResult(List(ContentBlock.text(s"error: $message")), None, Some(true))

  given Encoder.AsObject[ToolCallResult] =
    Encoder.AsObject.derived[ToolCallResult].mapJsonObject(present)

/** Drops the keys of absent `Option` fields (top level only: payloads are passed through as is). */
private def present(o: JsonObject): JsonObject = o.filter((_, v) => !v.isNull)

/** Human-facing JSON text (CLI and docs output): two-space indent, `"key": value`, and empty
  * containers as `{}` / `[]` — circe's indented printer opens a blank line inside an empty object.
  */
object JsonText:
  private val Indented: Printer = Printer.spaces2.copy(colonLeft = "", lrbracketsEmpty = "")
  private val EmptyObject = """\{\n *\n *\}""".r

  def pretty(j: Json): String = EmptyObject.replaceAllIn(Indented.print(j), "{}")
