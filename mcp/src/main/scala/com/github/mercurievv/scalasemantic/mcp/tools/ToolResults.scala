package com.github.mercurievv.scalasemantic.mcp.tools

import com.github.mercurievv.scalasemantic.mcp.McpToolsSupport
import com.github.mercurievv.scalasemantic.model.ResolutionError
import com.github.mercurievv.scalasemantic.wire.api.Lookup
import io.circe.Json

/** How a tool's outcome becomes its MCP result. A symbol argument that did not resolve is a tool
  * error (`isError`, raised like every tool error: the server turns a failing tool into an error
  * result, never a protocol error) whose text is [[ResolutionError.message]], unless the tool
  * answers that failure itself. [[resolved]] is the one place a [[ResolutionError]] is mapped; the
  * other combinators are its specialisations.
  */
object ToolResults:

  /** `f` of the resolved value; a failure `answered` covers is that answer, any other one the tool
    * error carrying its message.
    */
  def resolved[A, B](e: Either[ResolutionError, A])(
      answered: PartialFunction[ResolutionError, B]
  )(f: A => B): B =
    e.fold(err => answered.applyOrElse(err, failed), f)

  /** `f` of the resolved value, or the tool error for the failed resolution. */
  def fromResolution[A, B](e: Either[ResolutionError, A])(f: A => B): B =
    resolved(e)(PartialFunction.empty)(f)

  /** [[fromResolution]] for the tools that accept a symbol OR a file path: a file standing for
    * several symbols answers `{candidates, note}`, one standing for none `{symbol, found:false}`.
    */
  def lookup[A, B](e: Either[ResolutionError, A])(f: A => Lookup[B]): Lookup[B] =
    resolved[A, Lookup[B]](e) {
      case ResolutionError.NoneDefined(query)  => Lookup.Missing(query)
      case ResolutionError.Ambiguous(_, found) => Lookup.Ambiguous(found.map(_.symbol))
    }(f)

  /** For tools whose miss is an empty answer rather than an error: `{symbol, found:false}`. */
  def orNotFound[A](e: Either[ResolutionError, A])(f: A => Json): Json =
    resolved[A, Json](e) { case ResolutionError.NotFound(query) => notFound(query) }(f)

  /** `{symbol, found:false}`: the symbol did not resolve. */
  def notFound(symbol: String): Json =
    Json.obj("symbol" -> Json.fromString(symbol), "found" -> Json.False)

  /** `{uri, found:false}`: the document is not on disk or not readable. */
  def notFoundUri(uri: String): Json =
    Json.obj("uri" -> Json.fromString(uri), "found" -> Json.False)

  private def failed(e: ResolutionError): Nothing =
    McpToolsSupport.error(ResolutionError.message(e))
