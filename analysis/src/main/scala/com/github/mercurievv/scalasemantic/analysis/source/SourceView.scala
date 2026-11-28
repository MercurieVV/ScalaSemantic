package com.github.mercurievv.scalasemantic.analysis.source

import com.github.mercurievv.scalasemantic.model.InputTypes.SourceFormat
import com.github.mercurievv.scalasemantic.model.SourceAnnotation
import com.github.mercurievv.scalasemantic.model.SourceViewResult

/** Shared rendering for any tool that returns a WHOLE source file enriched with positioned
  * [[SourceAnnotation]]s. Tools differ only in how they COMPUTE the annotations; the
  * format/gutter/legend handling and the result envelope live here so they are written once. A new
  * source-returning tool calls [[result]] and encodes the [[SourceViewResult]] it returns.
  */
object SourceView:

  /** The rendered view: the `source` plus `format`, `annotationCount`, and `legend`. JSON-free —
    * the wire layer encodes it.
    */
  def result(
      uri: String,
      rawLines: IndexedSeq[String],
      displayLines: IndexedSeq[String],
      anns: List[SourceAnnotation],
      format: SourceFormat,
      annotationsOnly: Boolean,
      symbols: List[(String, String)] = Nil,
      lineOffset: Int = 0,
      sentinel: Boolean = false
  ): SourceViewResult =
    val legendBlock =
      if symbols.isEmpty then ""
      else symbols.map((n, fqn) => s"//   $n → $fqn").mkString("\n// symbols:\n", "\n", "")
    val rendered = format match
      case SourceFormat.Diff =>
        renderDiff(uri, rawLines, displayLines, anns, symbols, lineOffset, sentinel)
      case _ =>
        render(displayLines, anns, format, annotationsOnly, lineOffset, sentinel) + legendBlock
    SourceViewResult(uri, format.value, anns.size, legend(format, sentinel), rendered)

  /** A unified diff from the source as written (`-`) to the enriched compilable view (`+`): every
    * inline `// ⟹` note and every exploded wildcard/`given` import appears as an added line, so any
    * diff viewer colours the compiler's insertions green and the shadowed originals red. The two
    * sides are line-for-line aligned by construction (each enriched line derives from one raw line;
    * import-explosion keeps the line count), with the `symbols` legend appended as further
    * additions — so no diff algorithm is needed, only hunking with 3 lines of context.
    */
  /** Intraline diff of two versions of the same source line: common prefix/suffix are printed once,
    * only the differing middle span is marked (`[-old-]` / `{+new+}`), git word-diff style. Avoids
    * duplicating the whole line for a change as small as one appended annotation.
    */
  private def wordDiff(oldLine: String, newLine: String): String =
    val prefixLen = oldLine.zip(newLine).takeWhile { case (a, b) => a == b }.length
    val oldRest = oldLine.drop(prefixLen)
    val newRest = newLine.drop(prefixLen)
    val suffixLen =
      oldRest.reverse.zip(newRest.reverse).takeWhile { case (a, b) => a == b }.length
    val prefix = oldLine.take(prefixLen)
    val suffix = if suffixLen == 0 then "" else oldRest.takeRight(suffixLen)
    val oldMid = oldRest.dropRight(suffixLen)
    val newMid = newRest.dropRight(suffixLen)
    val oldPart = if oldMid.isEmpty then "" else s"[-$oldMid-]"
    val newPart =
      if newMid.isEmpty || (oldMid.nonEmpty && newMid.forall(_.isWhitespace)) then ""
      else s"{+$newMid+}"
    s"$prefix$oldPart$newPart$suffix"

  private def renderDiff(
      uri: String,
      rawLines: IndexedSeq[String],
      displayLines: IndexedSeq[String],
      anns: List[SourceAnnotation],
      symbols: List[(String, String)],
      lineOffset: Int,
      sentinel: Boolean
  ): String =
    // The diff's `+` side is compilable Scala: a note never trails a line inside a literal.
    val anchor = SourceSentinel.anchorOf(rawLines)
    val byLine = anns.groupBy(a => anchor(a.line))
    val legendLines: List[String] =
      if symbols.isEmpty then Nil
      else "" :: "// symbols:" :: symbols.map((n, fqn) => s"//   $n → $fqn")
    // Op = (oldLine?, newLine?): a context line has old == new; a modified line differs; a legend
    // line is a pure addition (None, Some). Zip raw with display so no positional indexing is
    // needed (wartremover forbids Seq.apply).
    val body: List[(Option[String], Option[String])] =
      rawLines
        .zip(displayLines)
        .zipWithIndex
        .map { case ((raw, disp), i) =>
          val notes = byLine.getOrElse(i, Nil)
          val enriched =
            if notes.isEmpty then disp
            else
              val joined = notes.map(_.text).mkString("; ")
              if sentinel then
                SourceSentinel
                  .inject(Vector(disp), List(SourceSentinel.Note(0, joined)))
                  .headOption
                  .getOrElse(disp)
              else s"$disp  // ⟹ $joined"
          (Some(raw), Some(enriched))
        }
        .toList
    val ops = body ++ legendLines.map(l => (Option.empty[String], Some(l)))
    val changed = ops.zipWithIndex.collect { case (op, i) if op._1 != op._2 => i }
    if changed.isEmpty then ""
    else
      val context = 3
      val n = ops.size
      val merged = SourceDiff.windows(changed, n, context)
      val header = s"--- $uri (original)\n+++ $uri (enriched)"
      val hunks = merged.map { (s, e) =>
        val before = ops.take(s)
        val slice = ops.slice(s, e + 1)
        val oldBefore = before.count(_._1.isDefined)
        val newBefore = before.count(_._2.isDefined)
        val oldCount = slice.count(_._1.isDefined)
        val newCount = slice.count(_._2.isDefined)
        val oldStart = (if oldCount == 0 then oldBefore else oldBefore + 1) + lineOffset
        val newStart = (if newCount == 0 then newBefore else newBefore + 1) + lineOffset
        val hunkHeader = s"@@ -$oldStart,$oldCount +$newStart,$newCount @@"
        val lines = slice.flatMap { (o, nw) =>
          (o, nw) match
            case (Some(a), Some(b)) if a == b                            => List(s" $a")
            case (Some(a), Some(b)) if b.trim.isEmpty && a.trim.nonEmpty =>
              List(s"-$a")
            case (Some(a), Some(b)) => List(s" ${wordDiff(a, b)}")
            case (Some(a), None)    => List(s"-$a")
            case (None, Some(b))    => List(s"+$b")
            case (None, None)       => Nil
        }
        (hunkHeader :: lines).mkString("\n")
      }
      (header :: hunks).mkString("\n")

  /** Weave source lines and annotations into one string per the chosen format. */
  private def render(
      lines: IndexedSeq[String],
      anns: List[SourceAnnotation],
      fmt: SourceFormat,
      annotationsOnly: Boolean,
      lineOffset: Int,
      sentinel: Boolean
  ): String =
    // A note appended to a line that ends inside a multi-line literal would become string content,
    // so the formats meant to stay valid Scala move it to the line the literal closes on.
    val anchor =
      if sentinel || fmt == SourceFormat.Compilable then SourceSentinel.anchorOf(lines)
      else identity[Int]
    val byLine = anns.groupBy(a => anchor(a.line))
    // `plain` shows no notes, so `annotationsOnly` would be empty — ignore it there.
    val onlyAnnotated = fmt != SourceFormat.Plain && annotationsOnly
    val gutter = fmt != SourceFormat.Compilable // a line-number gutter is not valid Scala
    lines.iterator.zipWithIndex
      .flatMap { case (src, i) =>
        val notes = byLine.getOrElse(i, Nil)
        if onlyAnnotated && notes.isEmpty then None
        else
          val base = if gutter then f"${i + 1 + lineOffset}%5d  $src" else src
          if notes.isEmpty || fmt == SourceFormat.Plain then Some(base)
          else
            // Each note is self-anchored by the analysis layer (e.g. `a.map[String]`,
            // `(using Show[A])`) — the renderer just joins them, no column arithmetic.
            val joined = notes.map(_.text).mkString("; ")
            Some(
              if sentinel then
                SourceSentinel
                  .inject(Vector(base), List(SourceSentinel.Note(0, joined)))
                  .headOption
                  .getOrElse(base)
              else if fmt == SourceFormat.Compilable then s"$base  // ⟹ $joined"
              else s"$base   ⟹ $joined"
            )
      }
      .mkString("\n")

  private def legend(fmt: SourceFormat, sentinel: Boolean): String =
    val markers =
      "Notes show compiler insertions invisible in the source: `(using …)` implicit args, " +
        "`name(…)` implicit conversion, `[…]` inferred type args, `: T` inferred type. " +
        "symbols=on adds a type→package legend." +
        (if sentinel then
           " sentinel=on: each note is appended as a `/*SEM:...:SEM*/` block comment instead of a `⟹` note — " +
             "strippable via `SourceSentinel.strip` (analysis module), which removes exactly " +
             "that block and leaves everything else on the line untouched."
         else "")
    fmt match
      case SourceFormat.Compilable =>
        s"Valid Scala: each note is a trailing `// ⟹` comment, no line-number gutter. $markers"
      case SourceFormat.Plain =>
        "The raw file with a 1-based line-number gutter (a READ-ONLY view — edit the real file " +
          "at uri, not this). No annotations in this format."
      case SourceFormat.Annotated =>
        "READ-ONLY view, NOT valid Scala — do NOT paste into code; edit the real file at uri " +
          s"(gutter line numbers map 1:1). ⟹ marks each note. $markers"
      case SourceFormat.Diff =>
        "Unified diff, source-as-written → enriched: `-` lines are the original, `+` lines add " +
          "the compiler's inline `// ⟹` insertions and explode wildcard/`given` imports (with " +
          s"symbols=on). Render in any diff viewer for green/red. $markers"
