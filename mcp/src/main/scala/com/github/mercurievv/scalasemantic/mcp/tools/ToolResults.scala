package com.github.mercurievv.scalasemantic.mcp.tools

import com.github.mercurievv.scalasemantic.mcp.McpToolsSupport
import com.github.mercurievv.scalasemantic.model.ResolutionError
import com.github.mercurievv.scalasemantic.wire.AnalysisCodecs.given
import com.github.mercurievv.scalasemantic.wire.api.Lookup
import io.circe.Json
import io.circe.syntax.*

/** How a tool's outcome becomes its MCP result. A symbol argument that did not resolve is a tool
  * error (`isError`, raised like every tool error: the server turns a failing tool into an error
  * result, never a protocol error) carrying the encoded [[ResolutionError]] with its suggestions or
  * candidates. This object is the one place a [[ResolutionError]] is mapped.
  */
object ToolResults:

  /** `f` of the resolved value, or the tool error for the failed resolution. */
  def fromResolution[A](e: Either[ResolutionError, A])(f: A => Json): Json =
    e.fold(failed, f)

  /** [[fromResolution]] for the tools that accept a symbol OR a file path: a file standing for
    * several symbols answers `{candidates, note}`, one standing for none `{symbol, found:false}`.
    */
  def lookup[A, B](e: Either[ResolutionError, A])(f: A => Lookup[B]): Lookup[B] =
    e match
      case Left(ResolutionError.Ambiguous(query, Nil)) => Lookup.Missing(query)
      case Left(ResolutionError.Ambiguous(_, found))   => Lookup.Ambiguous(found.map(_.symbol))
      case Left(other)                                 => failed(other)
      case Right(a)                                    => f(a)

  /** For tools whose miss is an empty answer rather than an error: `{symbol, found:false}`. */
  def orNotFound[A](e: Either[ResolutionError, A], query: String)(f: A => Json): Json =
    e.fold(_ => notFound(query), f)

  /** `{symbol, found:false}`: the symbol did not resolve. */
  def notFound(symbol: String): Json =
    Json.obj("symbol" -> Json.fromString(symbol), "found" -> Json.False)

  /** `{uri, found:false}`: the document is not on disk or not readable. */
  def notFoundUri(uri: String): Json =
    Json.obj("uri" -> Json.fromString(uri), "found" -> Json.False)

  private def failed(e: ResolutionError): Nothing =
    McpToolsSupport.error(e.asJson.noSpaces)
