package com.github.mercurievv.scalasemantic.mcp.tools

import com.github.mercurievv.scalasemantic.mcp.Tool
import com.github.mercurievv.scalasemantic.mcp.ToolFailure
import com.github.mercurievv.scalasemantic.model.InputTypes.DocumentUri
import com.github.mercurievv.scalasemantic.model.Location
import com.github.mercurievv.scalasemantic.model.ResolutionError
import com.github.mercurievv.scalasemantic.wire.api.Locations
import com.github.mercurievv.scalasemantic.wire.api.Lookup
import com.github.mercurievv.scalasemantic.wire.api.OrNotFound

/** How a tool's outcome becomes its MCP result. A symbol argument that did not resolve is a
  * [[ToolFailure]] (an `isError` result, see `TypedTool.of`) whose text is
  * [[ResolutionError.message]], unless the tool answers that failure itself. [[failure]] is the one
  * place a [[ResolutionError]] becomes a tool error; the combinators are built on [[resolved]].
  *
  * Also the small helpers the per-service tool objects share.
  */
object ToolResults:

  /** The tool error for a symbol argument that did not resolve: its plain message. */
  def failure(e: ResolutionError): ToolFailure = ToolFailure(ResolutionError.message(e))

  /** `f` of the resolved value; a failure `answered` covers is that answer, any other one the tool
    * failure carrying its message.
    */
  def resolved[A, B](e: Either[ResolutionError, A])(
      answered: PartialFunction[ResolutionError, B]
  )(f: A => B): Either[ToolFailure, B] =
    e.fold(err => answered.lift(err).toRight(failure(err)), a => Right(f(a)))

  /** [[resolved]] for the tools that accept a symbol OR a file path: a file standing for several
    * symbols answers `{candidates, note}`, one standing for none `{symbol, found:false}`.
    */
  def lookup[A, B](
      e: Either[ResolutionError, A]
  )(f: A => Lookup[B]): Either[ToolFailure, Lookup[B]] =
    resolved[A, Lookup[B]](e) {
      case ResolutionError.NoneDefined(query)  => Lookup.Missing(query)
      case ResolutionError.Ambiguous(_, found) => Lookup.Ambiguous(found.map(_.symbol))
    }(f)

  /** For tools whose miss is an empty answer rather than an error: `{symbol, found:false}`. */
  def orNotFound[A, B](e: Either[ResolutionError, A])(
      f: A => OrNotFound[B]
  ): Either[ToolFailure, OrNotFound[B]] =
    resolved[A, OrNotFound[B]](e) { case ResolutionError.NotFound(query) =>
      OrNotFound.Missing(query)
    }(f)

  /** Why a `source_ranges` target did not resolve, as the `error` of its entry (an answer of its
    * own, so one failing target never fails the others).
    */
  def unresolvedTarget(target: String, e: ResolutionError): String = e match
    case ResolutionError.NotFound(_) => s"could not resolve target '$target' to a file or symbol"
    case other                       => ResolutionError.message(other)

  // Passing each tool's construction as a by-name argument compiles it into its own synthetic
  // Function0-shaped method rather than inlining it into the caller — see [[ToolRegistry]] for why
  // the tools also live in separate per-service objects.
  private[mcp] def toolDef(t: => Tool): Tool = t

  /** An argument the tool rejects (the message of a failed validation) as the tool failure that
    * reports it.
    */
  extension [A](e: Either[String, A])
    private[mcp] def toolFailure: Either[ToolFailure, A] = e.left.map(ToolFailure(_))

  private[mcp] def loc(l: Location): String = Locations.format(l)

  /** Why a requested file was not read: neither a `source` buffer nor the file on disk. */
  private[mcp] def noSourceError(uri: DocumentUri): String =
    s"no source: pass `source` or make ${uri.value} exist on disk"
