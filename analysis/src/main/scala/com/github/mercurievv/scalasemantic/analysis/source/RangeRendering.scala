package com.github.mercurievv.scalasemantic.analysis.source

import com.github.mercurievv.scalasemantic.analysis.Analyzer
import com.github.mercurievv.scalasemantic.model.InputTypes.DocumentUri
import com.github.mercurievv.scalasemantic.model.InputTypes.SourceDetail
import com.github.mercurievv.scalasemantic.model.InputTypes.SourceFormat
import com.github.mercurievv.scalasemantic.model.InputTypes.SourceRange
import com.github.mercurievv.scalasemantic.model.RenderedFile
import com.github.mercurievv.scalasemantic.model.RenderedRange
import com.github.mercurievv.scalasemantic.model.SourceAnnotation
import com.github.mercurievv.scalasemantic.model.SourceViewResult
import com.github.mercurievv.scalasemantic.model.ViewOptions

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/** Renders an on-disk source file — whole, or a line range of it — enriched with the compiler's
  * insertions. The annotations come from the compiled index first; an on-disk file the index does
  * not hold falls back to a presentation-compiler typecheck of the file alone (when a backend
  * exists), and the result then says `pcFallback = true`. JSON-free: the wire layer encodes the
  * [[RenderedRange]]/[[RenderedFile]] models.
  */
object RangeRendering:

  /** A file read for rendering: its bytes and text, its raw lines and the lines to render
    * (comment-stripped under `stripDocs`).
    */
  private final class Loaded(
      val bytes: Array[Byte],
      val text: String,
      val rawLines: IndexedSeq[String],
      val lines: IndexedSeq[String]
  )

  /** What a rendering needs from the engine: whether the PC fallback answered, the file-wide
    * annotations, the `symbols` legend and the display lines (imports exploded under `symbols` for
    * the formats that must stay valid Scala).
    */
  private final class Annotated(
      val pcFallback: Boolean,
      val anns: List[SourceAnnotation],
      val legend: List[(String, String)],
      val displayLines: IndexedSeq[String]
  )

  private val EnrichedLegend =
    "Compiler insertions spliced directly into the code (real type ascriptions, type " +
      "args placed at their call) instead of appended as comments. A note with no known " +
      "splice point (an implicit arg/conversion) trails the line after a bare ⟹ — never a " +
      "`//` comment. READ-ONLY view: never paste it into code; edit the real file at uri " +
      "(gutter line numbers map 1:1)."

  /** Enriched source for exactly `range` of `uri` — the shared slice+render path behind
    * `symbol_source` and `source_around_position`: compute the WHOLE document's annotations,
    * `symbols` legend and import explosion (all of which need file-wide context), then slice lines
    * and annotations down to `range` before handing off to [[SourceView.result]]. The gutter keeps
    * the file's real (absolute) 1-based line numbers. `None` when the file is missing or neither
    * the index nor a PC backend can annotate it.
    */
  def render(
      az: Analyzer,
      root: Path,
      uri: DocumentUri,
      range: SourceRange,
      opts: ViewOptions
  ): Option[RenderedRange] =
    load(root, uri, opts).flatMap { f =>
      annotated(az, root, uri, f, opts).map { a =>
        val start = range.startLine
        val endExclusive = math.min(range.endLine, f.rawLines.length)
        val slicedAnns = a.anns
          .filter(ann => ann.line >= start && ann.line < endExclusive)
          .map(ann => ann.copy(line = ann.line - start))
        val view = SourceView.result(
          uri.value,
          f.lines.slice(start, endExclusive),
          a.displayLines.slice(start, endExclusive),
          slicedAnns,
          opts.format,
          opts.annotationsOnly,
          a.legend,
          lineOffset = start,
          sentinel = opts.sentinel
        )
        RenderedRange(view, range.startLine, range.endLine, a.pcFallback)
      }
    }

  /** Enriched source for exactly `range` of `uri`, splicing the compiler's insertions directly into
    * the code via [[InlineEnrich]] — real type ascriptions and type args placed at their call —
    * instead of appending them as notes. `source_ranges`' own rendering. Only `annotationsOnly`,
    * `stripDocs` and `detail` of `opts` apply. `None` as for [[render]].
    */
  def renderEnriched(
      az: Analyzer,
      root: Path,
      uri: DocumentUri,
      range: SourceRange,
      opts: ViewOptions
  ): Option[RenderedRange] =
    load(root, uri, opts).flatMap { f =>
      annotationsOf(az, root, uri, f.text, f.lines, opts.detail).map { (_, pcFallback, allAnns) =>
        val start = range.startLine
        val endExclusive = math.min(range.endLine, f.rawLines.length)
        val byLine = allAnns
          .filter(ann => ann.line >= start && ann.line < endExclusive)
          .groupBy(_.line - start)
        val renderedLines = f.lines.slice(start, endExclusive).zipWithIndex.collect {
          case (line, i) if !opts.annotationsOnly || byLine.contains(i) =>
            val ln = i + 1 + start
            val spliced = InlineEnrich.spliceLine(line, byLine.getOrElse(i, Nil))
            f"$ln%5d  $spliced"
        }
        val view = SourceViewResult(
          uri.value,
          "enriched",
          byLine.valuesIterator.map(_.size).sum,
          EnrichedLegend,
          renderedLines.mkString("\n")
        )
        RenderedRange(view, range.startLine, range.endLine, pcFallback)
      }
    }

  /** The whole of `uri` rendered (`annotated_source`'s read mode), with the sha256 of its bytes and
    * whether the index is stale against them. SemanticDB records the MD5 of the text it was
    * compiled from, so a file edited since is detectable exactly; under a PC fallback there is no
    * compiled digest at all, so `stale` is `None`. `None` as for [[render]].
    */
  def renderFile(
      az: Analyzer,
      root: Path,
      uri: DocumentUri,
      opts: ViewOptions
  ): Option[RenderedFile] =
    load(root, uri, opts).flatMap { f =>
      annotated(az, root, uri, f, opts).map { a =>
        val view = SourceView.result(
          uri.value,
          f.rawLines,
          a.displayLines,
          a.anns,
          opts.format,
          opts.annotationsOnly,
          a.legend,
          sentinel = opts.sentinel
        )
        val stale =
          if a.pcFallback then None
          else Digests.staleAgainstIndex(az.source.sourceMd5(uri.value), f.bytes)
        RenderedFile(view, Digests.sha256Hex(f.bytes), stale, a.pcFallback)
      }
    }

  /** (engine, usedPcFallback, annotations) for `uri` against `lines` (the current source text,
    * after any comment stripping) — the compiled index first, else a PC-only typecheck of the
    * on-disk text. `None` when neither the index nor a PC backend can answer.
    */
  def annotationsOf(
      az: Analyzer,
      root: Path,
      uri: DocumentUri,
      rawText: String,
      lines: IndexedSeq[String],
      detail: SourceDetail
  ): Option[(Analyzer, Boolean, List[SourceAnnotation])] =
    az.source.sourceAnnotations(uri, lines, detail) match
      case Some(anns) => Some((az, false, anns))
      case None       =>
        val file = root.resolve(uri.value)
        if !Files.isRegularFile(file) then None
        else
          az.bufferOnly(file.toUri, rawText, uri.value)
            .flatMap(pc => pc.source.sourceAnnotations(uri, lines, detail).map((pc, true, _)))

  /** True when a buffer offered to `annotated_source`'s write mode is a rendered VIEW rather than a
    * writable buffer: it still carries `⟹` notes, or the read-only line-number gutter. Neither is
    * strippable — only sentinel blocks are — so persisting such text would write the annotations
    * into the source. `stripped` is the buffer with its sentinel blocks already removed, so a `⟹`
    * inside a block's payload does not count. A `⟹` is a note only beyond the ones `onDisk` already
    * holds: a source may contain the character itself (in a string, a doc comment), and refusing
    * every write of such a file would leave it uneditable. The gutter test demands EVERY non-blank
    * line be numbered, so ordinary code that merely starts with a digit is not mistaken for one.
    */
  def carriesRenderedAnnotations(stripped: String, onDisk: String): Boolean =
    val lines = stripped.split("\n", -1).nn.toIndexedSeq.map(l => Option(l).getOrElse(""))
    val gutterLine = "^\\s*\\d+\\s{2}.*$".r
    val meaningful = lines.filter(_.trim.nonEmpty)
    noteArrows(stripped) > noteArrows(onDisk) ||
    (meaningful.sizeIs > 1 && meaningful.forall(l => gutterLine.matches(l)))

  private def noteArrows(text: String): Int = text.count(_ == '⟹')

  private def load(root: Path, uri: DocumentUri, opts: ViewOptions): Option[Loaded] =
    val file = root.resolve(uri.value)
    if !Files.isRegularFile(file) then None
    else
      SourceContext.readFileBytes(file).map { bytes =>
        val text = new String(bytes, StandardCharsets.UTF_8).nn
        val rawLines = text.split("\n", -1).toIndexedSeq
        val lines = if opts.stripDocs then SourceText.stripComments(rawLines) else rawLines
        Loaded(bytes, text, rawLines, lines)
      }

  private def annotated(
      az: Analyzer,
      root: Path,
      uri: DocumentUri,
      f: Loaded,
      opts: ViewOptions
  ): Option[Annotated] =
    annotationsOf(az, root, uri, f.text, f.lines, opts.detail).map { (engine, pcFallback, anns) =>
      val legend = if opts.symbols then engine.source.symbolLegend(uri) else Nil
      // import explosion is the compilable rendering of symbols=on (and its diff): desugar
      // wildcard / `given` imports into explicit ones so no name enters scope invisibly.
      val fmt = opts.format
      val explode = opts.symbols && (fmt == SourceFormat.Compilable || fmt == SourceFormat.Diff)
      val displayLines = if explode then engine.source.explodeImports(uri, f.lines) else f.lines
      Annotated(pcFallback, anns, legend, displayLines)
    }
