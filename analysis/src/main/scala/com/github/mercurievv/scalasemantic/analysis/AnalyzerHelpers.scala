package com.github.mercurievv.scalasemantic.analysis

import com.github.mercurievv.scalasemantic.analysis.render.TypeRenderer
import com.github.mercurievv.scalasemantic.analysis.symbols.SymbolQueries
import com.github.mercurievv.scalasemantic.model.*
import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex

import scala.meta.internal.semanticdb as s

/** Stateless query helpers over a [[SemanticIndex]] still awaiting their service: source annotation
  * (synthetics, inferred types, outline kinds), comment stripping, and the implicit-resolution
  * primitives. Symbol lookups live in [[symbols.SymbolQueries]] and rendering in
  * [[render.TypeRenderer]]; this delegates to both.
  */
private[analysis] final class AnalyzerHelpers(
    index: SemanticIndex,
    locals: Map[String, s.SymbolInformation] = Map.empty
):

  /** Type and signature rendering over the same index and locals. */
  private val tr = TypeRenderer(index, locals)

  /** Symbol lookups and projections over the same index and locals. */
  private val sq = SymbolQueries(index, locals)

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
        val base = renderTree(t.function, sourceLines, typeApps)
        val args = t.typeArguments.map(tr.renderType).filter(_.nonEmpty)
        if args.isEmpty then base else args.mkString(s"$base[", ", ", "]")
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
        val base = renderUsingArg(t.function, sourceLines, typeApps)
        val targs = t.typeArguments.map(tr.renderType).filter(_.nonEmpty)
        if targs.isEmpty then base else targs.mkString(s"$base[", ", ", "]")
      case other => renderTree(other, sourceLines, typeApps)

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
          if rendered.isEmpty || ascribedInSignature(sourceLines, r.startLine, r.startCharacter)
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

  /** Whether the definition whose name starts at `nameStart` on `line` already has an explicit type
    * ascription: a top-level `:` (outside any `()`/`[]` group) before the `=` of its body.
    */
  def alreadyAscribed(line: String, nameStart: Int): Boolean =
    @annotation.tailrec
    def scan(i: Int, depth: Int): Boolean =
      if i >= line.length then false
      else
        line.charAt(i) match
          case '=' if depth == 0 => false
          case ':' if depth == 0 => true
          case '(' | '['         => scan(i + 1, depth + 1)
          case ')' | ']'         => scan(i + 1, depth - 1)
          case _                 => scan(i + 1, depth)
    nameStart >= 0 && nameStart < line.length && scan(nameStart, 0)

  /** [[alreadyAscribed]] for a signature that may continue past its first line: a parameter or
    * type-parameter list still open at the end of a line carries the scan on to the next, so
    * `def serve(\n  root: Path\n): Unit =` counts as ascribed. A line that ends outside every group
    * ends the signature, as it does in Scala. A `//` comment ends the line's scan.
    */
  def ascribedInSignature(lines: IndexedSeq[String], lineNo: Int, nameStart: Int): Boolean =
    @annotation.tailrec
    def scan(l: Int, i: Int, depth: Int): Boolean =
      lines.lift(l) match
        case None                                                       => false
        case Some(line) if i >= line.length || line.startsWith("//", i) =>
          if depth > 0 && l - lineNo < TypeRenderer.MaxSignatureLines then scan(l + 1, 0, depth)
          else false
        case Some(line) =>
          line.charAt(i) match
            case '=' if depth == 0 => false
            case ':' if depth == 0 => true
            case '(' | '['         => scan(l, i + 1, depth + 1)
            case ')' | ']'         => depth > 0 && scan(l, i + 1, depth - 1)
            case _                 => scan(l, i + 1, depth)
    lines.lift(lineNo).exists(line => nameStart >= 0 && nameStart < line.length) &&
    scan(lineNo, nameStart, 0)

  /** Blank out line and block comments while preserving line count and string literals. */
  @SuppressWarnings(
    Array(
      "org.wartremover.warts.MutableDataStructures",
      "org.wartremover.warts.Var",
      "org.wartremover.warts.While"
    )
  )
  def stripComments(lines: IndexedSeq[String]): IndexedSeq[String] =
    val text = lines.mkString("\n")
    val out = new StringBuilder(text.length)
    // scalafix:off DisableSyntax.var
    var i = 0
    var inString = false
    var inChar = false
    var block = 0
    while i < text.length do
      val c = text.charAt(i)
      val d = if i + 1 < text.length then text.charAt(i + 1) else '\u0000'
      if block > 0 then
        if c == '*' && d == '/' then
          out.append("  ")
          i += 2
          block -= 1
        else
          out.append(if c == '\n' then '\n' else ' ')
          i += 1
      else if inString then
        out.append(c)
        if c == '\\' then
          out.append(d)
          i += 2
        else
          if c == '"' then inString = false
          i += 1
      else if inChar then
        out.append(c)
        if c == '\\' then
          out.append(d)
          i += 2
        else
          if c == '\'' then inChar = false
          i += 1
      else if c == '"' then
        inString = true
        out.append(c)
        i += 1
      else if c == '\'' then
        inChar = true
        out.append(c)
        i += 1
      else if c == '/' && d == '/' then
        while i < text.length && text.charAt(i) != '\n' do
          out.append(' ')
          i += 1
      else if c == '/' && d == '*' then
        block += 1
        out.append("  ")
        i += 2
      else
        out.append(c)
        i += 1
    // scalafix:on DisableSyntax.var
    out.toString.split("\n", -1).toIndexedSeq

  // --- implicits ------------------------------------------------------------

  /** Given/implicit *definitions* (a given object or def/val) whose produced type's head is
    * `typeSymbol`. Excludes implicit parameters and the synthetic self-class a `given ... with`
    * emits (whose members are owned by an implicit type).
    */
  def implicitsProducing(typeSymbol: String): List[s.SymbolInformation] =
    index.symbols.values
      .collect:
        case si
            if isGivenDefinition(si) && sq.parentSymbol(producedType(si)).contains(typeSymbol) =>
          si
      .toList
      .sortBy(_.symbol)

  def isGivenDefinition(info: s.SymbolInformation): Boolean =
    val k = info.kind
    tr.isImplicit(info) &&
    (k == s.SymbolInformation.Kind.OBJECT || k == s.SymbolInformation.Kind.METHOD) &&
    !tr.symbolInfo(index.owner(info.symbol)).exists(tr.isImplicit)

  /** The type an implicit instance provides: a given object's first non-Object parent, or a given
    * def/val's result type (unwrapping the synthetic self-class a `given ... with` emits).
    */
  def producedType(info: s.SymbolInformation): s.Type =
    info.signature match
      case c: s.ClassSignature  => c.parents.find(notObject).getOrElse(s.Type.Empty)
      case m: s.MethodSignature => unwrapSelfClass(m.returnType, info.displayName)
      case v: s.ValueSignature  => unwrapSelfClass(v.tpe, info.displayName)
      case _                    => s.Type.Empty

  /** If `tpe`'s head is the synthetic class named after the given (`given x ... with`), replace it
    * with the interface that class extends; otherwise return `tpe` unchanged.
    */
  def unwrapSelfClass(tpe: s.Type, givenName: String): s.Type =
    val isSelfClass = sq.parentSymbol(tpe).exists(sym => tr.nameOf(sym) == givenName)
    if !isSelfClass then tpe
    else
      sq.parentSymbol(tpe)
        .flatMap(tr.symbolInfo)
        .map(_.signature)
        .collect { case c: s.ClassSignature => c.parents.find(notObject) }
        .flatten
        .getOrElse(tpe)

  def notObject(tpe: s.Type): Boolean =
    !sq.parentSymbol(tpe).contains("java/lang/Object#")

  /** Head symbols of an implicit method's implicit-parameter types (its dependencies). */
  def implicitDependencyHeads(info: s.SymbolInformation): List[String] =
    info.signature match
      case m: s.MethodSignature =>
        m.parameterLists.toList
          .flatMap(scope => tr.scopeInfos(Some(scope)))
          .filter(tr.isImplicit)
          .flatMap(p => sq.parentSymbol(tr.valueType(p)))
      case _ => Nil

  def implicitDependencyTypes(info: s.SymbolInformation): List[s.Type] =
    info.signature match
      case m: s.MethodSignature =>
        m.parameterLists.toList
          .flatMap(scope => tr.scopeInfos(Some(scope)))
          .filter(tr.isImplicit)
          .map(tr.valueType)
      case _ => Nil
