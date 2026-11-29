package com.github.mercurievv.scalasemantic.analysis.source

import com.github.mercurievv.scalasemantic.analysis.render.TypeRenderer
import com.github.mercurievv.scalasemantic.model.*
import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex

import scala.meta.internal.semanticdb as s

/** The `detail=full` annotation of a document: every call site where the compiler inserted
  * something, re-rendered as the one elaborated expression it compiled (conversion, type arguments
  * and using clauses composed). Reads only the index plus the `locals` of the annotated document.
  */
private[analysis] final class ElaboratedCalls(
    index: SemanticIndex,
    locals: Map[String, s.SymbolInformation] = Map.empty
):

  private val h = SyntheticAnnotations(index, locals)
  private val tr = TypeRenderer(index, locals)

  /** One `full` note per outermost single-line call that carries compiler insertions in `doc`. */
  def fullAnnotations(
      doc: s.TextDocument,
      sourceLines: IndexedSeq[String]
  ): List[SourceAnnotation] =
    def rangeKey(r: s.Range): (Int, Int, Int) = (r.startLine, r.startCharacter, r.endCharacter)
    def contains(outer: s.Range, inner: s.Range): Boolean =
      outer.startLine <= inner.startLine && outer.endLine >= inner.endLine &&
        (outer.startLine < inner.startLine || outer.startCharacter <= inner.startCharacter) &&
        (outer.endLine > inner.endLine || outer.endCharacter >= inner.endCharacter)
    val typeApps = doc.synthetics.iterator.flatMap { syn =>
      syn.tree match
        case t: s.TypeApplyTree =>
          val args = t.typeArguments.map(tr.renderType).mkString("[", ", ", "]")
          t.function match
            case s.SelectTree(q, Some(id)) =>
              h.typeApplyOriginalRange(q).map { r =>
                rangeKey(r) -> s".${h.renderTree(id, sourceLines)}$args"
              }
            case _ =>
              h.typeApplyOriginalRange(t.function).map { r =>
                rangeKey(r) -> args
              }
        case _ => None
    }.toMap
    // Only a single-line call absorbs the calls nested in it: its merged note re-renders the whole
    // expression on that line. A multi-line call's note trails its first line and shows only its
    // own insertion (`(using generate)` for a test whose body is the block argument), so absorbing
    // there would erase every note in the body.
    val enclosingRanges = doc.synthetics.iterator.flatMap { syn =>
      syn.tree match
        case app: s.ApplyTree =>
          app.function match
            case _: s.OriginalTree => syn.range.filter(r => r.startLine == r.endLine)
            case _                 => None
        case _ => None
    }.toList
    def spanKey(r: s.Range): (Int, Int, Int, Int) =
      (r.startLine, r.startCharacter, r.endLine, r.endCharacter)
    // Scala 3 records an implicit conversion's using clause as a synthetic of its own on the
    // converted expression: `a.show` is `toShow[A](a)` plus `a(using S)`, both on `a`. Composed
    // they are the one call the compiler made, `toShow[A](a)(using S)`; apart, the using clause
    // splices onto the bare receiver (`a(using Show[A]).show`).
    val conversions: Map[(Int, Int, Int, Int), s.ApplyTree] = doc.synthetics.iterator.flatMap {
      syn =>
        (syn.tree, syn.range) match
          case (app: s.ApplyTree, Some(r)) =>
            (app.function, app.arguments) match
              case (_: s.OriginalTree, _)                                   => None
              case (_, Seq(orig: s.OriginalTree)) if orig.range.contains(r) =>
                Some(spanKey(r) -> app)
              case _ => None
          case _ => None
    }.toMap
    // Every using clause recorded on a span, in synthetic order. With a conversion on the span the
    // last one is the conversion's own; the earlier ones belong to the converted receiver
    // (`Resource.make(a)(b)` takes `(using asyncForIO)` before `toFunctorOps` wraps it).
    val usingsBySpan: Map[(Int, Int, Int, Int), List[s.ApplyTree]] = doc.synthetics.iterator
      .flatMap { syn =>
        syn.tree match
          case app: s.ApplyTree =>
            app.function match
              case orig: s.OriginalTree if orig.range == syn.range =>
                syn.range.map(r => spanKey(r) -> app)
              case _ => None
          case _ => None
      }
      .toList
      .groupMap(_._1)(_._2)
    def usingSpans(k: (Int, Int, Int, Int)): Boolean = usingsBySpan.contains(k)

    /** The one call a conversion and the using clauses on its span make, as a single tree; `None`
      * for a clause folded into the span's last one.
      */
    def composedCall(r: s.Range, app: s.ApplyTree): Option[s.Tree] =
      (conversions.get(spanKey(r)), usingsBySpan.get(spanKey(r))) match
        case (Some(conv), Some(us)) =>
          Option.when(us.lastOption.contains(app)) {
            val receiver = us
              .dropRight(1)
              .foldLeft[s.Tree](app.function)((acc, u) => s.ApplyTree(acc, u.arguments))
            s.ApplyTree(conv.copy(arguments = Seq(receiver)), app.arguments)
          }
        case _ => Some(app)
    def headSymbol(tree: s.Tree): Option[String] =
      tree match
        case t: s.IdTree        => Some(t.symbol)
        case t: s.TypeApplyTree => headSymbol(t.function)
        case t: s.SelectTree    => t.id.map(_.symbol)
        case a: s.ApplyTree     => headSymbol(a.function)
        case _                  => None
    // Scala 3 sometimes also records a conversion applied to a call's argument as an application of
    // the bare callee (`real`, not the whole `real("name")` span) to the conversion with its
    // converted argument missing: `real(testOptionsFromString(generate))` beside the exact
    // `testOptionsFromString("name")(using generate)` on the argument itself. That record is a
    // degraded duplicate, so it is dropped.
    def restatesInnerConversion(r: s.Range, app: s.ApplyTree): Boolean =
      app.function match
        case orig: s.OriginalTree if !orig.range.contains(r) =>
          val inner = conversions.iterator
            .collect {
              case ((sl, sc, el, ec), conv) if contains(r, s.Range(sl, sc, el, ec)) =>
                headSymbol(conv)
            }
            .flatten
            .toSet
          app.arguments.exists(arg =>
            arg match
              case a: s.ApplyTree => headSymbol(a).exists(inner)
              case _              => false
          )
        case _ => false
    val usingCalls = doc.synthetics.iterator.flatMap { syn =>
      syn.tree match
        case app: s.ApplyTree =>
          app.function match
            case _: s.OriginalTree if !syn.range.exists(r => restatesInnerConversion(r, app)) =>
              val r = syn.range.getOrElse(s.Range.defaultInstance)
              val enclosed = enclosingRanges.exists(parent => parent != r && contains(parent, r))
              composedCall(r, app).flatMap { composed =>
                val text = h.renderTree(composed, sourceLines, typeApps)
                Option.when(!enclosed && text.nonEmpty)(
                  SourceAnnotation(
                    r.startLine,
                    r.startCharacter,
                    r.endCharacter,
                    "full",
                    text,
                    r.endLine != r.startLine
                  )
                )
              }
            case _ => None
        case _ => None
    }.toList
    val standaloneCalls = doc.synthetics.iterator.flatMap { syn =>
      syn.tree match
        case app: s.ApplyTree =>
          app.function match
            case _: s.OriginalTree => None
            case _                 =>
              val r = syn.range.getOrElse(s.Range.defaultInstance)
              val enclosed = enclosingRanges.exists(parent => parent != r && contains(parent, r))
              // Already rendered as part of its using clause's note.
              val composedAway = conversions.contains(spanKey(r)) && usingSpans(spanKey(r))
              val text = h.renderTree(app, sourceLines, typeApps)
              Option.when(!enclosed && !composedAway && text.nonEmpty)(
                SourceAnnotation(
                  r.startLine,
                  r.startCharacter,
                  r.endCharacter,
                  "full",
                  text,
                  r.endLine != r.startLine
                )
              )
        case _ => None
    }.toList
    (usingCalls ++ standaloneCalls).distinct
