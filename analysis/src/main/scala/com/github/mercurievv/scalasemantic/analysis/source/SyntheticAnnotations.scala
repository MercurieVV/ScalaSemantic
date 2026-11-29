package com.github.mercurievv.scalasemantic.analysis.source

import com.github.mercurievv.scalasemantic.analysis.render.TypeRenderer
import com.github.mercurievv.scalasemantic.model.*
import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex

import scala.meta.internal.semanticdb as s

/** Stateless source-annotation primitives over a [[SemanticIndex]]: which symbols an outline shows,
  * the note each SemanticDB synthetic (implicit argument, conversion, inferred type argument)
  * becomes, the compact rendering of a synthetic tree, and the inferred-type note of an unascribed
  * definition. Like [[TypeRenderer]] it reads only the index plus the `locals` of the one document
  * being annotated.
  */
private[analysis] final class SyntheticAnnotations(
    index: SemanticIndex,
    locals: Map[String, s.SymbolInformation] = Map.empty
):

  private val tr = TypeRenderer(index, locals)

  // --- document outline -----------------------------------------------------

  val outlineKinds: Set[s.SymbolInformation.Kind] = Set(
    s.SymbolInformation.Kind.CLASS,
    s.SymbolInformation.Kind.TRAIT,
    s.SymbolInformation.Kind.INTERFACE,
    s.SymbolInformation.Kind.OBJECT,
    s.SymbolInformation.Kind.METHOD,
    s.SymbolInformation.Kind.MACRO,
    s.SymbolInformation.Kind.TYPE,
    s.SymbolInformation.Kind.FIELD
  )

  def includeInOutline(symbol: String): Boolean =
    !index.isLocal(symbol) && tr.symbolInfo(symbol).exists { si =>
      outlineKinds.contains(si.kind) && si.displayName.nonEmpty && si.displayName != "<init>"
    }

  // --- annotated source -----------------------------------------------------

  /** An implicit-insertion or inferred-type-argument annotation for one synthetic. Each note's text
    * is self-anchored to the call it applies to (`a.map[String]`, `(using Show[A])`) rather than a
    * column, so the renderer prints it verbatim. `None` for synthetics we do not surface.
    */
  def syntheticAnnotation(
      syn: s.Synthetic,
      sourceLines: IndexedSeq[String]
  ): Option[SourceAnnotation] =
    val r = syn.range.getOrElse(s.Range.defaultInstance)
    syn.tree match
      case t: s.TypeApplyTree if t.typeArguments.nonEmpty =>
        // Anchor the inferred type-args to the CALL they apply to (`a.map[String]`), not the token
        // at the range start — which is the receiver (`a`), reading as `a[String]`.
        val targs = t.typeArguments.map(tr.renderType).mkString("[", ", ", "]")
        val anchor = functionAnchor(t.function, sourceLines)
        Some(
          SourceAnnotation(
            r.startLine,
            r.startCharacter,
            r.endCharacter,
            "inferred-type-args",
            if anchor.isEmpty then targs else s"$anchor$targs"
          )
        )
      case app: s.ApplyTree =>
        app.function match
          // using-args appended to a visible call: the function IS the original expression.
          case _: s.OriginalTree =>
            val args = app.arguments.iterator.flatMap(insertedSymbol).map(givenDisplay).toList
            Option.when(args.nonEmpty)(
              SourceAnnotation(
                r.startLine,
                r.startCharacter,
                r.endCharacter,
                "implicit",
                args.mkString("(using ", ", ", ")")
              )
            )
          // an implicit conversion wraps the original expression: show `conv(convertedExpr)`.
          // `apply` is the compiler's `.apply` insertion, not a real conversion — the type-args
          // note already covers that call, so drop it here.
          case fn =>
            insertedName(fn).filter(_ != "apply").map { c =>
              val arg =
                app.arguments.headOption.flatMap(convertedText(_, sourceLines)).getOrElse("…")
              SourceAnnotation(
                r.startLine,
                r.startCharacter,
                r.endCharacter,
                "implicit-conversion",
                s"$c($arg)"
              )
            }
      case _ => None

  /** The symbol an inserted implicit tree (a given/implicit/conversion reference) resolves to. */
  def insertedSymbol(tree: s.Tree): Option[String] =
    tree match
      case t: s.IdTree        => Some(t.symbol)
      case t: s.SelectTree    => t.id.flatMap(insertedSymbol)
      case t: s.TypeApplyTree => insertedSymbol(t.function)
      case t: s.ApplyTree     => insertedSymbol(t.function)
      case _                  => None

  /** Plain display name of an inserted implicit tree (used for conversion names — NOT type-ified).
    */
  def insertedName(tree: s.Tree): Option[String] =
    insertedSymbol(tree).map(index.displayName)

  /** Every global symbol referenced anywhere inside a synthetic tree — function AND arguments,
    * recursively. Unlike [[insertedSymbol]] (which follows only the applied function) this reaches
    * the summoned givens carried as arguments (`ApplyTree(render, [IdTree(doubleShow)])`), the very
    * names an implicit summon inserts with no textual occurrence. Used by import-explosion to learn
    * which members of an imported prefix are actually used.
    */
  def treeSymbols(tree: s.Tree): List[String] =
    tree match
      case t: s.IdTree        => List(t.symbol)
      case t: s.SelectTree    => treeSymbols(t.qualifier) ++ t.id.toList.flatMap(treeSymbols)
      case t: s.ApplyTree     => treeSymbols(t.function) ++ t.arguments.flatMap(treeSymbols)
      case t: s.TypeApplyTree => treeSymbols(t.function)
      case t: s.FunctionTree  => t.parameters.toList.flatMap(treeSymbols) ++ treeSymbols(t.body)
      case t: s.MacroExpansionTree => treeSymbols(t.beforeExpansion)
      case _                       => Nil

  /** How to name a summoned given: its identifier when informative, else its TYPE. A synthetic
    * evidence/`x$` parameter (`evidence$1`) or a type-like capitalised standard given (`Int`, the
    * `Ordering.Int` val) tells the reader nothing — render `Show[A]` / `Ordering[Int]` instead.
    */
  private def givenDisplay(symbol: String): String =
    val name = tr.nameOf(symbol)
    val uninformative = name.isEmpty || name.contains('$') || name.headOption.exists(_.isUpper)
    if !uninformative then name
    else
      val tpe = tr.renderType(tr.symbolInfo(symbol).map(tr.valueType).getOrElse(s.Type.Empty))
      if tpe.nonEmpty then tpe
      else
        // stdlib givens (`Ordering.Int`) carry no indexed signature — synthesize `Owner[Name]`.
        val owner = tr.nameOf(index.owner(symbol))
        if owner.nonEmpty && name.nonEmpty then s"$owner[$name]" else name

  /** The call a synthetic's function applies to, for anchoring a type-args note: `render`, `a.map`,
    * `List.apply`. Reuses [[renderTree]] to render the function expression, then collapses a
    * complex receiver (one containing a nested call) to just its trailing `.method`, so the note
    * never re-inlines a whole sub-expression.
    */
  def functionAnchor(tree: s.Tree, sourceLines: IndexedSeq[String]): String =
    val full = renderTree(tree, sourceLines)
    if full.nonEmpty && !full.contains('(') && full.length <= 24 then full
    else
      tree match
        case t: s.TypeApplyTree => functionAnchor(t.function, sourceLines)
        case t: s.SelectTree    => t.id.map(id => s".${renderTree(id, sourceLines)}").getOrElse("…")
        case _ if full.isEmpty  => ""
        case _                  =>
          // complex `OriginalTree` (e.g. `List(...).sortBy`): keep only the trailing `.member`.
          val dot = full.lastIndexOf('.')
          if dot >= 0 && dot < full.length - 1 && !full.substring(dot + 1).exists("([".contains(_))
          then s".${full.substring(dot + 1)}"
          else "…"

  /** Source text of the expression an implicit conversion wrapped, if recoverable. */
  private def convertedText(tree: s.Tree, sourceLines: IndexedSeq[String]): Option[String] =
    tree match
      case o: s.OriginalTree =>
        val src = originalText(o.range, sourceLines, Map.empty)
        Option.when(src.nonEmpty)(src)
      case _ => None

  /** Render one synthetic tree as a compact elaborated expression. */
  def renderTree(
      tree: s.Tree,
      sourceLines: IndexedSeq[String],
      typeApps: Map[(Int, Int, Int), String] = Map.empty
  ): String =
    tree match
      case t: s.ApplyTree =>
        val base = renderTree(t.function, sourceLines, typeApps)
        val args = t.arguments.map(renderTree(_, sourceLines, typeApps)).filter(_.nonEmpty)
        val originalFunction = t.function match
          case _: s.OriginalTree => true
          case _                 => false
        if args.isEmpty then base
        else if originalFunction || t.arguments.forall(insertedName(_).nonEmpty) then
          // using-args: name each summoned given by identifier-or-type (so `evidence$1` -> `Show[A]`,
          // `Ordering.Int` -> `Ordering[Int]`), same rule the terse path uses.
          val usingArgs =
            t.arguments.map(renderUsingArg(_, sourceLines, typeApps)).filter(_.nonEmpty)
          s"$base${usingArgs.mkString("(using ", ", ", ")")}"
        else
          t.arguments match
            // Scala 3 records an inserted `.apply` as `apply(<the original call>)`: `f(2)` with
            // `f` a function value is `apply(f(2))`. Its callee is the original text before the
            // argument list, so it renders as `f.apply(2)`, keeping the receiver.
            case Seq(orig: s.OriginalTree) if base == "apply" =>
              // Only a plain path (`f`, `xs.lift`, `Note`) is a callee: an interpolated string's
              // `StringContext.apply` has the literal itself as its "original call", and its first
              // `(` is literal text, so no faithful rendering exists — none is better than a wrong one.
              val (callee, call) = originalText(orig.range, sourceLines, typeApps).span(_ != '(')
              val plainPath =
                callee.nonEmpty && callee.forall(c => c.isLetterOrDigit || "_$.".contains(c))
              if call.isEmpty then s"$base${args.mkString("(", ", ", ")")}"
              else if plainPath then s"$callee.$base$call"
              else ""
            case Seq(orig: s.OriginalTree) =>
              originalText(orig.range, sourceLines, typeApps).dropWhile(_ != '(') match
                case ""   => s"$base${args.mkString("(", ", ", ")")}"
                case call => s"$base$call"
            case _ => s"$base${args.mkString("(", ", ", ")")}"
      case t: s.TypeApplyTree =>
        withTypeArgs(renderTree(t.function, sourceLines, typeApps), t.typeArguments)
      case t: s.SelectTree =>
        val base = renderTree(t.qualifier, sourceLines, typeApps)
        val name = t.id.map(renderTree(_, sourceLines, typeApps)).getOrElse("")
        if base.isEmpty then name else s"$base.$name"
      case t: s.IdTree       => tr.nameOf(t.symbol)
      case t: s.OriginalTree =>
        originalText(t.range, sourceLines, typeApps)
      case _ => ""

  /** Render a summoned given in using-argument position: a bare given by [[givenDisplay]] (so an
    * evidence/`Ordering.Int` name becomes its type), a nested given-application recursively (so
    * `listShow(using intShow)` keeps its shape), otherwise defer to [[renderTree]].
    */
  private def renderUsingArg(
      tree: s.Tree,
      sourceLines: IndexedSeq[String],
      typeApps: Map[(Int, Int, Int), String]
  ): String =
    tree match
      case t: s.IdTree     => givenDisplay(t.symbol)
      case t: s.SelectTree => t.id.flatMap(insertedSymbol).map(givenDisplay).getOrElse("")
      case t: s.ApplyTree  =>
        val base = renderUsingArg(t.function, sourceLines, typeApps)
        val nested = t.arguments.map(renderUsingArg(_, sourceLines, typeApps)).filter(_.nonEmpty)
        if nested.isEmpty then base else s"$base${nested.mkString("(using ", ", ", ")")}"
      case t: s.TypeApplyTree =>
        withTypeArgs(renderUsingArg(t.function, sourceLines, typeApps), t.typeArguments)
      case other => renderTree(other, sourceLines, typeApps)

  /** `base` applied to the rendered `typeArguments` (`base[A, B]`); `base` alone when none render.
    */
  private def withTypeArgs(base: String, typeArguments: Seq[s.Type]): String =
    val args = typeArguments.map(tr.renderType).filter(_.nonEmpty)
    if args.isEmpty then base else args.mkString(s"$base[", ", ", "]")

  def typeApplyOriginalRange(tree: s.Tree): Option[s.Range] =
    tree match
      case t: s.OriginalTree => t.range
      case t: s.SelectTree   => typeApplyOriginalRange(t.qualifier)
      case _                 => None

  def originalText(
      range: Option[s.Range],
      sourceLines: IndexedSeq[String],
      typeApps: Map[(Int, Int, Int), String]
  ): String =
    range match
      case Some(r) if r.startLine == r.endLine =>
        val src = sourceLines.lift(r.startLine).getOrElse("")
        val base = src.slice(r.startCharacter, r.endCharacter)
        val contained = typeApps.toList
          .collect {
            case ((line, start, end), args)
                if line == r.startLine && start >= r.startCharacter && end <= r.endCharacter =>
              (start - r.startCharacter, end - r.startCharacter, args)
          }
          // Each splice happens AT `end`, so the fold must run in descending END order. Sorting by
          // start is a different ordering: a nested type application (`List.apply[String]`) starts
          // after the range that encloses it (`sizes(…).sum[Int]`) but ends well before it, so
          // start-order splices the inner one first and shifts the outer one's index off its mark —
          // landing the type args inside an argument, e.g. `"bb[Int]"`.
          .sortBy { case (start, end, _) => (-end, -start) }
        contained.foldLeft(base) { case (acc, (_, end, args)) =>
          acc.take(end) + args + acc.drop(end)
        }
      case _ => ""

  val annotatedDefKinds: Set[s.SymbolInformation.Kind] =
    Set(s.SymbolInformation.Kind.METHOD, s.SymbolInformation.Kind.FIELD)

  /** The inferred result/value type of a definition occurrence, as a `: T` note — but only when the
    * source line did not already ascribe a type (so explicitly-typed definitions stay un-noted).
    */
  def defTypeAnnotation(
      occ: s.SymbolOccurrence,
      sourceLines: IndexedSeq[String]
  ): Option[SourceAnnotation] =
    if occ.role != s.SymbolOccurrence.Role.DEFINITION then None
    else
      tr.symbolInfo(occ.symbol)
        .filter(si => annotatedDefKinds.contains(si.kind) && si.displayName != "<init>")
        .flatMap { si =>
          val declared = si.signature match
            case m: s.MethodSignature => m.returnType
            case v: s.ValueSignature  => v.tpe
            case _                    => s.Type.Empty
          // Scala 3 records a parameterless def (`def cancel = …`) as a value of by-name type; the
          // `=>` is how it is called, not part of its result type, and `def cancel: => T` is no
          // valid ascription.
          val tpe = declared match
            case s.ByNameType(t) => t
            case t               => t
          val rendered = tr.renderType(tpe)
          val r = occ.range.getOrElse(s.Range.defaultInstance)
          if rendered.isEmpty || SourceText.ascribedInSignature(
              sourceLines,
              r.startLine,
              r.startCharacter
            )
          then None
          else
            Some(
              SourceAnnotation(
                r.startLine,
                r.startCharacter,
                r.endCharacter,
                "inferred-type",
                s": $rendered"
              )
            )
        }
