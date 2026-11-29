package com.github.mercurievv.scalasemantic.analysis.symbols

import com.github.mercurievv.scalasemantic.analysis.PureKernels
import com.github.mercurievv.scalasemantic.analysis.render.TypeRenderer
import com.github.mercurievv.scalasemantic.model.*
import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex
import stainless.annotation.pure

import scala.meta.internal.semanticdb as s

/** Stateless symbol queries over a [[SemanticIndex]]: package and FQN arithmetic, path predicates,
  * class-hierarchy walks, product-record (case class) members, range geometry, and the
  * `Location`/`SymbolRef` projections every tool result is built from. Like [[TypeRenderer]] it
  * reads only the index plus the `locals` of the one document being queried, whose symbol lookups
  * it shares rather than re-implementing.
  */
private[analysis] final class SymbolQueries(
    index: SemanticIndex,
    locals: Map[String, s.SymbolInformation] = Map.empty
):

  private val tr = TypeRenderer(index, locals)

  // --- packages and names -------------------------------------------------

  /** A package symbol (`com/foo/bar/`) as a dotted name (`com.foo.bar`); empty for the root.
    *
    * Stainless: `@pure` — no side effects, result depends only on the input string. The standalone
    * tool can verify purity of the `stripSuffix`/`replace` pipeline.
    */
  @pure
  def packageDotted(pkgSymbol: String): String =
    pkgSymbol.stripSuffix("/").replace('/', '.')

  /** Dotted FQN of a type symbol: `scala/collection/immutable/List#` ->
    * `scala.collection.immutable.List`.
    */
  @pure
  def typeSymbolFqn(sym: String): String =
    if sym == "scala/package.List#" then "scala.collection.immutable.List"
    else sym.stripSuffix("#").replace('/', '.').replace('#', '.')

  /** Joins a package prefix and a simple name with a `.` separator, or returns the name alone when
    * the package is empty (top-level declaration).
    *
    * Stainless contract:
    *   - Precondition: `name` must not be empty (a valid identifier).
    *   - `@pure` — deterministic, no heap effects.
    */
  @pure
  def joinFqn(pkg: String, name: String): String =
    require(name.nonEmpty)
    if pkg.isEmpty then name else s"$pkg.$name"

  /** The package a document belongs to: the owner of its first top-level global definition. `None`
    * if the document is not indexed or declares nothing top-level.
    */
  def documentPackage(uri: String): Option[String] =
    index.document(uri).flatMap { doc =>
      doc.occurrences.iterator
        .filter(_.role == s.SymbolOccurrence.Role.DEFINITION)
        .map(_.symbol)
        .filter(index.isGlobal)
        .map(index.owner)
        .find(index.isPackage)
    }

  /** A local symbol's display name (locals carry no descriptor, so fall back to the index). */
  def localName(symbol: String): String =
    tr.symbolInfo(symbol).map(_.displayName).filter(_.nonEmpty).getOrElse(symbol)

  // --- path predicates ----------------------------------------------------

  /** A symbol-level predicate: keep a symbol when its definition uri matches the glob. A symbol
    * with no definition occurrence in the index (e.g. external types) is dropped only when a filter
    * is given. `None` keeps everything.
    */
  def bySymbolPath(pattern: Option[String]): String => Boolean =
    pattern match
      case None    => _ => true
      case Some(_) =>
        val keepUri = SymbolQueries.globMatcher(pattern)
        sym => definitionUri(sym).exists(keepUri)

  /** The document uri of a symbol's definition occurrence, if the index has one. */
  def definitionUri(symbol: String): Option[String] =
    index
      .occurrencesOf(symbol)
      .collectFirst:
        case (uri, occ) if occ.role == s.SymbolOccurrence.Role.DEFINITION => uri

  // --- class hierarchy ------------------------------------------------------

  /** Direct parent symbols declared by a type's `ClassSignature` (empty for non-classes). */
  def directParents(info: s.SymbolInformation): List[String] =
    info.signature match
      case c: s.ClassSignature => c.parents.flatMap(parentSymbol).toList
      case _                   => Nil

  /** Depth-first transitive parents (excluding `symbol` itself), de-duplicated by first sight. */
  def linearize(symbol: String): List[String] =
    def parentsOf(sym: String): List[String] = tr.symbolInfo(sym).map(directParents).getOrElse(Nil)
    @annotation.tailrec
    def loop(queue: List[String], seen: Set[String], acc: List[String]): List[String] =
      queue match
        case Nil          => acc.reverse
        case head :: tail =>
          if seen.contains(head) then loop(tail, seen, acc)
          else loop(parentsOf(head) ::: tail, seen + head, head :: acc)
    loop(parentsOf(symbol), Set.empty, Nil)

  /** All indexed classes/traits that declare `symbol` among their direct parents. */
  def knownSubtypes(symbol: String): List[String] =
    index.symbols.values
      .collect:
        case si if directParents(si).contains(symbol) => si.symbol
      .toList
      .sorted

  // --- shared helpers -------------------------------------------------------

  /** Member symbols declared in a type's `ClassSignature.declarations` scope. */
  def declarationSymbols(symbol: String): List[String] =
    tr.symbolInfo(symbol)
      .flatMap(_.signature match
        case c: s.ClassSignature => Some(tr.scopeInfos(c.declarations).map(_.symbol).toList)
        case _                   => None)
      .getOrElse(Nil)

  // --- product records (case classes) -----------------------------------------

  /** The class half of a type/companion pair: `p/Foo#` for both `p/Foo#` and `p/Foo.`. `None` when
    * the derived symbol is unknown to the index, so we never fabricate a symbol that this
    * compiler/version did not emit.
    */
  def classSymbolOf(symbol: String): Option[String] =
    if symbol.endsWith("#") then Some(symbol).filter(known)
    else if symbol.endsWith(".") then Some(symbol.dropRight(1) + "#").filter(known)
    else None

  /** The companion-object term symbol `p/Foo.` for a class symbol `p/Foo#`, when the index knows
    * it.
    *
    * This is the one that matters: in the SemanticDB emitted by Scala 3, a `Foo(...)` construction
    * site resolves to the companion **object** symbol, not to `Foo.apply().` and not to
    * ``Foo#`<init>`().`` — both of which are frequently absent from the index entirely.
    */
  def companionObjectOf(classSymbol: String): Option[String] =
    Option.when(classSymbol.endsWith("#"))(classSymbol.dropRight(1) + ".").filter(known)

  /** True for a case class / case object / enum case — anything carrying SemanticDB's `CASE`
    * property, i.e. the types whose construction and `copy` sites live on generated members.
    */
  def isCaseLike(symbol: String): Boolean =
    classSymbolOf(symbol).exists { cls =>
      tr.symbolInfo(cls)
        .exists(si => (si.properties & s.SymbolInformation.Property.CASE.value) != 0)
    }

  /** Symbols generated for a product record, each labelled by how it relates to the class, in a
    * stable order. Every symbol is index-verified: nothing here is string-built and returned
    * unchecked, because Scala 2.13 and Scala 3 disagree about which of these members exist.
    */
  def relatedProductSymbols(symbol: String): List[(String, String)] =
    classSymbolOf(symbol).filter(_ => isCaseLike(symbol)).toList.flatMap { cls =>
      val decls = declarationSymbols(cls)
      val companion = companionObjectOf(cls)
      val constructors = decls.filter(named("<init>"))
      val paramNames = constructorParamNames(constructors)
      val related =
        companion.map("companion" -> _).toList
          ++ constructors.map("constructors" -> _)
          ++ decls.filter(named("copy")).map("copy" -> _)
          ++ decls.filter(s => paramNames.contains(tr.nameOf(s))).map("accessors" -> _)
          ++ companion.toList.flatMap(declarationSymbols).collect {
            case s if named("apply")(s)   => "apply" -> s
            case s if named("unapply")(s) => "unapply" -> s
          }
      related.filterNot(_._2 == symbol).distinct
    }

  /** Display names of the primary constructor's first parameter list — the case-class fields whose
    * accessors we surface. Empty when no constructor is indexed.
    */
  private def constructorParamNames(constructors: List[String]): Set[String] =
    constructors
      .flatMap(tr.symbolInfo)
      .collect { case si =>
        si.signature match
          case m: s.MethodSignature =>
            m.parameterLists.headOption.toList.flatMap(sc =>
              tr.scopeInfos(Some(sc)).map(_.displayName)
            )
          case _ => Nil
      }
      .flatten
      .toSet

  private def named(name: String)(symbol: String): Boolean = tr.nameOf(symbol) == name

  private def known(symbol: String): Boolean =
    tr.symbolInfo(symbol).isDefined || index.occurrencesOf(symbol).nonEmpty

  def memberInfo(member: String, declaredIn: String): MemberInfo =
    MemberInfo(member, tr.nameOf(member), kindName(member), symbolRef(declaredIn))

  /** Whether the 0-based `(line, character)` position lies inside the half-open range `r`
    * (inclusive of start, exclusive of end). Thin `s.Range` adapter over the formally-verified
    * [[PureKernels.rangeContains]] — this method only localizes the SemanticDB `s.Range` shape; the
    * geometry (and its `[start, end)` half-open contract) is verified there.
    */
  def rangeContains(r: s.Range, line: Int, character: Int): Boolean =
    PureKernels.rangeContains(
      r.startLine,
      r.startCharacter,
      r.endLine,
      r.endCharacter,
      line,
      character
    )

  /** A range's span as a single sortable key: lines dominate (×10000), columns break ties. Used by
    * [[SymbolService.typeAtPosition]] to pick the most specific (smallest-span) occurrence covering
    * a position, so the key MUST stay non-negative. Thin `s.Range` adapter over the
    * formally-verified [[PureKernels.rangeSpan]], which proves the non-negativity invariant and
    * computes in `Long` to make the overflow that an `Int` form suffers impossible for any 32-bit
    * position.
    */
  def rangeSpan(r: s.Range): Long =
    PureKernels.rangeSpan(r.startLine, r.endLine, r.startCharacter, r.endCharacter)

  def location(uri: String, range: Option[s.Range]): Location =
    val r = range.getOrElse(s.Range.defaultInstance)
    Location(
      uri,
      Range(Position(r.startLine, r.startCharacter), Position(r.endLine, r.endCharacter))
    )

  def symbolRef(symbol: String): SymbolRef =
    SymbolRef(symbol, tr.nameOf(symbol), kindName(symbol))

  def kindName(symbol: String): SymbolKind =
    SymbolKind.from(tr.symbolInfo(symbol).map(_.kind.toString).getOrElse("UNKNOWN"))

  def parentSymbol(tpe: s.Type): Option[String] =
    tpe match
      case s.TypeRef(_, sym, _) => Some(sym)
      case s.SingleType(_, sym) => Some(sym)
      case _                    => None

  // --- name resolution ----------------------------------------------------

  /** The occurrences of one document of THIS index. Over [[AnalysisContext.bufferOnly]] that is the
    * presentation compiler's regenerated document and nothing else, which is what
    * [[SymbolService.resolveReferences]] joins against.
    */
  private[analysis] def documentOccurrences(uri: String): Seq[s.SymbolOccurrence] =
    index.document(uri).toSeq.flatMap(_.occurrences)

  /** The symbols one document of THIS index DEFINES (not the ones it mentions). */
  private[analysis] def documentSymbols(uri: String): Set[String] =
    index.document(uri).toSeq.flatMap(_.symbols).map(_.symbol).toSet

  /** `stdlib` for the Scala and Java namespaces, `project` when the symbol is defined by this index
    * or by the buffer under analysis, `classpath` for everything else. The harness's policy reads
    * this; the tool itself has no policy.
    *
    * `bufferSymbols` is not an optimisation but a correctness fix: the file being analysed is
    * usually NOT in the index (that is the whole point of asking the presentation compiler), so
    * without it every name the file itself defines would be labelled `classpath` — contradicting
    * the `project` already given to locals. An enclosing prefix counts too, so the file's own
    * package (`demo/`, which no document lists among its `symbols`) is `project` as well.
    */
  private[analysis] def originOf(symbol: String, bufferSymbols: Set[String]): String =
    if symbol.startsWith("scala/") || symbol.startsWith("java/") then "stdlib"
    else if definitionUri(symbol).isDefined then "project"
    else if bufferSymbols.exists(_.startsWith(symbol)) then "project"
    else "classpath"

  private[analysis] def candidatesOf(
      symbols: Iterator[String]
  ): Map[Int, Vector[SymbolQueries.Candidate]] =
    symbols
      .filter(isSuggestable)
      .map { symbol =>
        val displayName = index.displayName(symbol)
        SymbolQueries.Candidate(symbol, displayName, SymbolQueries.charMask(displayName))
      }
      .toVector
      .distinct
      .groupBy(_.displayName.length)

  /** Whether a symbol is worth offering as a near-miss. Parameters (`(x)`), type parameters (`[T]`)
    * and packages (`foo/`) are excluded: no one writes a typo of a package segment or of someone
    * else's parameter name, and because such descriptors are short and numerous they crowd the real
    * candidate out of a three-row answer (`symbolz` used to suggest three unrelated `(symbol)`
    * parameters). `build_/` is the build file's own synthetic namespace, never something a source
    * file meant to mention.
    */
  private[analysis] def isSuggestable(symbol: String): Boolean =
    index.isGlobal(symbol) && !symbol.startsWith("build_/") &&
      !symbol.endsWith("/") && !symbol.endsWith(")") && !symbol.endsWith("]")

  /** The smallest occurrence among `occurrences` whose range covers the 0-based `line`/`character`:
    * an enclosing occurrence (a select's qualifier, a synthetic apply) never stands in for the
    * name.
    */
  def coveringOccurrence(
      occurrences: Seq[s.SymbolOccurrence],
      line: Int,
      character: Int
  ): Option[s.SymbolOccurrence] =
    occurrences
      .filter(_.range.exists(rangeContains(_, line, character)))
      .minByOption(_.range.map(rangeSpan).getOrElse(Long.MaxValue))

object SymbolQueries:

  /** The edit bound a near-miss must fit in, the most suggestions ever returned, and the shortest
    * name worth suggesting for — see [[suggestionsFor]].
    */
  private[analysis] val MaxEditDistance: Int = 2
  private[analysis] val MaxSuggestions: Int = 3
  private[analysis] val MinSuggestableLength: Int = 3

  /** A suggestion candidate with everything the ranking needs precomputed — see
    * [[SymbolService.indexCandidates]].
    */
  private[analysis] final case class Candidate(symbol: String, displayName: String, mask: Int)

  /** A predicate from an optional glob: `*` matches any run of chars, the rest is literal, matched
    * unanchored (substring). `None` keeps everything.
    */
  def globMatcher(pattern: Option[String]): String => Boolean =
    pattern match
      case None       => _ => true
      case Some(glob) =>
        val regex = glob.split("\\*", -1).map(java.util.regex.Pattern.quote).mkString(".*").r
        uri => regex.findFirstIn(uri).isDefined

  /** A set-of-characters fingerprint: bit `c & 31` for every character of `s`. Two strings within
    * edit distance `max` can differ in at most `2 * max` bits of it — one edit removes at most one
    * distinct character and adds at most one — so [[maskWithin]] rejects most candidates for the
    * price of an xor and a popcount, before the quadratic DP is ever entered. A necessary
    * condition, never a sufficient one: a survivor still has to be measured.
    */
  private[analysis] def charMask(s: String): Int =
    s.foldLeft(0)((mask, c) => mask | (1 << (c & 31)))

  /** Whether two [[charMask]]s are compatible with an edit distance of at most `max`. */
  private[analysis] def maskWithin(a: Int, b: Int, max: Int): Boolean =
    Integer.bitCount(a ^ b) <= 2 * max

  /** The Levenshtein distance between `a` and `b` when it is at most `max`, else `None`. Callers
    * that rank near-misses need the distance itself, not just a yes/no: sorting suggestions by
    * symbol alone lets the alphabet outrank closeness. Bounded twice over: a length difference
    * greater than `max` already exceeds it (each edit changes the length by at most one), so the
    * quadratic work is skipped outright. The DP itself keeps only two rows, built by folding —
    * `prev.zip(prev.drop(1))` hands each column its `(diagonal, above)` pair, which is all the
    * recurrence needs.
    */
  private[analysis] def editDistanceWithin(a: String, b: String, max: Int): Option[Int] =
    if math.abs(a.length - b.length) > max then None
    else
      val first = Vector.range(0, b.length + 1)
      val last = a.iterator.zipWithIndex.foldLeft(first) { case (prev, (ca, i)) =>
        b.iterator.zip(prev.iterator.zip(prev.drop(1).iterator)).foldLeft(Vector(i + 1)) {
          case (row, (cb, (diagonal, above))) =>
            val substitution = diagonal + (if ca == cb then 0 else 1)
            val left = row.lastOption.getOrElse(i + 1)
            row :+ math.min(math.min(left + 1, above + 1), substitution)
        }
      }
      last.lastOption.filter(_ <= max)

  /** Deterministic near-misses for a name that did not resolve, CLOSEST FIRST: the edit distance
    * ranks, the symbol only breaks ties, so the answer is stable across runs without letting the
    * alphabet decide. Ranking is the point — sorting by symbol alone buried `trim` behind
    * `java/time/` for `trimm`. Names shorter than three characters are not worth guessing about; at
    * that length everything is within distance two of everything.
    */
  private[analysis] def suggestionsFor(
      name: String,
      candidates: Map[Int, Vector[Candidate]]
  ): List[String] =
    if name.length < MinSuggestableLength then Nil
    else
      val mask = charMask(name)
      (name.length - MaxEditDistance to name.length + MaxEditDistance).iterator
        .flatMap(length => candidates.getOrElse(length, Vector.empty))
        .filter(c => maskWithin(c.mask, mask, MaxEditDistance))
        .flatMap(c =>
          editDistanceWithin(c.displayName, name, MaxEditDistance)
            .map(distance => (distance, c.symbol))
        )
        .toVector
        .sorted
        .map((_, symbol) => symbol)
        .take(MaxSuggestions)
        .toList
