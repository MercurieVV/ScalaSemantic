package com.github.mercurievv.scalasemantic.analysis

import com.github.mercurievv.scalasemantic.analysis.callgraph.CallGraphService
import com.github.mercurievv.scalasemantic.analysis.graph.StructureMetrics
import com.github.mercurievv.scalasemantic.analysis.implicits.ImplicitService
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
  * services: [[symbols]] ([[symbols.SymbolService]]), [[source]] ([[source.SourceService]]),
  * [[implicits]] ([[implicits.ImplicitService]]) and [[callGraph]]
  * ([[callgraph.CallGraphService]]); type and signature rendering lives in [[render.TypeRenderer]].
  * The methods still here orchestrate them into tool results.
  */
final class Analyzer(val ctx: AnalysisContext):

  import ctx.index

  private val sq = SymbolQueries(index)

  /** Symbol lookup, usages, signatures, hierarchy, members and name resolution. */
  lazy val symbols: SymbolService = SymbolService(ctx)

  /** Outline, definition spans, source annotations and the typed-hole query. */
  lazy val source: SourceService = SourceService(ctx)

  /** Given/implicit resolution: producers of a type, the implicit chain and the resolution tree. */
  lazy val implicits: ImplicitService = ImplicitService(ctx)

  /** Call path, call hierarchy and value flow over the caller -> callee graph. */
  lazy val callGraph: CallGraphService = CallGraphService(ctx)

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
