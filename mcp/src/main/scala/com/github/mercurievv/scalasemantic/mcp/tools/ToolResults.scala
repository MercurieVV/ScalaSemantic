package com.github.mercurievv.scalasemantic.mcp.tools

import com.github.mercurievv.scalasemantic.mcp.Tool
import com.github.mercurievv.scalasemantic.mcp.ToolFailure
import com.github.mercurievv.scalasemantic.model.InputTypes.DocumentUri
import com.github.mercurievv.scalasemantic.model.Location
import com.github.mercurievv.scalasemantic.model.ResolutionError
import com.github.mercurievv.scalasemantic.model.SourceCoverage
import com.github.mercurievv.scalasemantic.wire.api.Locations
import com.github.mercurievv.scalasemantic.wire.api.Lookup
import com.github.mercurievv.scalasemantic.wire.api.OrNotFound
import io.circe.Json

/** How a tool's outcome becomes its MCP result. A symbol argument that did not resolve is a
  * [[ToolFailure]] (an `isError` result, see `TypedTool.of`) whose text is
  * [[ResolutionError.message]], unless the tool answers that failure itself. [[failure]] is the one
  * place a [[ResolutionError]] becomes a tool error; the combinators are built on [[resolved]].
  *
  * Also the decorations [[ToolRegistry.all]] puts on every result (the empty-index and coverage
  * hints) and the small helpers the per-service tool objects share.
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

  private[mcp] val EmptyIndexHint =
    "SemanticDB index is empty (no *.semanticdb files found) — this project likely has not been " +
      "compiled with SemanticDB enabled yet. See the Integration doc's \"Prerequisite\" section for " +
      "how to enable it for your build tool (sbt/Mill/Gradle/scalac), then recompile. If you cannot " +
      "run the build yourself (e.g. a restricted session), call refresh_workspace with compile=true " +
      "to have the server detect and run it for you; failing that, document_outline / " +
      "annotated_source / type_at_position with the current file text passed as `source` answer " +
      "from the presentation compiler alone and need no persistent index."

  private[mcp] def withEmptyIndexHint(v: Json): Json =
    v.mapObject(_.add("indexEmptyHint", Json.fromString(EmptyIndexHint)))

  /** A result is "empty" when it reports nothing found — the shape that a coverage gap and a
    * genuine absence produce identically.
    */
  private[mcp] def isEmptyResult(v: Json): Boolean = v.asObject.exists: o =>
    def num(k: String) = o(k).flatMap(_.asNumber).map(_.toDouble)
    num("count").contains(0.0) || num("referenceCount").contains(0.0) ||
    o("found").contains(Json.False)

  private[mcp] def coverageHint(c: SourceCoverage): String =
    s"0 results, but ${c.sources - c.indexed} of ${c.sources} Scala source files are not in the " +
      "index — this may be a coverage gap rather than an absence. Check that the build compiles " +
      "the scope this symbol lives in; for scala-cli, test sources need `--test`: " +
      "`scala-cli compile . --test --semanticdb --semanticdb-sourceroot . " +
      "--semanticdb-targetroot .semanticdb`. Call get_workspace_root for the unindexed file list, " +
      "or refresh_workspace with compile=true to have the server compile the scope itself."

  private[mcp] def withCoverageHint(c: SourceCoverage)(v: Json): Json =
    v.asObject match
      case Some(o) if isEmptyResult(v) =>
        Json.fromJsonObject(o.add("coverageHint", Json.fromString(coverageHint(c))))
      case _ => v

  private[mcp] def round2(d: Double): Double = math.round(d * 100.0) / 100.0
  private[mcp] def round3(d: Double): Double = math.round(d * 1000.0) / 1000.0

  private[mcp] def loc(l: Location): String = Locations.format(l)

  /** Why a requested file was not read: neither a `source` buffer nor the file on disk. */
  private[mcp] def noSourceError(uri: DocumentUri): String =
    s"no source: pass `source` or make ${uri.value} exist on disk"
