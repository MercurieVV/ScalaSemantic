package com.github.mercurievv.scalasemantic.analysis

import com.github.mercurievv.scalasemantic.analysis.render.TypeRenderer
import com.github.mercurievv.scalasemantic.analysis.symbols.SymbolQueries
import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex

import scala.meta.internal.semanticdb as s

/** Stateless implicit-resolution primitives over a [[SemanticIndex]], still awaiting their service:
  * which givens produce a type, the type an implicit provides, and its implicit dependencies.
  * Symbol lookups live in [[symbols.SymbolQueries]] and rendering in [[render.TypeRenderer]]; this
  * delegates to both.
  */
private[analysis] final class AnalyzerHelpers(
    index: SemanticIndex,
    locals: Map[String, s.SymbolInformation] = Map.empty
):

  /** Type and signature rendering over the same index and locals. */
  private val tr = TypeRenderer(index, locals)

  /** Symbol lookups and projections over the same index and locals. */
  private val sq = SymbolQueries(index, locals)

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
