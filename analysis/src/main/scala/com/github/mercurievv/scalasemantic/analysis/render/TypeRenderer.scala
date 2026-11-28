package com.github.mercurievv.scalasemantic.analysis.render

import com.github.mercurievv.scalasemantic.model.ParameterList
import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex

import scala.meta.internal.semanticdb as s

/** Renders SemanticDB types and signatures as readable Scala text: types, method signatures,
  * type-alias bounds, literal constants, and a local binding's type. Stateless over a
  * [[SemanticIndex]] — it only reads the index — plus the `locals` of the one document being
  * rendered, because local ids (`local0`, …) restart in every file.
  */
private[analysis] final class TypeRenderer(
    index: SemanticIndex,
    locals: Map[String, s.SymbolInformation] = Map.empty
):

  /** A symbol's information; a local resolves only through `locals` (see the class doc). */
  private[analysis] def symbolInfo(symbol: String): Option[s.SymbolInformation] =
    if index.isLocal(symbol) then locals.get(symbol) else index.info(symbol)

  /** A symbol's display name: a local this document defines by its own entry. Any other local falls
    * back to the index-wide table — the renderer renders method signatures whose types mention
    * local types (structural refinements, local classes) without a document at hand, and a name is
    * far less wrong than an empty type. Types and given resolution stay strict ([[symbolInfo]]).
    */
  private[analysis] def nameOf(symbol: String): String =
    locals.get(symbol).map(_.displayName).getOrElse(index.displayName(symbol))

  /** The symbols a scope declares: its hardlinked infos, else its symlinks resolved. */
  private[analysis] def scopeInfos(scope: Option[s.Scope]): Seq[s.SymbolInformation] =
    scope.toSeq.flatMap { sc =>
      if sc.hardlinks.nonEmpty then sc.hardlinks
      else sc.symlinks.flatMap(symbolInfo)
    }

  /** A local's rendered type, or `?` when SemanticDB recorded none — Scala leaves the inferred type
    * of an unascribed local val Empty, so the caller must supply it (the binding name is always
    * exact).
    */
  def localTypeText(symbol: String): String =
    val rendered = renderType(symbolInfo(symbol).map(valueType).getOrElse(s.Type.Empty))
    if rendered.isEmpty then "?" else rendered

  def typeParameterNames(info: s.SymbolInformation): Set[String] =
    info.signature match
      case m: s.MethodSignature => scopeInfos(m.typeParameters).map(_.displayName).toSet
      case _                    => Set.empty

  /** A symbol's type as text: a method's return, a value's type, else the symbol's own name. */
  def typeString(symbol: String): String =
    symbolInfo(symbol).map(_.signature) match
      case Some(m: s.MethodSignature) => renderType(m.returnType)
      case Some(v: s.ValueSignature)  => renderType(v.tpe)
      case _                          => nameOf(symbol)

  def valueType(info: s.SymbolInformation): s.Type =
    info.signature match
      case v: s.ValueSignature  => v.tpe
      case m: s.MethodSignature => m.returnType
      case _                    => s.Type.Empty

  def isImplicit(info: s.SymbolInformation): Boolean =
    (info.properties & s.SymbolInformation.Property.IMPLICIT.value) != 0

  def renderMethod(
      name: String,
      tparams: List[String],
      plists: List[ParameterList],
      ret: String
  ): String =
    val tp = if tparams.isEmpty then "" else tparams.mkString("[", ", ", "]")
    val ps = plists.map { pl =>
      val prefix = if pl.isImplicit then "implicit " else ""
      pl.parameters.map(p => s"${p.name}: ${p.tpe}").mkString(s"($prefix", ", ", ")")
    }.mkString
    s"def $name$tp$ps: $ret"

  /** Best-effort rendering of a SemanticDB type to readable Scala-ish text. */
  def renderType(tpe: s.Type): String =
    tpe match
      case s.TypeRef(_, sym, args) =>
        val base = nameOf(sym)
        if args.isEmpty then base else args.map(renderType).mkString(s"$base[", ", ", "]")
      case s.SingleType(_, sym)    => s"${nameOf(sym)}.type"
      case s.ThisType(sym)         => s"${nameOf(sym)}.this"
      case s.SuperType(_, sym)     => nameOf(sym)
      case s.ByNameType(t)         => s"=> ${renderType(t)}"
      case s.RepeatedType(t)       => s"${renderType(t)}*"
      case s.WithType(ts)          => ts.map(renderType).mkString(" with ")
      case s.IntersectionType(ts)  => ts.map(renderType).mkString(" & ")
      case s.UnionType(ts)         => ts.map(renderType).mkString(" | ")
      case s.AnnotatedType(_, t)   => renderType(t)
      case s.ExistentialType(t, _) => renderType(t)
      case s.UniversalType(_, t)   => renderType(t)
      case s.StructuralType(t, _)  => renderType(t)
      case s.ConstantType(c)       => renderConstant(c)
      case l: s.LambdaType         => renderLambda(l)
      case _                       => ""

  /** A Scala 3 type lambda, as a higher-kinded type argument carries it: `IO` passed for `F[_]` is
    * recorded as `[A] =>> IO[A]`. Rendered as the bare constructor when the lambda only eta-expands
    * one (`IO`, `Kleisli[F, Universe, *]` stays a lambda), otherwise as `[A] =>> T`. Never empty
    * when its result type renders, so an argument list never shows a blank slot.
    */
  private def renderLambda(l: s.LambdaType): String =
    val params: Seq[(String, String)] = l.parameters.toSeq.flatMap(sc =>
      if sc.hardlinks.nonEmpty then sc.hardlinks.map(p => p.symbol -> p.displayName)
      else sc.symlinks.map(p => p -> nameOf(p))
    )
    val body = renderType(l.returnType)
    l.returnType match
      case s.TypeRef(_, sym, args)
          if params.nonEmpty && args.map(typeRefSymbol) == params.map((p, _) => Some(p)) =>
        nameOf(sym)
      case _ if body.isEmpty => ""
      case _                 =>
        val names = params.map((_, n) => if n.isEmpty then "_" else n)
        if names.isEmpty then body else names.mkString("[", ", ", s"] =>> $body")

  private def typeRefSymbol(t: s.Type): Option[String] =
    t match
      case s.TypeRef(_, sym, Nil) => Some(sym)
      case _                      => None

  /** Compact signature-suffix rendering of a type-alias / opaque-type / abstract-type declaration.
    *
    * A transparent alias has `lowerBound == upperBound == RHS` and renders as `[T] = <RHS>`; a
    * bounded or opaque type renders as `[T] >: <Lo> <: <Hi>`, dropping a trivial `Nothing` lower or
    * `Any` upper bound. SemanticDB hides an opaque type's RHS, so those surface as `>: Nothing <:
    * Any` rather than empty. One level only — no transitive dealiasing.
    */
  def renderTypeSignature(t: s.TypeSignature): String =
    val tps = scopeInfos(t.typeParameters).map(_.displayName)
    val tp = if tps.isEmpty then "" else tps.mkString("[", ", ", "]")
    val lo = renderType(t.lowerBound)
    val hi = renderType(t.upperBound)
    val bounds =
      if t.lowerBound == t.upperBound && lo.nonEmpty then s"= $lo"
      else
        val loPart = if lo.isEmpty || lo == "Nothing" then "" else s">: $lo"
        val hiPart = if hi.isEmpty || hi == "Any" then "" else s"<: $hi"
        List(loPart, hiPart).filter(_.nonEmpty).mkString(" ") match
          case ""    => ">: Nothing <: Any"
          case other => other
    s"$tp $bounds".strip

  /** Render a literal/constant type (Scala 3 singleton-literal types, e.g. `42`, `"x"`, `true`). */
  def renderConstant(c: s.Constant): String =
    c match
      case s.IntConstant(v)     => v.toString
      case s.LongConstant(v)    => s"${v}L"
      case s.FloatConstant(v)   => s"${v}f"
      case s.DoubleConstant(v)  => v.toString
      case s.BooleanConstant(v) => v.toString
      case s.CharConstant(v)    => s"'${v.toChar}'"
      case s.StringConstant(v)  => s"\"$v\""
      case s.ShortConstant(v)   => v.toString
      case s.ByteConstant(v)    => v.toString
      case s.UnitConstant()     => "Unit"
      case s.NullConstant()     => "null"
      case _                    => ""

private[analysis] object TypeRenderer:

  /** How many lines a definition's signature may span before `ascribedInSignature` gives up: far
    * beyond any real parameter list, small enough that an unbalanced bracket in a string cannot
    * send the scan through the rest of the file.
    */
  val MaxSignatureLines: Int = 200
