package com.github.mercurievv.scalasemantic.analysis.structure

import scala.meta.*
import scala.util.Try

/** The shared front of the syntax-only token scanners ([[LiteralTokens]], [[NameTokens]]): parse
  * the text as Scala 3 and decide which positions a line-range request covers.
  */
private[structure] object TokenScanner:

  /** `f` of `text` parsed as a Scala 3 source and of the filter for `ranges` (see [[inRanges]]);
    * `None` when the text does not parse.
    */
  def scan[A](text: String, ranges: Seq[(Int, Int)])(
      f: (Source, Position => Boolean) => A
  ): Option[A] =
    Try(dialects.Scala3(text).parse[Source].get).toOption.map(tree => f(tree, inRanges(ranges)))

  /** Whether a position's start line falls inside one of `ranges` (`[startLine, endLineExclusive)`,
    * 0-based); an empty `ranges` covers the whole file.
    */
  def inRanges(ranges: Seq[(Int, Int)]): Position => Boolean =
    if ranges.isEmpty then _ => true
    else pos => ranges.exists((from, until) => pos.startLine >= from && pos.startLine < until)
