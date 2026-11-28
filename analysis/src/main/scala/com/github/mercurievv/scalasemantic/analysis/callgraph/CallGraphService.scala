package com.github.mercurievv.scalasemantic.analysis.callgraph

import com.github.mercurievv.scalasemantic.analysis.AnalysisContext
import com.github.mercurievv.scalasemantic.analysis.render.TypeRenderer
import com.github.mercurievv.scalasemantic.analysis.symbols.SymbolQueries
import com.github.mercurievv.scalasemantic.model.*
import com.github.mercurievv.scalasemantic.model.InputTypes.*

import scala.meta.internal.semanticdb as s

/** The call-graph tools: the shortest call path between two methods, a method's call hierarchy and
  * how a value flows across method boundaries. The caller -> callee graph is built once per service
  * from occurrences in the index — everything it reads is its [[AnalysisContext]], so a rebuilt or
  * buffer-overlaid context yields a fresh graph. Symbol lookups come from
  * [[symbols.SymbolQueries]], rendering from [[render.TypeRenderer]].
  */
final class CallGraphService(val ctx: AnalysisContext):

  import ctx.index

  private val tr = TypeRenderer(index)
  private val sq = SymbolQueries(index)

  // --- call-graph path-find -------------------------------------------------

  /** Shortest call path `from -> ... -> to`, with the call-site edges that realize it. Empty `path`
    * means `to` is unreachable from `from`.
    */
  def callPath(from: MethodSymbol, to: MethodSymbol): CallGraphPath =
    val fromSym = from.value
    val toSym = to.value
    val adjacency = callGraph
    def bfs(frontier: List[List[String]], seen: Set[String]): List[String] =
      frontier match
        case Nil                          => Nil
        case (path @ (node :: _)) :: rest =>
          if node == toSym then path.reverse
          else
            val nexts = adjacency.getOrElse(node, Nil).map(_._1).filterNot(seen.contains)
            bfs(rest ::: nexts.map(_ :: path), seen ++ nexts)
        case _ :: rest => bfs(rest, seen) // unreachable: paths are always non-empty
    // bfs already yields List(fromSym) when fromSym == toSym (it matches on the first node), so no
    // special case is needed for the trivial path.
    val nodes = bfs(List(List(fromSym)), Set(fromSym))
    val edges = nodes
      .zip(nodes.drop(1))
      .flatMap { (a, b) =>
        adjacency.getOrElse(a, Nil).find(_._1 == b).map { (_, loc) =>
          CallEdge(sq.symbolRef(a), sq.symbolRef(b), loc)
        }
      }
    CallGraphPath(sq.symbolRef(fromSym), sq.symbolRef(toSym), nodes.map(sq.symbolRef), edges)

  // --- call hierarchy -------------------------------------------------------

  /** The call hierarchy for `symbol` as a tree, up to `depth` levels, in the given `direction`
    * ("callers" = incoming, "callees" = outgoing). Cycles are broken by tracking visited symbols
    * per path so that a recursive call appears as a leaf with no children.
    */
  def callHierarchy(
      symbol: MethodSymbol,
      depth: PositiveInt,
      direction: String
  ): CallHierarchy =
    val sym = symbol.value
    val adj: Map[String, List[(String, Location)]] =
      if direction == "callers" then reverseCallGraph else callGraph

    def buildNode(
        current: String,
        at: Option[Location],
        remaining: Int,
        visited: Set[String]
    ): CallHierarchyNode =
      val children =
        if remaining <= 0 || visited.contains(current) then Nil
        else
          adj.getOrElse(current, Nil).map { (child, loc) =>
            buildNode(child, Some(loc), remaining - 1, visited + current)
          }
      CallHierarchyNode(sq.symbolRef(current), at, children)

    val root = buildNode(sym, None, depth.value, Set.empty)
    CallHierarchy(sym, index.displayName(sym), direction, depth.value, root)

  // --- value flow -----------------------------------------------------------

  /** Trace how the value held by a val/binding/parameter propagates through the codebase: a BFS
    * from `symbol` over its references, classifying each as a flow relation and following it across
    * method boundaries — into a renamed parameter when the value is passed as an argument, into a
    * fresh local when it is re-bound, etc. A node with no outgoing flow is a terminal, classified
    * by how the value left it (`function_result`, `method_receiver`, `external_boundary`,
    * `discarded`); a flow into a binding of a different head type is recorded but not expanded when
    * `stopOnTypeWidening` (terminal `type_widened`); nodes reached at `maxDepth` are reported in
    * `truncatedAt` (`depth_limit`).
    *
    * Classification is occurrence-grounded (no AST): per reference, co-located occurrences on the
    * same line decide the relation — a preceding local definition with no intervening call is an
    * assignment; a preceding method reference makes the value an argument, positionally matched to
    * that method's value parameter; a method reference immediately after the value is a receiver
    * use; a value in tail position of its enclosing method body is a return.
    */
  def valueFlow(
      symbol: SemanticDbSymbol,
      maxDepth: PositiveInt,
      stopOnTypeWidening: Boolean
  ): ValueFlowResult =
    val start = symbol.value
    val limit = maxDepth.value
    import s.SymbolOccurrence.Role.{DEFINITION, REFERENCE}
    import scala.math.Ordering.Implicits.infixOrderingOps

    final case class Flow(
        relation: String,
        to: Option[String],
        at: Location,
        paramName: Option[String] = None,
        coParameters: List[String] = Nil
    )

    def isValueRef(sym: String): Boolean =
      !index.isMethod(sym) && !index.isType(sym) && !index.isPackage(sym)

    def headType(sym: String): Option[String] =
      index.info(sym).map(tr.valueType).flatMap(sq.parentSymbol)

    def widened(from: String, to: String): Boolean =
      (headType(from), headType(to)) match
        case (Some(a), Some(b)) => a != b
        case _                  => false

    def definitionLocation(sym: String): Option[Location] =
      index
        .occurrencesOf(sym)
        .collectFirst:
          case (uri, occ) if occ.role == DEFINITION => sq.location(uri, occ.range)

    def node(sym: String, depth: Int): ValueFlowNode =
      val encMethodSym = index.ownerChain(sym).find(index.isMethod)
      ValueFlowNode(
        sym,
        index.displayName(sym),
        tr.typeString(sym),
        definitionLocation(sym),
        depth,
        encMethodSym.map(index.displayName),
        sq.kindName(sym).value
      )

    def valueParamSymbols(methodSym: String): List[String] =
      index
        .info(methodSym)
        .map(_.signature)
        .collect { case m: s.MethodSignature =>
          m.parameterLists.flatMap(sc => tr.scopeInfos(Some(sc)).map(_.symbol)).toList
        }
        .getOrElse(Nil)

    def startCol(o: s.SymbolOccurrence): Int = o.range.map(_.startCharacter).getOrElse(0)
    def endCol(o: s.SymbolOccurrence): Int = o.range.map(_.endCharacter).getOrElse(0)
    def pos(o: s.SymbolOccurrence): (Int, Int) =
      (o.range.map(_.startLine).getOrElse(0), startCol(o))

    // Is `occ` the last value reference in its enclosing method body — a tail/return position?
    def isTailReturn(doc: s.TextDocument, occ: s.SymbolOccurrence): Boolean =
      val ordered = doc.occurrences.sortBy(pos)
      val methodDefs = ordered.filter(o => o.role == DEFINITION && index.isMethod(o.symbol))
      val p = pos(occ)
      methodDefs.filter(m => pos(m) <= p).lastOption.exists { enclosing =>
        val mPos = pos(enclosing)
        val nextDef = methodDefs.find(d => pos(d) > mPos).map(pos)
        val body = ordered.filter { o =>
          val q = pos(o)
          q > mPos && nextDef.forall(q < _) && o.role == REFERENCE && isValueRef(o.symbol)
        }
        body.lastOption.contains(occ)
      }

    def classifyRef(uri: String, doc: s.TextDocument, occ: s.SymbolOccurrence): Option[Flow] =
      def maxByStartCol(occs: Seq[s.SymbolOccurrence]): Option[s.SymbolOccurrence] =
        occs.foldLeft(Option.empty[s.SymbolOccurrence]) { (acc, x) =>
          acc match
            case None      => Some(x)
            case Some(max) => if startCol(x) > startCol(max) then Some(x) else Some(max)
        }

      occ.range.map { r =>
        val col = r.startCharacter
        val rEnd = r.endCharacter
        val at = sq.location(uri, Some(r))
        val onLine = doc.occurrences.filter(_.range.exists(_.startLine == r.startLine))
        val receiver = onLine.exists(o =>
          o.role == REFERENCE && index.isMethod(o.symbol) && startCol(o) == rEnd + 1
        )
        if receiver then Flow("method_receiver", None, at)
        else
          val before = onLine.filter(o => startCol(o) < col)
          val methodBefore = before.filter(o => o.role == REFERENCE && index.isMethod(o.symbol))
          val localDefBefore =
            before.filter(o =>
              o.role == DEFINITION && index.isLocal(o.symbol) && isValueRef(o.symbol)
            )
          val maxLocalDef = maxByStartCol(localDefBefore)
          val maxMethodBefore = maxByStartCol(methodBefore)
          maxMethodBefore match
            case None =>
              maxLocalDef match
                case Some(ld) => Flow("assigned_to", Some(ld.symbol), at)
                case None     =>
                  if isTailReturn(doc, occ) then Flow("returned_from", None, at)
                  else Flow("discarded", None, at)
            case Some(callee) =>
              val calleeEnd = endCol(callee)
              val argIndex = onLine.count(o =>
                o.role == REFERENCE && isValueRef(o.symbol) &&
                  o.range.exists(rg => rg.startCharacter > calleeEnd && rg.startCharacter < col)
              )
              val allParams = valueParamSymbols(callee.symbol)
              allParams.lift(argIndex) match
                case Some(p) =>
                  val pName = index.displayName(p)
                  val coPars = allParams.filterNot(_ == p).map(index.displayName)
                  // A parameter marked IMPLICIT in its SymbolInformation covers all three shapes
                  // the caller may have written: an explicit `implicit`/`using` arg at the call
                  // site, a `using` parameter clause, and a context bound (`[A: TC]`, which
                  // desugars to an implicit `(using TC[A])` parameter) — all surface here as the
                  // same underlying mechanism, an implicit parameter occurrence.
                  val relation =
                    if index.info(p).exists(tr.isImplicit) then "passed_as_implicit"
                    else "passed_as_arg"
                  Flow(relation, Some(p), at, Some(pName), coPars)
                case None => Flow("passed_as_arg", None, at)
      }

    def classify(sym: String): List[Flow] =
      index
        .occurrencesOf(sym)
        .iterator
        .collect { case (uri, occ) if occ.role == REFERENCE => (uri, occ) }
        .flatMap((uri, occ) => index.document(uri).flatMap(classifyRef(uri, _, occ)))
        .toList

    def terminalClass(flows: List[Flow]): String =
      val cs = flows.map:
        case Flow("returned_from", _, _, _, _)    => "function_result"
        case Flow("method_receiver", _, _, _, _)  => "method_receiver"
        case Flow("passed_as_arg", None, _, _, _) => "external_boundary"
        case _                                    => "discarded"
      List("function_result", "method_receiver", "external_boundary", "discarded")
        .find(cs.contains)
        .getOrElse("discarded")

    @annotation.tailrec
    def loop(
        queue: List[(String, Int, Option[String])],
        visited: Set[String],
        nodes: List[ValueFlowNode],
        edges: List[ValueFlowEdge],
        stopped: List[ValueFlowTerminal],
        truncated: List[ValueFlowTerminal]
    ): (
        List[ValueFlowNode],
        List[ValueFlowEdge],
        List[ValueFlowTerminal],
        List[ValueFlowTerminal]
    ) =
      queue match
        case Nil => (nodes.reverse, edges.reverse, stopped.reverse, truncated.reverse)
        case (sym, _, _) :: rest if visited(sym) =>
          loop(rest, visited, nodes, edges, stopped, truncated)
        case (sym, depth, inRelation) :: rest =>
          val visited2 = visited + sym
          val n = node(sym, depth)
          val nodes2 = n :: nodes
          if depth >= limit then
            loop(
              rest,
              visited2,
              nodes2,
              edges,
              stopped,
              ValueFlowTerminal(sym, "depth_limit", n.location) :: truncated
            )
          else
            val flows = classify(sym)
            val edgeFlows = flows.filter(_.to.isDefined)
            val realEdges =
              edgeFlows
                .flatMap(f =>
                  f.to.map(to =>
                    ValueFlowEdge(sym, to, f.relation, f.at, f.paramName, f.coParameters)
                  )
                )
                .distinct
            val targets = edgeFlows.flatMap(_.to).distinct
            val relationByTarget = edgeFlows.flatMap(f => f.to.map(_ -> f.relation)).toMap
            val (widenTargets, flowTargets) =
              if stopOnTypeWidening then targets.partition(widened(sym, _)) else (Nil, targets)
            val widenNodes = widenTargets.map(node(_, depth + 1))
            val widenTerms =
              widenTargets.map(t => ValueFlowTerminal(t, "type_widened", definitionLocation(t)))
            // A value consumed as an implicit argument that has no further in-project references
            // terminates at that implicit boundary, distinct from a plain discarded/external value.
            val symTerminal =
              if edgeFlows.nonEmpty then Nil
              else if inRelation.contains("passed_as_implicit") then
                List(ValueFlowTerminal(sym, "implicit_boundary", n.location))
              else List(ValueFlowTerminal(sym, terminalClass(flows), n.location))
            val enqueue =
              flowTargets
                .filterNot(visited2)
                .map(t => (t, depth + 1, relationByTarget.get(t)))
            loop(
              rest ++ enqueue,
              visited2,
              widenNodes.reverse ::: nodes2,
              realEdges.reverse ::: edges,
              widenTerms.reverse ::: symTerminal.reverse ::: stopped,
              truncated
            )

    val (nodes, edges, stopped, truncated) =
      loop(List((start, 0, None)), Set.empty, Nil, Nil, Nil, Nil)
    ValueFlowResult(
      node(start, 0),
      nodes.distinctBy(_.symbol),
      edges.distinct,
      stopped.distinctBy(t => (t.symbol, t.classification)),
      truncated.distinctBy(_.symbol)
    )

  /** Caller -> list of (callee, call-site) edges, attributing each method reference to the most
    * recent method definition in source order within its document.
    */
  private lazy val callGraph: Map[String, List[(String, Location)]] =
    val edges = index.documents.flatMap { doc =>
      val ordered = doc.occurrences.sortBy(o =>
        (o.range.map(_.startLine).getOrElse(0), o.range.map(_.startCharacter).getOrElse(0))
      )
      ordered
        .foldLeft((Option.empty[String], List.empty[(String, String, Location)])):
          case ((_, acc), occ)
              if occ.role == s.SymbolOccurrence.Role.DEFINITION && index.isMethod(occ.symbol) =>
            (Some(occ.symbol), acc)
          case ((Some(current), acc), occ) if index.isMethod(occ.symbol) && current != occ.symbol =>
            (Some(current), (current, occ.symbol, sq.location(doc.uri, occ.range)) :: acc)
          case (state, _) =>
            state
        ._2
        .reverse
    }
    edges.toList.groupMap(_._1)(e => (e._2, e._3))

  /** Callee -> list of (caller, call-site) edges: the reverse of `callGraph`. */
  private lazy val reverseCallGraph: Map[String, List[(String, Location)]] =
    callGraph.toList
      .flatMap { (caller, callees) =>
        callees.map { (callee, loc) => callee -> (caller, loc) }
      }
      .groupMap(_._1)(_._2)
