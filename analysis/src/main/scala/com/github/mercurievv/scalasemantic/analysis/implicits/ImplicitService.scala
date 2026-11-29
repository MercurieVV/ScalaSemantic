package com.github.mercurievv.scalasemantic.analysis.implicits

import com.github.mercurievv.scalasemantic.analysis.AnalysisContext
import com.github.mercurievv.scalasemantic.analysis.render.TypeRenderer
import com.github.mercurievv.scalasemantic.analysis.symbols.SymbolQueries
import com.github.mercurievv.scalasemantic.model.*
import com.github.mercurievv.scalasemantic.model.InputTypes.*
import stainless.annotation.pure

/** The implicit tools: which givens produce a type, the chain of implicit dependencies they pull
  * in, and the resolution tree of an applied type. Everything it reads is its [[AnalysisContext]];
  * the stateless primitives it composes live in [[ImplicitQueries]], symbol lookups in
  * [[symbols.SymbolQueries]] and rendering in [[render.TypeRenderer]].
  */
final class ImplicitService(val ctx: AnalysisContext):

  import ctx.index

  private val iq = ImplicitQueries(index)
  private val tr = TypeRenderer(index)
  private val sq = SymbolQueries(index)

  // --- resolve-implicits ----------------------------------------------------

  /** Implicit/given instances in the index that produce the given type (by symbol). For a `given`
    * object this is a parent it extends; for a `given def` it is the (possibly synthetic) return
    * type's parent. `chosen` is set only when exactly one candidate exists.
    */
  @pure
  def resolveImplicits(typeSymbol: TypeSymbol): ImplicitResolution =
    val sym = typeSymbol.value
    val candidates = iq.implicitsProducing(sym).map { si =>
      ImplicitCandidate(
        sq.symbolRef(si.symbol),
        tr.renderType(iq.producedType(si)),
        fromExplicitImport = false
      )
    }
    val chosen = candidates match
      case one :: Nil => Some(one.target)
      case _          => None
    ImplicitResolution(sym, chosen, candidates)
      .ensuring(res =>
        res.chosen.isDefined == (res.candidates.size == 1) && res.chosen.forall(c =>
          res.candidates.headOption.exists(_.target == c)
        )
      )

  // --- trace-implicit-chain -------------------------------------------------

  /** Givens producing `typeSymbol`, plus the implicit dependencies they pull in, walked
    * transitively. Each step records the implicit-parameter types it `dependsOn`.
    */
  def traceImplicitChain(
      typeSymbol: TypeSymbol,
      appliedType: Option[String] = None
  ): ImplicitChain =
    val sym = typeSymbol.value
    def loop(
        queue: List[String],
        seenTypes: List[String],
        steps: List[ImplicitChainStep]
    ): List[ImplicitChainStep] =
      queue match
        case Nil         => steps
        case tpe :: rest =>
          if seenTypes.contains(tpe) then loop(rest, seenTypes, steps)
          else
            val produced = iq.implicitsProducing(tpe)
            val newSteps = produced.map { si =>
              val deps = iq.implicitDependencyHeads(si)
              ImplicitChainStep(sq.symbolRef(si.symbol), tr.renderType(iq.producedType(si)), deps)
            }
            val nextTypes = produced.flatMap(iq.implicitDependencyHeads)
            loop(rest ::: nextTypes, tpe :: seenTypes, steps ::: newSteps)
    ImplicitChain(
      sym,
      loop(List(sym), Nil, Nil).distinctBy(_.target.symbol),
      appliedType.map(resolveImplicitTree)
    )

  private case class TypePattern(name: String, args: List[TypePattern]):
    def rendered: String =
      if args.isEmpty then name else args.map(_.rendered).mkString(s"$name[", ", ", "]")

  private def resolveImplicitTree(targetType: String): ImplicitTree =
    def typeSymbolForName(name: String): Option[String] =
      index.symbols.values
        .filter(si => index.isType(si.symbol) && si.displayName == name)
        .toList
        .sortBy(_.symbol)
        .headOption
        .map(_.symbol)

    def parseType(s0: String): TypePattern =
      val s = s0.trim
      val bracket = s.indexOf('[')
      if bracket < 0 then TypePattern(s, Nil)
      else
        val name = s.take(bracket).trim
        val inside = s.drop(bracket + 1).dropRight(1)
        TypePattern(name, splitTypeArgs(inside).map(parseType))

    def splitTypeArgs(s: String): List[String] =
      val (parts, last, _) = s.foldLeft((List.empty[String], "", 0)) {
        case ((acc, cur, depth), ',') if depth == 0 =>
          (cur.trim :: acc, "", depth)
        case ((acc, cur, depth), '[') =>
          (acc, s"$cur[", depth + 1)
        case ((acc, cur, depth), ']') =>
          (acc, s"$cur]", depth - 1)
        case ((acc, cur, depth), c) =>
          (acc, s"$cur$c", depth)
      }
      (last.trim :: parts).filter(_.nonEmpty).reverse

    def unify(
        pattern: TypePattern,
        wanted: TypePattern,
        tparams: Set[String],
        bindings: Map[String, TypePattern]
    ): Option[Map[String, TypePattern]] =
      if tparams.contains(pattern.name) && pattern.args.isEmpty then
        bindings.get(pattern.name) match
          case Some(bound) if bound == wanted => Some(bindings)
          case Some(_)                        => None
          case None                           => Some(bindings.updated(pattern.name, wanted))
      else if pattern.name == wanted.name && pattern.args.size == wanted.args.size then
        pattern.args.zip(wanted.args).foldLeft(Option(bindings)) {
          case (Some(acc), (p, w)) => unify(p, w, tparams, acc)
          case (None, _)           => None
        }
      else None

    def substitute(tpe: TypePattern, bindings: Map[String, TypePattern]): TypePattern =
      bindings.getOrElse(tpe.name, tpe.copy(args = tpe.args.map(substitute(_, bindings))))

    def build(target: TypePattern, seen: Set[String]): ImplicitTree =
      val targetText = target.rendered
      if seen.contains(targetText) then
        ImplicitTree(targetText, None, Nil, Nil, ambiguous = false, cycle = true)
      else
        val candidates = typeSymbolForName(target.name).toList.flatMap { head =>
          iq.implicitsProducing(head).flatMap { si =>
            val produced = parseType(tr.renderType(iq.producedType(si)))
            unify(produced, target, tr.typeParameterNames(si), Map.empty).map(si -> _)
          }
        }
        val renderedCandidates = candidates.map { (si, _) =>
          ImplicitCandidate(
            sq.symbolRef(si.symbol),
            tr.renderType(iq.producedType(si)),
            fromExplicitImport = false
          )
        }
        val chosen = candidates match
          case (si, bindings) :: Nil =>
            val children = iq.implicitDependencyTypes(si).map { dep =>
              build(substitute(parseType(tr.renderType(dep)), bindings), seen + targetText)
            }
            ImplicitTree(
              targetText,
              Some(sq.symbolRef(si.symbol)),
              renderedCandidates,
              children,
              ambiguous = false,
              cycle = false
            )
          case _ =>
            ImplicitTree(
              targetText,
              None,
              renderedCandidates,
              Nil,
              ambiguous = candidates.size > 1,
              cycle = false
            )
        chosen

    build(parseType(targetType), Set.empty)
