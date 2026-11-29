package com.github.mercurievv.scalasemantic.analysis.plans

import com.github.mercurievv.scalasemantic.analysis.AnalysisContext
import com.github.mercurievv.scalasemantic.analysis.render.TypeRenderer
import com.github.mercurievv.scalasemantic.analysis.symbols.SymbolQueries
import com.github.mercurievv.scalasemantic.model.*
import com.github.mercurievv.scalasemantic.model.InputTypes.*
import stainless.annotation.pure

import scala.meta.internal.semanticdb as s

/** The refactoring plans: rename (single and batched), move to another package and extract method.
  * Each is computed from compiler-resolved occurrences in the index and returned as edits for the
  * caller to apply — the server never writes. Everything it reads is its [[AnalysisContext]], so a
  * rebuilt or buffer-overlaid context yields fresh plans. Symbol lookups come from
  * [[SymbolQueries]], local type text from [[TypeRenderer]].
  */
final class PlanService(val ctx: AnalysisContext):

  import ctx.index

  private val sq = SymbolQueries(index)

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
    *
    * Every entry is validated before any plan is made. `Left` carries why the first entry (in
    * request order) with an invalid `symbol` or `newName` was rejected; no plan is made then.
    */
  def batchRenamePlan(renames: List[RenameRequest]): Either[String, BatchRenamePlan] =
    renames
      .foldRight[Either[String, List[(SemanticDbSymbol, ScalaIdentifier)]]](Right(Nil)) {
        (r, rest) =>
          for
            symbol <- SemanticDbSymbol.from(r.symbol)
            newName <- ScalaIdentifier.from(r.newName)
            valid <- rest
          yield (symbol, newName) :: valid
      }
      .map(valid => combine(valid.map((symbol, newName) => renamePlan(symbol, newName))))

  /** One batch's plans combined: all their edits, less every edit overlapping another plan's. */
  private def combine(plans: List[RenamePlan]): BatchRenamePlan =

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
      val localSq = SymbolQueries(index, locals)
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
        .map(sym => ExtractBinding(localSq.localName(sym), tr.localTypeText(sym)))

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
        .map(sym => ExtractBinding(localSq.localName(sym), tr.localTypeText(sym)))

      // The method the selection sits in: nearest preceding method definition in the file.
      val enclosing = occ
        .filter(o => o.role == s.SymbolOccurrence.Role.DEFINITION && index.isMethod(o.symbol))
        .filter(o => o.range.exists(r => range.start.atOrAfter(r.startLine, r.startCharacter)))
        .maxByOption(o => o.range.map(r => (r.startLine, r.startCharacter)).getOrElse((0, 0)))
        .map(o => localSq.symbolRef(o.symbol))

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
