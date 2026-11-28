package com.github.mercurievv.scalasemantic.analysis

import com.github.mercurievv.scalasemantic.analysis.graph.StructureMetrics
import com.github.mercurievv.scalasemantic.analysis.render.TypeRenderer
import com.github.mercurievv.scalasemantic.analysis.symbols.SymbolQueries
import com.github.mercurievv.scalasemantic.analysis.source.SourceService
import com.github.mercurievv.scalasemantic.analysis.symbols.SymbolService
import com.github.mercurievv.scalasemantic.model.*
import com.github.mercurievv.scalasemantic.model.InputTypes.*
import stainless.annotation.pure

import java.net.URI
import scala.meta.internal.semanticdb as s

/** The semantic query engine: turns a [[SemanticIndex]] into the result models that back the MCP
  * tools.
  *
  * The index is the primary backend — disk SemanticDB from the last clean compile. An optional
  * presentation-compiler `pc` is the second backend: [[withBuffer]] regenerates one file's
  * SemanticDB in memory (error-tolerant, no compile needed) and overlays it, so the position-local
  * tools can answer about a buffer that has been edited since — or never — compiled.
  *
  * Everything it reads is its [[AnalysisContext]]; [[withBuffer]] / [[bufferOnly]] return a new
  * analyzer over a new context, so every query sees the buffer. The tools are grouped into
  * services: [[symbols]] ([[symbols.SymbolService]]) and [[source]] ([[source.SourceService]]);
  * type and signature rendering lives in [[render.TypeRenderer]], and the implicit-resolution
  * primitives in [[AnalyzerHelpers]]. The methods still here orchestrate them into tool results.
  */
final class Analyzer(val ctx: AnalysisContext):

  import ctx.index

  private val h = AnalyzerHelpers(index)

  private val tr = TypeRenderer(index)

  private val sq = SymbolQueries(index)

  /** Symbol lookup, usages, signatures, hierarchy, members and name resolution. */
  lazy val symbols: SymbolService = SymbolService(ctx)

  /** Outline, definition spans, source annotations and the typed-hole query. */
  lazy val source: SourceService = SourceService(ctx)

  /** True when no `*.semanticdb` file was found/loaded at all — SemanticDB likely isn't enabled or
    * the project hasn't been compiled yet, as opposed to a query simply matching nothing.
    */
  def isIndexEmpty: Boolean = index.documents.isEmpty

  /** True when the index holds a compiled document for `uri` — distinguishes "file not
    * compiled/indexed" from "compiled but nothing matched" without running the query.
    */
  def isDocumentIndexed(uri: DocumentUri): Boolean = index.document(uri.value).isDefined

  /** An analyzer whose index has `code` (the live contents of the file at `fileUri`) overlaid via
    * the presentation compiler, the overlaid document keyed by `docUri` so it replaces the matching
    * disk document. `fileUri` must point at a real on-disk path (the PC reads `code`, but needs a
    * resolvable file path); `docUri` is how the index addresses that file (relative to project
    * root). The returned analyzer answers every query against that fresher world; the
    * position-local tools ([[typeAtPosition]], [[methodSignature]]) benefit most, since they
    * describe a single file. Without a PC backend this is a no-op returning `this`.
    */
  def withBuffer(fileUri: URI, code: String, docUri: String): Analyzer =
    ctx.overlay(fileUri, code, docUri) match
      case Some(overlaid) => Analyzer(overlaid)
      case None           => this

  /** [[withBuffer]] keyed by the file's own uri (the simple single-file case). */
  def withBuffer(uri: URI, code: String): Analyzer =
    withBuffer(uri, code, uri.toString)

  /** PC-only: an analyzer over JUST the presentation compiler's regenerated document for `fileUri`
    * (keyed by `docUri`) — the disk index is NOT consulted or merged. For position/buffer-local
    * queries where the PC is authoritative for the file and the whole-project index adds nothing;
    * cheaper than [[withBuffer]], which recomputes the full index's derived state to overlay one
    * document. `None` when there is no PC backend (the caller falls back to the disk index).
    */
  def bufferOnly(fileUri: URI, code: String, docUri: String): Option[Analyzer] =
    ctx.bufferOnly(fileUri, code, docUri).map(Analyzer(_))

  // --- smart-code-duplications ----------------------------------------------

  def analyzeDuplications(
      root: java.nio.file.Path,
      minSize: PositiveInt,
      pathFilter: Option[String] = None
  ): DuplicationsResult =
    DuplicationAnalyzer.analyze(index, root, minSize.value, pathFilter)

  // --- structure / dependency metrics ---------------------------------------

  /** Multi-relational dependency metrics for the whole project: per in-project type, the coupling
    * (Ca/Ce/instability), layer, centrality and cycle membership across the
    * `extends`/`memberType`/`call`/`implicit` graphs and their combined overlay, plus a module
    * rollup, the module coupling surface, and the list of dependency cycles. Memoised — the whole
    * graph is built once per analyzer and shared by [[structure]] and [[metricsOf]].
    */
  def structure(): StructureResult = structureResult

  @pure
  def rankedStructureSymbols(
      dimension: StructureDimension,
      sort: StructureSort,
      limit: PositiveInt,
      pathFilter: Option[String] = None
  ): List[(SymbolStructure, DimensionMetrics)] =
    val keepModule = SymbolQueries.globMatcher(pathFilter.filter(_.nonEmpty))
    structureResult.symbols
      .filter(sym => keepModule(sym.module))
      .map(sym => sym -> selectedMetrics(sym, dimension))
      .sortBy((_, metrics) => -rankStructureMetrics(metrics, sort))
      .take(limit.value)
      .ensuring(res => res.size <= limit.value)

  private lazy val structureResult: StructureResult = StructureMetrics(index).result()

  private lazy val structureBySymbol: Map[String, SymbolStructure] =
    structureResult.symbols.iterator.map(sym => sym.symbol -> sym).toMap

  @pure
  private def selectedMetrics(
      symbol: SymbolStructure,
      dimension: StructureDimension
  ): DimensionMetrics =
    dimension match
      case StructureDimension.Combined => symbol.combined
      case other => symbol.perDimension.getOrElse(other.value, symbol.combined)

  @pure
  private def rankStructureMetrics(metrics: DimensionMetrics, sort: StructureSort): Double =
    sort match
      case StructureSort.Afferent    => metrics.afferent.toDouble
      case StructureSort.Efferent    => metrics.efferent.toDouble
      case StructureSort.Instability => metrics.instability
      case StructureSort.Layer       => metrics.layer.toDouble
      case StructureSort.Centrality  => metrics.centrality
      case StructureSort.SccSize     => metrics.sccSize.toDouble

  /** The structural metrics for one type symbol, if it is an in-project type node — for badging the
    * results of other tools (find_symbol, class_hierarchy) with its layer/centrality/cycle status.
    */
  @pure
  def metricsOf(symbol: String): Option[SymbolStructure] = structureBySymbol.get(symbol)

  // --- rename plan ----------------------------------------------------------

  /** The precise edits to rename `symbol` to `newName`: every compiler-resolved occurrence of its
    * name (definitions and references), as `{uri, range, old→new}`. Because the occurrences come
    * from SemanticDB, this never touches comments, strings, or unrelated same-named identifiers —
    * the over-match a textual rename suffers. The MCP server is read-only, so this returns a plan
    * for the caller to apply.
    */
  @pure
  def renamePlan(symbol: SemanticDbSymbol, newName: ScalaIdentifier): RenamePlan =
    val sym = symbol.value
    val name = newName.value
    val oldName = index.displayName(sym)
    // A case class's construction sites sit on the companion-object symbol and (on 2.13) on
    // `<init>`, not on the class symbol, so renaming the class alone would emit a plan that
    // compiles to nothing. Only the members that are *spelled* with the type's name are folded
    // in — `copy`/`apply`/accessors keep their own names and must not be rewritten.
    val renameTargets = sym :: sq
      .relatedProductSymbols(sym)
      .collect { case ("companion" | "constructors", related) => related }
    val edits = renameTargets
      .flatMap(index.occurrencesOf)
      .collect { case (uri, occ) =>
        val r = occ.range.getOrElse(s.Range.defaultInstance)
        RenameEdit(
          uri,
          Range(Position(r.startLine, r.startCharacter), Position(r.endLine, r.endCharacter)),
          oldName,
          name
        )
      }
      .distinct
      .toList
      .sortBy(e => (e.uri, e.range.start.line, e.range.start.character))
    RenamePlan(sym, oldName, name, edits.size, edits)
      .ensuring(res => res.editCount == res.edits.size)

  // --- batch rename plan ------------------------------------------------------

  /** Renames several symbols in one request by calling [[renamePlan]] once per entry, then
    * detecting literal edit-range overlaps between the resulting plans. Two edits conflict when
    * they share a `uri` and their `[start, end)` ranges overlap; every edit involved in a conflict
    * is excluded from `combinedEdits` (conflicting edits are reported, never silently merged).
    * Duplicate `symbol` entries in `renames` are not deduplicated — each produces its own plan and
    * (since its own edits trivially overlap with themselves) surfaces as a conflict, which is the
    * correct signal for the caller.
    *
    * Detecting two different symbols renamed to the same `newName` (a semantic collision at a
    * shared call site, not a range overlap) is out of scope — only literal edit-range overlaps are
    * checked.
    */
  def batchRenamePlan(renames: List[RenameRequest]): BatchRenamePlan =
    def unsafe[A](result: Either[String, A]): A = result.fold(sys.error, identity)
    val plans = renames.map(r =>
      renamePlan(unsafe(SemanticDbSymbol.from(r.symbol)), unsafe(ScalaIdentifier.from(r.newName)))
    )

    def overlaps(a: RenameEdit, b: RenameEdit): Boolean =
      a.uri == b.uri &&
        a.range.start.line <= b.range.end.line && b.range.start.line <= a.range.end.line &&
        (a.range.start.line != b.range.end.line || a.range.start.character < b.range.end.character) &&
        (b.range.start.line != a.range.end.line || b.range.start.character < a.range.end.character)

    val indexedEdits: List[(Int, RenameEdit)] =
      plans.zipWithIndex.flatMap((plan, idx) => plan.edits.map(idx -> _))

    val conflictPairs: List[(RenameEdit, RenameEdit)] =
      for
        List((idxA, editA), (idxB, editB)) <- indexedEdits.combinations(2).toList
        if idxA != idxB && overlaps(editA, editB)
      yield editA -> editB

    val conflicts = conflictPairs.map { case (editA, editB) =>
      RenameConflict(
        editA.uri,
        editB.uri,
        editA.range,
        editB.range,
        s"overlapping rename edits: '${editA.oldText}' -> '${editA.newText}' vs '${editB.oldText}' -> '${editB.newText}'"
      )
    }

    val conflictingEdits: Set[RenameEdit] =
      conflictPairs.flatMap((a, b) => List(a, b)).toSet

    val combinedEdits = plans
      .flatMap(_.edits)
      .distinct
      .filterNot(conflictingEdits.contains)
      .sortBy(e => (e.uri, e.range.start.line, e.range.start.character))

    BatchRenamePlan(plans, combinedEdits, conflicts)

  // --- move plan ------------------------------------------------------------

  /** The edits to move `symbol` to the package `newOwner`, keeping every call/usage resolving.
    *
    * Beyond relocating the definition, a move changes the symbol's fully-qualified name, so each
    * file that references it may need its import adjusted. Per referencing file (computed from its
    * own package, derived from SemanticDB — no text guessing of import lines):
    *   - already in `newOwner` → no import needed (omitted);
    *   - in the old package `fromOwner` → previously unqualified, now needs the new FQN imported;
    *   - elsewhere → swap the old FQN import for the new one.
    *
    * `references` carries every resolved use (so the caller sees calls/usages, not just the body).
    * `newOwner` is a package symbol (`com/foo/bar/`); the symbol's simple name is preserved.
    */
  @pure
  def movePlan(symbol: SemanticDbSymbol, newOwner: PackageSymbol): MovePlan =
    val sym = symbol.value
    val name = index.displayName(sym)
    val fromOwner = index.owner(sym)
    val toOwner = newOwner.value
    val fromFqn = sq.joinFqn(sq.packageDotted(fromOwner), name)
    val toFqn = sq.joinFqn(sq.packageDotted(toOwner), name)
    val occs = index.occurrencesOf(sym)
    val defLoc = occs.collectFirst:
      case (uri, occ) if occ.role == s.SymbolOccurrence.Role.DEFINITION =>
        sq.location(uri, occ.range)
    val defUri = defLoc.map(_.uri)
    val references = occs
      .collect:
        case (uri, occ) if occ.role == s.SymbolOccurrence.Role.REFERENCE =>
          sq.location(uri, occ.range)
      .distinct
      .toList
    // One import edit per referencing file, decided by that file's own package.
    val imports = references
      .map(_.uri)
      .distinct
      .filterNot(defUri.contains) // the definition's file moves with it
      .flatMap { uri =>
        val pkg = sq.documentPackage(uri)
        pkg match
          case p if p.contains(toOwner)   => None // already in the destination package
          case p if p.contains(fromOwner) => Some(MoveImport(uri, "", toFqn))
          case _                          => Some(MoveImport(uri, fromFqn, toFqn))
      }
    MovePlan(
      sym,
      name,
      sq.kindName(sym),
      fromOwner,
      toOwner,
      fromFqn,
      toFqn,
      defLoc,
      references,
      imports
    )

  // --- extract method plan --------------------------------------------------

  /** The plan to extract the `[start, end)` selection of `uri` into a new method `methodName`.
    *
    * Free-variable analysis over the selection's SemanticDB occurrences: a local the selection
    * READS but whose definition lies outside the selection becomes a parameter; a local the
    * selection DEFINES that is still referenced after the selection becomes part of the result.
    * This is exactly the analysis a correct extract-method needs, and it is grounded in the
    * compiler's resolved symbols and types — not text heuristics. `None` if the uri is not indexed.
    */
  def extractMethodPlan(
      uri: DocumentUri,
      range: SourceRange,
      methodName: ScalaIdentifier
  ): Option[ExtractMethodPlan] =
    val docUri = uri.value
    val name = methodName.value
    index.document(docUri).map { doc =>
      val locals = TypeRenderer.localsOf(index, doc)
      val sq = SymbolQueries(index, locals)
      val tr = TypeRenderer(index, locals)
      def inSelection(r: s.Range): Boolean =
        range.contains(r.startLine, r.startCharacter, r.endLine, r.endCharacter)
      def afterSelection(r: s.Range): Boolean =
        range.startsAtOrAfterEnd(r.startLine, r.startCharacter)

      val occ = doc.occurrences
      // Definition occurrences of each local, used to decide inside/outside the selection.
      val defInside = occ.iterator
        .filter(o => o.role == s.SymbolOccurrence.Role.DEFINITION && o.range.exists(inSelection))
        .map(_.symbol)
        .filter(index.isLocal)
        .toSet

      // Parameters: locals READ in the selection whose definition is NOT inside it (free vars),
      // ordered by first read position, de-duplicated.
      val params = occ.iterator
        .filter(o => o.role == s.SymbolOccurrence.Role.REFERENCE && o.range.exists(inSelection))
        .filter(o => index.isLocal(o.symbol) && !defInside.contains(o.symbol))
        .toList
        .sortBy(o => o.range.map(r => (r.startLine, r.startCharacter)).getOrElse((0, 0)))
        .map(_.symbol)
        .distinct
        .map(sym => ExtractBinding(sq.localName(sym), tr.localTypeText(sym)))

      // Returns: locals DEFINED inside the selection that are still READ after it.
      val readAfter = occ.iterator
        .filter(o => o.role == s.SymbolOccurrence.Role.REFERENCE && o.range.exists(afterSelection))
        .map(_.symbol)
        .toSet
      val returns = occ.iterator
        .filter(o => o.role == s.SymbolOccurrence.Role.DEFINITION && o.range.exists(inSelection))
        .filter(o => index.isLocal(o.symbol) && readAfter.contains(o.symbol))
        .toList
        .sortBy(o => o.range.map(r => (r.startLine, r.startCharacter)).getOrElse((0, 0)))
        .map(_.symbol)
        .distinct
        .map(sym => ExtractBinding(sq.localName(sym), tr.localTypeText(sym)))

      // The method the selection sits in: nearest preceding method definition in the file.
      val enclosing = occ
        .filter(o => o.role == s.SymbolOccurrence.Role.DEFINITION && index.isMethod(o.symbol))
        .filter(o => o.range.exists(r => range.start.atOrAfter(r.startLine, r.startCharacter)))
        .maxByOption(o => o.range.map(r => (r.startLine, r.startCharacter)).getOrElse((0, 0)))
        .map(o => sq.symbolRef(o.symbol))

      val returnType = returns match
        case Nil      => "Unit"
        case b :: Nil => b.tpe
        case many     => many.map(_.tpe).mkString("(", ", ", ")")
      val paramText = params.map(p => s"${p.name}: ${p.tpe}").mkString(", ")
      val signature = s"def $name($paramText): $returnType"
      val args = params.map(_.name).mkString(", ")
      val call = returns match
        case Nil      => s"$name($args)"
        case b :: Nil => s"val ${b.name} = $name($args)"
        case many     => s"val (${many.map(_.name).mkString(", ")}) = $name($args)"

      val resultRange = Range(
        Position(range.startLine, range.startCharacter),
        Position(range.endLine, range.endCharacter)
      )
      ExtractMethodPlan(
        docUri,
        resultRange,
        name,
        enclosing,
        params,
        returns,
        returnType,
        signature,
        call
      )
    }

  // --- resolve-implicits ----------------------------------------------------

  /** Implicit/given instances in the index that produce the given type (by symbol). For a `given`
    * object this is a parent it extends; for a `given def` it is the (possibly synthetic) return
    * type's parent. `chosen` is set only when exactly one candidate exists.
    */
  @pure
  def resolveImplicits(typeSymbol: TypeSymbol): ImplicitResolution =
    val sym = typeSymbol.value
    val candidates = h.implicitsProducing(sym).map { si =>
      ImplicitCandidate(
        sq.symbolRef(si.symbol),
        tr.renderType(h.producedType(si)),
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
            val produced = h.implicitsProducing(tpe)
            val newSteps = produced.map { si =>
              val deps = h.implicitDependencyHeads(si)
              ImplicitChainStep(sq.symbolRef(si.symbol), tr.renderType(h.producedType(si)), deps)
            }
            val nextTypes = produced.flatMap(h.implicitDependencyHeads)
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
          h.implicitsProducing(head).flatMap { si =>
            val produced = parseType(tr.renderType(h.producedType(si)))
            unify(produced, target, tr.typeParameterNames(si), Map.empty).map(si -> _)
          }
        }
        val renderedCandidates = candidates.map { (si, _) =>
          ImplicitCandidate(
            sq.symbolRef(si.symbol),
            tr.renderType(h.producedType(si)),
            fromExplicitImport = false
          )
        }
        val chosen = candidates match
          case (si, bindings) :: Nil =>
            val children = h.implicitDependencyTypes(si).map { dep =>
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
