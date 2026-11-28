package com.github.mercurievv.scalasemantic.analysis.symbols

import com.github.mercurievv.scalasemantic.analysis.AnalysisContext
import com.github.mercurievv.scalasemantic.analysis.NameTokens
import com.github.mercurievv.scalasemantic.analysis.render.TypeRenderer
import com.github.mercurievv.scalasemantic.model.*
import com.github.mercurievv.scalasemantic.model.InputTypes.*
import stainless.annotation.pure

import java.net.URI
import scala.meta.internal.semanticdb as s

/** The symbol tools: find a symbol by name, its usages, signature, hierarchy, overloads and
  * members, the symbol at a position, and the resolution of every name in a buffer. Everything it
  * reads is its [[AnalysisContext]]; the stateless lookups it composes live in [[SymbolQueries]]
  * and rendering in [[TypeRenderer]].
  */
final class SymbolService(val ctx: AnalysisContext):

  import ctx.index

  private val sq = SymbolQueries(index)
  private val tr = TypeRenderer(index)

  /** True when the index holds a `SymbolInformation` for `symbol` (any kind) — for callers that
    * need to tell "wrong kind of symbol" apart from "no such symbol at all".
    */
  def hasSymbol(symbol: String): Boolean = index.info(symbol).isDefined

  // --- find-symbol ----------------------------------------------------------

  /** Find global symbols whose display name matches `query` (case-insensitive), ranked exact >
    * prefix > substring. This bridges a plain name (e.g. "Animal") to the SemanticDB symbol string
    * the other tools require — without it, callers cannot discover symbols at all. Parameters, type
    * parameters, self-params and constructors are excluded as they are never query targets.
    */
  def findSymbol(
      query: String,
      limit: PositiveInt = PositiveInt.DefaultLimit,
      exact: Boolean = false,
      kind: Option[String] = None,
      pathFilter: Option[String] = None
  ): List[SymbolRef] =
    val q = query.toLowerCase
    val wantedKind = kind.map(_.toUpperCase)
    val keepPath = sq.bySymbolPath(pathFilter)
    index.symbols.values.iterator
      .filter(si => index.isGlobal(si.symbol))
      .filter(si => !findSymbolExcludedKinds.contains(si.kind))
      .filter(si => si.displayName.nonEmpty && si.displayName != "<init>")
      .filter { si =>
        val n = si.displayName.toLowerCase
        if exact then n == q else n.contains(q)
      }
      .filter(si => wantedKind.forall(k => si.kind.toString.toUpperCase == k))
      .filter(si => keepPath(si.symbol))
      .toList
      .sortBy { si =>
        val n = si.displayName.toLowerCase
        val rank = if n == q then 0 else if n.startsWith(q) then 1 else 2
        (rank, si.displayName.length, si.symbol)
      }
      .take(limit.value)
      .map(si => sq.symbolRef(si.symbol))

  private val findSymbolExcludedKinds: Set[s.SymbolInformation.Kind] = Set(
    s.SymbolInformation.Kind.PARAMETER,
    s.SymbolInformation.Kind.TYPE_PARAMETER,
    s.SymbolInformation.Kind.SELF_PARAMETER
  )

  // --- find-usages ----------------------------------------------------------

  /** Every occurrence of `symbol` across all indexed documents, split into definitions and
    * references. This is inherently cross-file: occurrences are scanned over the whole index.
    *
    * `pathFilter`, when given, keeps only occurrences whose document uri matches the glob (`*` =
    * any chars, unanchored substring match) — e.g. "core" + star, or star + "compat" + star.
    * `referenceCount` reflects the filtered set.
    */
  def findUsages(
      symbol: SemanticDbSymbol,
      pathFilter: Option[String] = None,
      relatedKinds: Option[Set[String]] = None
  ): UsagesResult =
    val sym = symbol.value
    val keep = SymbolQueries.globMatcher(pathFilter)
    val located = index
      .occurrencesOf(sym)
      .collect:
        case (uri, occ) if keep(uri) =>
          occ.role -> sq.location(uri, occ.range)
    val defs =
      located.collect { case (s.SymbolOccurrence.Role.DEFINITION, loc) => loc }.distinct.toList
    val refs =
      located.collect { case (s.SymbolOccurrence.Role.REFERENCE, loc) => loc }.distinct.toList
    UsagesResult(
      sym,
      index.displayName(sym),
      defs,
      refs,
      related = relatedUsages(sym, keep, relatedKinds)
    )

  /** Usages of the members generated for a product record, grouped by how each relates to the
    * queried symbol. Empty for anything that is not case-like, which keeps every non-record result
    * byte-identical to what it was before related expansion existed.
    *
    * On by default because the alternative is worse: `find_usages` on a case class otherwise
    * returns only type references and silently omits every construction site, which reads as a
    * complete, compiler-backed answer.
    */
  private def relatedUsages(
      sym: String,
      keep: String => Boolean,
      relatedKinds: Option[Set[String]]
  ): List[RelatedUsageGroup] =
    val want: String => Boolean = kind => relatedKinds.forall(_.contains(kind))
    sq.relatedProductSymbols(sym)
      .filter((kind, _) => want(kind))
      .flatMap { (kind, related) =>
        val locs = index
          .occurrencesOf(related)
          .collect { case (uri, occ) if keep(uri) => sq.location(uri, occ.range) }
          .distinct
          .toList
        Option.when(locs.nonEmpty)(RelatedUsageGroup(kind, related, locs))
      }

  // --- method-signature -----------------------------------------------------

  /** Full method signature including type parameters and (implicit) parameter lists. */
  def methodSignature(symbol: MethodSymbol): Option[MethodSignature] =
    methodSignatureOf(symbol.value)

  /** Full signature of a term that is a `def`, `val` or `var` — the union `method_signature`
    * accepts, since a caller pointing at an identifier with a symbol often does not know (or care)
    * which keyword declared it. A method renders exactly as [[methodSignature]]; a value renders
    * its resolved type as `val <name>: <T>` (or `var` / `lazy val`, from the symbol's property
    * flags) with empty type-parameter/parameter lists, so the result's wire shape matches a
    * method's.
    */
  def methodOrTermSignature(symbol: MethodOrTermSymbol): Option[MethodSignature] =
    methodSignatureOf(symbol.value)

  private[analysis] def methodSignatureOf(sym: String): Option[MethodSignature] =
    index.info(sym).flatMap { info =>
      val name = index.displayName(sym)
      info.signature match
        case m: s.MethodSignature =>
          val tparams = tr.scopeInfos(m.typeParameters).map(_.displayName).toList
          val plists = m.parameterLists.map { scope =>
            val params = tr
              .scopeInfos(Some(scope))
              .map { p =>
                Parameter(p.displayName, tr.renderType(tr.valueType(p)), tr.isImplicit(p))
              }
              .toList
            ParameterList(params, params.nonEmpty && params.forall(_.isImplicit))
          }.toList
          val ret = tr.renderType(m.returnType)
          Some(
            MethodSignature(
              sym,
              name,
              tparams,
              plists,
              ret,
              tr.renderMethod(name, tparams, plists, ret)
            )
          )
        case v: s.ValueSignature =>
          val props = info.properties
          val keyword =
            if (props & s.SymbolInformation.Property.VAR.value) != 0 then "var"
            else if (props & s.SymbolInformation.Property.LAZY.value) != 0 then "lazy val"
            else "val"
          val tpe = tr.renderType(v.tpe)
          Some(MethodSignature(sym, name, Nil, Nil, tpe, s"$keyword $name: $tpe"))
        case _ => None
    }

  // --- class-hierarchy ------------------------------------------------------

  /** Parents, transitive linearization, and known subtypes (the latter is something Metals cannot
    * answer directly — it requires scanning every type in the index).
    *
    * `pathFilter`, when given, keeps only related types whose own definition uri matches the glob
    * (`*` = any chars, substring match) — scoping each list (parents, linearization, subtypes) to a
    * subdirectory.
    */
  def classHierarchy(
      symbol: TypeSymbol,
      pathFilter: Option[String] = None
  ): Option[ClassHierarchy] =
    val sym = symbol.value
    val keep = sq.bySymbolPath(pathFilter)
    index.info(sym).map(_.signature).collect { case c: s.ClassSignature =>
      val parents = c.parents.flatMap(sq.parentSymbol).filter(keep).map(sq.symbolRef).toList
      ClassHierarchy(
        sym,
        index.displayName(sym),
        parents,
        sq.linearize(sym).filter(keep).map(sq.symbolRef),
        sq.knownSubtypes(sym).filter(keep).map(sq.symbolRef)
      )
    }

  // --- find-overloads -------------------------------------------------------

  /** All methods sharing the owner and simple name of `symbol` (overloads differ only by the `(+N)`
    * disambiguator in their symbol string), plus same-named methods declared in the owner's
    * ancestor types (walked via [[SymbolQueries.linearize]]) so the caller also sees inherited
    * overloads. Works given any one of the overloads.
    */
  def findOverloads(symbol: MethodSymbol): OverloadsResult =
    val sym = symbol.value
    val name = index.displayName(sym)
    val own = index.owner(sym)
    val overloads = index.symbols.values
      .collect:
        case si
            if index
              .isMethod(si.symbol) && index.owner(si.symbol) == own && si.displayName == name =>
          si.symbol
      .toList
      .sorted
      .flatMap(methodSignatureOf)
    val inheritedOverloads = sq
      .linearize(own)
      .flatMap { ancestor =>
        sq.declarationSymbols(ancestor)
          .filter(m => index.isMethod(m) && index.displayName(m) == name)
          .sorted
          .flatMap(methodSignatureOf)
          .map(ms => ms.copy(rendered = s"${ms.rendered}  (from ${index.displayName(ancestor)})"))
      }
    OverloadsResult(name, overloads, inheritedOverloads)

  // --- trait-vs-local members -----------------------------------------------

  /** Members declared directly on a class/trait versus those inherited from its linearization. An
    * inherited member that is re-declared locally (overridden) is reported only as declared.
    *
    * `pathFilter`, when given, keeps only members whose own definition uri matches the glob (`*` =
    * any chars, substring match) — e.g. to drop members inherited from types outside a module.
    */
  def members(symbol: TypeSymbol, pathFilter: Option[String] = None): Option[MembersResult] =
    val sym = symbol.value
    val keep = sq.bySymbolPath(pathFilter)
    index.info(sym).map(_.signature).collect { case _: s.ClassSignature =>
      val declared = sq.declarationSymbols(sym).filter(keep).map(sq.memberInfo(_, sym))
      val declaredNames = declared.map(_.displayName).toSet
      val inherited = sq
        .linearize(sym)
        .flatMap(parent => sq.declarationSymbols(parent).map(sq.memberInfo(_, parent)))
        .filterNot(m => declaredNames.contains(m.displayName))
        .filter(m => keep(m.symbol))
        .distinctBy(_.displayName)
      MembersResult(sym, index.displayName(sym), declared, inherited)
    }

  // --- type-at-position -----------------------------------------------------

  /** The most specific symbol whose occurrence range covers the given 0-based position. */
  @pure
  def typeAtPosition(uri: DocumentUri, position: SourcePosition): Option[TypeAtPosition] =
    val docUri = uri.value
    index
      .document(docUri)
      .toSeq
      .flatMap(_.occurrences)
      .filter(occ =>
        occ.range.exists(sq.rangeContains(_, position.lineValue, position.characterValue))
      )
      .minByOption(occ => occ.range.map(sq.rangeSpan).getOrElse(Long.MaxValue))
      .map { occ =>
        TypeAtPosition(
          sq.location(docUri, occ.range),
          occ.symbol,
          index.displayName(occ.symbol),
          tr.typeString(occ.symbol)
        )
      }
      .ensuring(res => res.forall(_.location.uri == uri.value))

  // --- resolve-references ---------------------------------------------------

  /** Every name the given `ranges` of `code` mention (0-based, end exclusive; empty = whole file),
    * each resolved against the presentation compiler's regenerated view of the buffer and this
    * index (spec 2026-09-24-diff-scoped-verification-design §1). Two sources are joined: scalameta
    * gives EVERY name token, the PC gives an occurrence per name it RESOLVED — so a token with no
    * occurrence over it is exactly a name the compiler could not resolve, which neither source can
    * say on its own. `None` when there is no PC backend for `docUri`.
    *
    * CASCADES: one mistake can unresolve more than one name, because the compiler stops emitting
    * occurrences for the sub-trees it could not type. `f(param = 1, nope = 2)` reports `param`
    * beside `nope`, and `List(1).mapp(_ + 1)` reports the `+` inside the lambda beside `mapp`. A
    * caller counting hallucinations must therefore treat the rows of one expression as ONE finding,
    * not as several — the row set is evidence about a position, not a tally.
    */
  def resolveReferences(
      fileUri: URI,
      code: String,
      docUri: String,
      ranges: Seq[(Int, Int)]
  ): Option[FileReferences] =
    ctx.bufferOnly(fileUri, code, docUri).map(b => SymbolQueries(b.index)).map { buffer =>
      NameTokens.in(code, ranges) match
        case None =>
          FileReferences(docUri, Nil, 0, Some("the file does not parse"))
        case Some(tokens) =>
          val occurrences = buffer.documentOccurrences(docUri)
          val bufferSymbols = buffer.documentSymbols(docUri)
          // Merged (not rebuilt) per call, and lazily: the index half is computed once per
          // service, and the merge is only worth paying for when some name failed to resolve.
          lazy val candidates = suggestionCandidates(occurrences)
          val rows = tokens.map { t =>
            // Smallest covering occurrence, exactly as [[typeAtPosition]] picks one: an enclosing
            // occurrence (a select's qualifier, a synthetic apply) must never stand in for the name.
            val covering = occurrences
              .filter(occ => occ.range.exists(r => sq.rangeContains(r, t.line, t.character)))
              .minByOption(occ => occ.range.map(sq.rangeSpan).getOrElse(Long.MaxValue))
              .filter(_.symbol.nonEmpty)
            // A local (a parameter, a local val) resolves but has no global symbol; it is not
            // a hallucination and must not be reported as one.
            val (resolved, symbol, origin) = covering match
              case Some(occ) if index.isLocal(occ.symbol) =>
                (true, Some(occ.symbol), Some("project"))
              case Some(occ) =>
                (true, Some(occ.symbol), Some(sq.originOf(occ.symbol, bufferSymbols)))
              case None => (false, None, None)
            val suggestions =
              if resolved then Nil else SymbolQueries.suggestionsFor(t.name, candidates)
            Reference(
              t.line,
              t.character,
              t.name,
              t.kind,
              t.role,
              resolved,
              symbol,
              origin,
              suggestions
            )
          }
          // The bound NEVER drops an unresolved row: those are the only rows a caller acts on, and
          // dropping one in source order (the previous behaviour) silently hides a hallucination
          // behind 200 resolved names — two 40-line ranges over a real file already reach the cap.
          // Unresolved rows are kept whatever their number; resolved ones fill what is left, in
          // source order, and `omitted` counts only resolved rows that did not fit.
          val unresolvedCount = rows.count(!_.resolved)
          val resolvedBudget = math.max(0, SymbolService.MaxReferences - unresolvedCount)
          val keptResolved = rows.iterator.zipWithIndex
            .filter(_._1.resolved)
            .take(resolvedBudget)
            .map(_._2)
            .toSet
          val kept = rows.zipWithIndex.collect {
            case (row, i) if !row.resolved || keptResolved.contains(i) => row
          }
          FileReferences(docUri, kept, math.max(0, rows.size - kept.size), None)
    }

  /** Every global symbol of THIS index that a near-miss may be drawn from, paired with its display
    * name and that name's [[SymbolQueries.charMask]], bucketed by the name's length. All three are
    * the fix for a per-name cost: the display name and the mask are resolved ONCE here instead of
    * once per candidate per unresolved name, the buckets mean a name of length n only ever visits
    * candidates of length n±2 (any greater difference already exceeds the edit bound), and the mask
    * rejects most of what survives that without running the DP. Computed once per service, so a
    * caller sweeping a batch of files pays for it once, not once per file.
    */
  private lazy val indexCandidates: Map[Int, Vector[SymbolQueries.Candidate]] =
    sq.candidatesOf(index.symbols.keysIterator)

  /** [[indexCandidates]] plus every global symbol the buffer document MENTIONS. The second half is
    * what makes a typo of a member the buffer already uses correctly elsewhere (`label.trim` above,
    * `label.trimm` here) suggestible at all — `java/lang/String#trim().` is defined by no project
    * document, so the index alone would never offer it.
    */
  private def suggestionCandidates(
      occurrences: Seq[s.SymbolOccurrence]
  ): Map[Int, Vector[SymbolQueries.Candidate]] =
    sq.candidatesOf(occurrences.iterator.map(_.symbol)).foldLeft(indexCandidates) {
      case (acc, (length, extra)) =>
        acc.updated(length, (acc.getOrElse(length, Vector.empty) ++ extra).distinct)
    }

object SymbolService:

  /** The output bound on [[SymbolService.resolveReferences]]: a whole-file answer over a large file
    * would otherwise be unbounded. Rows past it are counted in `omitted`, never silently dropped.
    */
  private[analysis] val MaxReferences: Int = 200
