package com.github.mercurievv.scalasemantic.model

import com.github.mercurievv.scalasemantic.model.InputTypes.SourceDetail
import com.github.mercurievv.scalasemantic.model.InputTypes.SourceFormat

/** The engine-side rendering options every source-returning tool shares: the output `format`,
  * whether to keep only annotated lines, the `symbols` legend (and import explosion), comment
  * stripping, the note `detail` and machine-strippable `sentinel` notes. The wire layer parses its
  * tool arguments into this; the analysis layer never sees the raw arguments.
  */
final case class ViewOptions(
    format: SourceFormat,
    annotationsOnly: Boolean,
    symbols: Boolean,
    stripDocs: Boolean,
    detail: SourceDetail,
    sentinel: Boolean
)

/** A rendered (slice of a) source file: the `source` text in `format` (`annotated`, `compilable`,
  * `plain`, `diff` or `enriched`), how many compiler notes it carries and the `legend` telling a
  * reader how to read it.
  */
final case class RenderedView(
    uri: String,
    format: String,
    annotationCount: Int,
    legend: String,
    source: String
)

/** A rendered source file or a slice of it: the rendered `view` and whether it was derived from a
  * presentation-compiler typecheck of the on-disk file (`pcFallback`) because the compiled index
  * does not hold it.
  */
sealed trait RenderedSource:
  def view: RenderedView
  def pcFallback: Boolean

/** Lines `[startLine, endLine)` (0-based; `endLine` clamped to the file's line count) of a file
  * rendered as `view`. `pcFallback` marks a rendering derived from a presentation-compiler
  * typecheck of the on-disk file because the compiled index does not hold it.
  */
final case class RenderedRange(
    view: RenderedView,
    startLine: Int,
    endLine: Int,
    pcFallback: Boolean
) extends RenderedSource

/** A whole file rendered as `view` (`annotated_source`'s read mode), with the `sha256` of its
  * on-disk bytes (the `baseHash` for a later write), whether the index is `stale` against those
  * bytes (`None` when the index records no digest, or under a PC fallback) and `pcFallback`.
  */
final case class RenderedFile(
    view: RenderedView,
    sha256: String,
    stale: Option[Boolean],
    pcFallback: Boolean
) extends RenderedSource
