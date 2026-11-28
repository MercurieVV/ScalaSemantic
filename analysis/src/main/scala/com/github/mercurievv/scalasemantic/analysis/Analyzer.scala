package com.github.mercurievv.scalasemantic.analysis

import com.github.mercurievv.scalasemantic.analysis.graph.StructureMetrics
import com.github.mercurievv.scalasemantic.analysis.render.TypeRenderer
import com.github.mercurievv.scalasemantic.model.*
import com.github.mercurievv.scalasemantic.model.InputTypes.*
import stainless.annotation.pure

import java.net.URI
import scala.meta.internal.semanticdb as s

/** The semantic query engine: turns a [[SemanticIndex]] into the result models that back the MCP
  * tools. Phase 3 covers find-usages, method-signature, and class-hierarchy.
  *
  * The index is the primary backend — disk SemanticDB from the last clean compile. An optional
  * presentation-compiler `pc` is the second backend: [[withBuffer]] regenerates one file's
  * SemanticDB in memory (error-tolerant, no compile needed) and overlays it, so the position-local
  * tools can answer about a buffer that has been edited since — or never — compiled.
  *
  * Everything it reads is its [[AnalysisContext]]; [[withBuffer]] / [[bufferOnly]] return a new
  * analyzer over a new context, so every query sees the buffer. Type and signature rendering lives
  * in [[render.TypeRenderer]]; the remaining stateless query primitives (symbol/scope/package
  * lookups, glob predicates, implicit resolution) live in [[AnalyzerHelpers]]; the methods here
  * orchestrate them into tool results.
  */
final class Analyzer(val ctx: AnalysisContext):

  import ctx.index

  private val h = AnalyzerHelpers(index)

  /** Helpers that also resolve `doc`'s own local symbols. Local ids (`local0`, …) restart in every
    * file, so only the document that defines a local knows its type; the shared [[h]] has no local
    * information at all rather than another file's.
    */
  private def helpersFor(doc: s.TextDocument): AnalyzerHelpers =
    AnalyzerHelpers(index, localsOf(doc))

  private val tr = TypeRenderer(index)

  /** [[tr]] that also resolves `doc`'s own locals — see [[helpersFor]]. */
  private def rendererFor(doc: s.TextDocument): TypeRenderer =
    TypeRenderer(index, localsOf(doc))

  private def localsOf(doc: s.TextDocument): Map[String, s.SymbolInformation] =
    doc.symbols.iterator.filter(si => index.isLocal(si.symbol)).map(si => si.symbol -> si).toMap

  /** True when no `*.semanticdb` file was found/loaded at all — SemanticDB likely isn't enabled or
    * the project hasn't been compiled yet, as opposed to a query simply matching nothing.
    */
  def isIndexEmpty: Boolean = index.documents.isEmpty

  /** True when the index holds a compiled document for `uri` — distinguishes "file not
    * compiled/indexed" from "compiled but nothing matched" without running the query.
    */
  def isDocumentIndexed(uri: DocumentUri): Boolean = index.document(uri.value).isDefined

  /** True when the index holds a `SymbolInformation` for `symbol` (any kind) — for callers that
    * need to tell "wrong kind of symbol" apart from "no such symbol at all".
    */
  def hasSymbol(symbol: String): Boolean = index.info(symbol).isDefined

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

  /** The typed-hole query (spec 2026-09-21-typed-hole-context-design §1) for the live `code` of the
    * file at `fileUri` (keyed `docUri`) at a 0-based character `offset`, answered by the module
    * backend's `HoleContext`. Project-owned types (a document in this index defines them) carry an
    * excerpt of their definition's first lines, read from disk under `root`; classpath types the
    * signature alone. `None` without a PC backend for `docUri`.
    */
  def holeContext(
      root: java.nio.file.Path,
      fileUri: URI,
      code: String,
      docUri: String,
      offset: Int
  ): Option[HoleContextResult] =
    ctx.holesAt(fileUri, code, docUri, offset).map { r =>
      HoleContextMapping.from(
        r,
        sym => symbolDefinitionRange(sym).isDefined,
        sym => definitionExcerpt(root, sym, maxLines = 12)
      )
    }

  /** The first `maxLines` lines of `symbol`'s definition (via [[symbolDefinitionRange]]), read from
    * its file under `root`. `None` when `symbol` has no definition in this index, or its file is
    * not on disk under `root` (e.g. a classpath symbol, which has no document in this index at
    * all).
    */
  private def definitionExcerpt(
      root: java.nio.file.Path,
      symbol: String,
      maxLines: Int
  ): Option[String] =
    for
      (uri, range) <- symbolDefinitionRange(symbol)
      file = root.resolve(uri.value)
      if java.nio.file.Files.isRegularFile(file)
      text <- scala.util.Try(java.nio.file.Files.readString(file)).toOption
      lines = text.split("\n", -1).toIndexedSeq
      endLine = math.min(math.min(range.endLine, lines.length), range.startLine + maxLines)
      if range.startLine < endLine
    yield lines.slice(range.startLine, endLine).mkString("\n")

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
    val keepModule = h.globMatcher(pathFilter.filter(_.nonEmpty))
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

  // --- document outline -----------------------------------------------------

  /** The declarations of one document, nested by enclosing scope, each with the compiler-resolved
    * signature (explicit implicits, real types) — a structural map of a file so a caller can locate
    * and understand its members without reading the whole source. `None` if the uri is not indexed.
    */
  def outline(uri: DocumentUri): Option[List[OutlineEntry]] =
    index.document(uri.value).map { doc =>
      val defs = doc.occurrences.toList
        .collect:
          case occ
              if occ.role == s.SymbolOccurrence.Role.DEFINITION && h.includeInOutline(occ.symbol) =>
            occ.symbol -> occ.range.map(_.startLine).getOrElse(0)
        .distinctBy(_._1)
      val definedSet = defs.map(_._1).toSet
      def parentOf(sym: String): Option[String] =
        Some(index.owner(sym)).filter(definedSet.contains)
      // Group once instead of rescanning `defs` per node — `build` recurses over every entry, so
      // the old per-node filter made this quadratic in the size of the file's outline.
      val childrenOf = defs.groupBy((c, _) => parentOf(c)).withDefaultValue(Nil)
      def build(sym: String, line: Int): OutlineEntry =
        val kids = childrenOf(Some(sym)).sortBy(_._2)
        OutlineEntry(
          sym,
          index.displayName(sym),
          h.kindName(sym),
          line,
          outlineSignature(sym),
          kids.map((c, l) => build(c, l))
        )
      childrenOf(None).sortBy(_._2).map((sym, l) => build(sym, l))
    }

  /** [[outline]] narrowed to the declarations a caller actually cares about.
    *
    * On a large file the full outline is the wrong answer twice over: it costs tokens the caller
    * did not ask for, and it buries the two or three declarations the edit is about. `query`
    * matches display names case-insensitively by substring — deliberately the same rule
    * [[findSymbol]] uses, so a name that resolves there behaves the same here.
    *
    * With `includeParents` the enclosing scopes of a match are kept as context (`TaskArrows ->
    * ResumeTaskArrows`), which is what makes the result readable as a location rather than a bare
    * list; without it, matches are returned as roots. `maxDepth` bounds the retained subtree below
    * each match (1 = the match alone), and applies on its own as a plain depth limit when no other
    * filter is given.
    */
  def outlineFiltered(
      uri: DocumentUri,
      query: Option[String] = None,
      symbol: Option[String] = None,
      includeParents: Boolean = true,
      maxDepth: Option[Int] = None,
      kind: Option[String] = None
  ): Option[List[OutlineEntry]] =
    val matches: OutlineEntry => Boolean = e =>
      query.forall(q => e.name.toLowerCase.nn.contains(q.toLowerCase.nn)) &&
        symbol.forall(_ == e.symbol) &&
        kind.forall(_.equalsIgnoreCase(e.kind.value))
    outline(uri).map(OutlineFilter(_, matches, includeParents, maxDepth))

  /** A one-line signature for an outline entry, rendered from SemanticDB: a method's full clarified
    * signature, a value's resolved type, or a type alias's right-hand side / bounds.
    */
  private def outlineSignature(symbol: String): String =
    index.info(symbol).map(_.signature) match
      case Some(_: s.MethodSignature) =>
        methodSignatureOf(symbol).map(_.rendered).getOrElse("")
      case Some(v: s.ValueSignature) => s": ${tr.renderType(v.tpe)}"
      case Some(t: s.TypeSignature)  => tr.renderTypeSignature(t)
      case _                         => ""

  /** Dotted fully-qualified name built from `symbol`'s owner chain's display names (every enclosing
    * package and type plus the symbol itself), e.g. `com/ollo/SuperClass#method().` ->
    * `com.ollo.SuperClass.method`. Used to disambiguate a friendlier FQN-form tool input (see
    * `symbol_source`) against same-named candidates.
    */
  def dottedFqn(symbol: String): String =
    index.ownerChain(symbol).map(index.displayName).mkString(".")

  /** The file and line-span of `sym`'s definition — a method's signature through the end of its
    * body, a class's full body, a val's initializer — derived from the outline entry span (the
    * SemanticDB definition occurrence only marks the symbol's NAME, not its full extent). The span
    * runs from the entry's line to the line of the next SIBLING outline entry (exclusive); if there
    * is no next sibling at any enclosing level, `range.endLine` is `Int.MaxValue` as a "to end of
    * file" sentinel — callers slicing lines must clamp it with `math.min(range.endLine,
    * lines.length)`. `None` if `sym` has no definition in the index or isn't in any outline (e.g. a
    * parameter).
    */
  def symbolDefinitionRange(sym: String): Option[(DocumentUri, SourceRange)] =
    for
      uriStr <- h.definitionUri(sym)
      uri <- DocumentUri.from(uriStr).toOption
      entries <- outline(uri)
      (startLine, endLineExclusive) <- outlineSpan(entries, sym)
      endLine = math.max(startLine + 1, endLineExclusive.getOrElse(Int.MaxValue))
      range <- SourceRange.from(startLine, 0, endLine, 0).toOption
    yield (uri, range)

  /** The `(startLine, nextSiblingLine)` span of `sym`'s outline entry within `entries` (searched
    * recursively through children), where `nextSiblingLine` is `None` when `sym` is the last entry
    * at every enclosing level (i.e. its span runs to the end of the file). Pure tree search, no
    * index access — kept next to `symbolDefinitionRange`, its only caller.
    */
  private def outlineSpan(entries: List[OutlineEntry], sym: String): Option[(Int, Option[Int])] =
    entries match
      case Nil           => None
      case entry :: rest =>
        if entry.symbol == sym then Some((entry.line, rest.headOption.map(_.line)))
        else
          outlineSpan(entry.children, sym) match
            case Some((startLine, None)) => Some((startLine, rest.headOption.map(_.line)))
            case found @ Some(_)         => found
            case None                    => outlineSpan(rest, sym)

  /** The innermost outline entry (searched recursively through children) whose span — from its own
    * `line` to the line of its next SIBLING at the same nesting level (or end-of-file) — contains
    * `line`. Used by [[enclosingDefinitionRange]] to find "what definition is this position inside"
    * when the position is not itself sitting exactly on a definition's own line.
    */
  private def innermostContaining(entries: List[OutlineEntry], line: Int): Option[OutlineEntry] =
    entries.zipWithIndex
      .find { (e, i) =>
        val nextStart = entries.lift(i + 1).map(_.line).getOrElse(Int.MaxValue)
        e.line <= line && line < nextStart
      }
      .map(_._1)
      .flatMap(e => innermostContaining(e.children, line).orElse(Some(e)))

  /** The enclosing definition around a source position: the innermost method/class/val whose body
    * spans `position` — for `source_around_position`. Two paths, tried in order:
    *   1. the symbol directly under the cursor (`typeAtPosition`), when ITS OWN definition range
    *      (from `symbolDefinitionRange`) actually contains `position` — i.e. the cursor sits inside
    *      that symbol's own body/signature, not merely referencing it from elsewhere (a reference
    *      to a method defined elsewhere never satisfies this, so callee/argument references
    *      correctly fall through to the walk below rather than jumping to the callee's unrelated
    *      definition).
    *   2. otherwise, the innermost [[outline]] entry (searched via [[innermostContaining]]) whose
    *      span contains `position`'s line — covers references, literals, and any position that is
    *      not itself a resolvable occurrence.
    *
    * `None` when `uri` is not indexed or has no enclosing definition (e.g. a blank line before any
    * declaration) — callers fall back to a fixed window around the position.
    */
  def enclosingDefinitionRange(
      uri: DocumentUri,
      position: SourcePosition
  ): Option[(String, SourceRange)] =
    val atCursor =
      for
        hit <- typeAtPosition(uri, position)
        (defUri, range) <- symbolDefinitionRange(hit.symbol)
        if defUri.value == uri.value && range.startLine <= position.lineValue &&
          position.lineValue < range.endLine
      yield (hit.symbol, range)
    atCursor.orElse:
      for
        entries <- outline(uri)
        entry <- innermostContaining(entries, position.lineValue)
        (_, range) <- symbolDefinitionRange(entry.symbol)
      yield (entry.symbol, range)

  // --- annotated source -----------------------------------------------------

  /** The compiler insertions invisible in the source of `uri`, as positioned annotations: the
    * implicit arguments / conversions the compiler synthesised and the type arguments it inferred
    * (both from SemanticDB `synthetics`), plus the inferred result/value type of every definition
    * the source left unascribed. This is exactly what a plain text read of the file MISSES.
    *
    * `sourceLines` is the file's current text split on newlines — used only to drop a definition's
    * inferred-type note when the source already states the type. `None` if `uri` is not indexed.
    */
  def sourceAnnotations(
      uri: DocumentUri,
      sourceLines: IndexedSeq[String],
      detail: SourceDetail = SourceDetail.Terse
  ): Option[List[SourceAnnotation]] =
    index.document(uri.value).map { doc =>
      val h = helpersFor(doc)
      val synthetic0: List[SourceAnnotation] = detail match {
        case SourceDetail.Terse =>
          val terse = doc.synthetics.iterator.flatMap(h.syntheticAnnotation(_, sourceLines)).toList
          val elaborated = fullAnnotations(doc, sourceLines)
            .map(a => a.copy(kind = "elaborated", text = s"elaborated: ${a.text}"))
          val elaboratedLines = elaborated.map(_.line).toSet
          terse.filterNot(a => elaboratedLines.contains(a.line)) ++ elaborated
        case SourceDetail.Full =>
          // Full merges the insertions at a call site into one note. A line with no call site to
          // merge into keeps its terse notes (an inferred type argument such as `F.pure[String]`),
          // the mirror of Terse keeping the elaborated note where one exists.
          val full = fullAnnotations(doc, sourceLines)
          val fullLines = full.map(_.line).toSet
          val terse = doc.synthetics.iterator.flatMap(h.syntheticAnnotation(_, sourceLines)).toList
          terse.filterNot(a => fullLines.contains(a.line)) ++ full
      }
      // Drop the redundant `(using …)` a given/def forwards into its OWN construction: the note
      // lands on the definition's header (at or before its name), and that using-param is already
      // written in the signature. A genuine call-site using in the body sits AFTER the name.
      val defStarts = doc.occurrences.iterator
        .filter(_.role == s.SymbolOccurrence.Role.DEFINITION)
        .flatMap(_.range)
        .map(r => (r.startLine, r.startCharacter))
        .toList
      val synthetic = synthetic0.filterNot(a =>
        (a.kind == "implicit" || a.kind == "full") &&
          defStarts.exists((dl, dc) => dl == a.line && dc >= a.character)
      )
      val defTypes: List[SourceAnnotation] = doc.occurrences.iterator
        .flatMap(h.defTypeAnnotation(_, sourceLines))
        .map { a =>
          if a.text.startsWith(": ") then a.copy(text = s"type: ${a.text.drop(2)}")
          else a
        }
        .toList
      def annotationSortKey(a: SourceAnnotation): (Int, Int, Int, String) =
        val kindPriority = if a.kind == "inferred-type" then 0 else 1
        (a.line, kindPriority, a.character, a.kind)

      (synthetic ++ defTypes).distinct.sortBy(annotationSortKey)
    }

  /** Distinct type symbols referenced in `uri`, as (simpleName -> dotted FQN), sorted, skipping
    * `scala.*` / `java.lang.*` (universally known). Empty if `uri` is not indexed.
    */
  def symbolLegend(uri: DocumentUri): List[(String, String)] =
    val skipped = Set(
      "scala/Boolean#",
      "scala/Byte#",
      "scala/Char#",
      "scala/Double#",
      "scala/Float#",
      "scala/Int#",
      "scala/Long#",
      "scala/Short#",
      "scala/Unit#",
      "java/lang/String#"
    )
    index.document(uri.value).toList.flatMap { doc =>
      doc.occurrences.iterator
        .map(_.symbol)
        .filter(_.endsWith("#"))
        .filterNot(s => skipped.contains(s) || s.startsWith("java/lang/"))
        .toList
        .distinct
        .map(s => index.displayName(s) -> h.typeSymbolFqn(s))
        .filter((name, _) => name.nonEmpty && name != "Int" && name != "String")
        .distinct
        .sortBy(_._1)
    }

  /** Desugar wildcard / `given` imports into explicit ones — the `format=compilable` rendering of
    * `symbols=on`. Each `import X.*` / `import X.given` line is replaced by a single-line
    * `import X.member` (or braced `import X.{a, b}` for several) naming exactly the members of `X`
    * the file actually uses, so no name enters scope invisibly. The braced form stays on ONE
    * physical line, so annotation line offsets are preserved.
    *
    * "Used" is drawn from BOTH occurrences and synthetics: an implicitly-summoned given
    * (`render(3.14)` picking `doubleShow`) has no textual occurrence — only a synthetic `IdTree` —
    * so occurrences alone would miss it. A line is left untouched when its prefix or its used
    * members cannot be resolved. Limits (per the design doc): only names that entered scope THROUGH
    * the import are covered — same-package, inherited, and `export`ed names need no import and are
    * left to the `symbols` legend.
    */
  def explodeImports(uri: DocumentUri, lines: IndexedSeq[String]): IndexedSeq[String] =
    index
      .document(uri.value)
      .map { doc =>
        val used: Set[String] =
          (doc.occurrences.iterator
            .filter(_.role == s.SymbolOccurrence.Role.REFERENCE)
            .map(_.symbol) ++
            doc.synthetics.iterator.flatMap(syn => h.treeSymbols(syn.tree)))
            .filter(index.isGlobal)
            .toSet
        val membersByOwner: Map[String, List[String]] =
          used
            .groupBy(index.owner)
            .map((owner, syms) =>
              owner -> syms.iterator
                .map(index.displayName)
                .filter(_.nonEmpty)
                .toList
                .distinct
                .sorted
            )
        val importRe = """^(\s*)import\s+(.+)\.(?:\*|given)\s*$""".r
        // Resolve the import prefix TEXT to its symbol: prefer an occurrence on the import line
        // (SemanticDB records the prefix reference), else match an owner by its last name segment.
        def prefixSymbol(lineIdx: Int, prefixText: String): Option[String] =
          doc.occurrences.iterator
            .filter(o => o.role == s.SymbolOccurrence.Role.REFERENCE)
            .filter(o => o.range.exists(_.startLine == lineIdx))
            .map(_.symbol)
            .filter(sym => index.isGlobal(sym) && (sym.endsWith(".") || sym.endsWith("/")))
            .toList
            .sortBy(sym => -sym.length)
            .headOption
            .orElse:
              val last = prefixText.split('.').last
              membersByOwner.keys.find(o => index.displayName(o) == last)
        lines.iterator.zipWithIndex.map { (line, i) =>
          line match
            case importRe(indent, prefixText) =>
              val exploded =
                for
                  pfx <- prefixSymbol(i, prefixText)
                  members <- membersByOwner.get(pfx).filter(_.nonEmpty)
                yield
                  val sel = members match
                    case single :: Nil => single
                    case many          => many.mkString("{", ", ", "}")
                  s"${indent}import $prefixText.$sel"
              exploded.getOrElse(line)
            case _ => line
        }.toIndexedSeq
      }
      .getOrElse(lines)

  def stripComments(lines: IndexedSeq[String]): IndexedSeq[String] =
    h.stripComments(lines)

  /** The MD5 SemanticDB recorded for `uri`'s source text at compile time, when it recorded one.
    *
    * Compare it against the digest of the file as it is now to tell whether the annotations still
    * describe the text on disk. `None` means the index holds no digest for this file — not that the
    * two agree.
    */
  def sourceMd5(uri: String): Option[String] =
    index.document(uri).map(_.md5).filter(_.nonEmpty)

  private def fullAnnotations(
      doc: s.TextDocument,
      sourceLines: IndexedSeq[String]
  ): List[SourceAnnotation] =
    val h = helpersFor(doc)
    val tr = rendererFor(doc)
    def rangeKey(r: s.Range): (Int, Int, Int) = (r.startLine, r.startCharacter, r.endCharacter)
    def contains(outer: s.Range, inner: s.Range): Boolean =
      outer.startLine <= inner.startLine && outer.endLine >= inner.endLine &&
        (outer.startLine < inner.startLine || outer.startCharacter <= inner.startCharacter) &&
        (outer.endLine > inner.endLine || outer.endCharacter >= inner.endCharacter)
    val typeApps = doc.synthetics.iterator.flatMap { syn =>
      syn.tree match
        case t: s.TypeApplyTree =>
          val args = t.typeArguments.map(tr.renderType).mkString("[", ", ", "]")
          t.function match
            case s.SelectTree(q, Some(id)) =>
              h.typeApplyOriginalRange(q).map { r =>
                rangeKey(r) -> s".${h.renderTree(id, sourceLines)}$args"
              }
            case _ =>
              h.typeApplyOriginalRange(t.function).map { r =>
                rangeKey(r) -> args
              }
        case _ => None
    }.toMap
    // Only a single-line call absorbs the calls nested in it: its merged note re-renders the whole
    // expression on that line. A multi-line call's note trails its first line and shows only its
    // own insertion (`(using generate)` for a test whose body is the block argument), so absorbing
    // there would erase every note in the body.
    val enclosingRanges = doc.synthetics.iterator.flatMap { syn =>
      syn.tree match
        case app: s.ApplyTree =>
          app.function match
            case _: s.OriginalTree => syn.range.filter(r => r.startLine == r.endLine)
            case _                 => None
        case _ => None
    }.toList
    def spanKey(r: s.Range): (Int, Int, Int, Int) =
      (r.startLine, r.startCharacter, r.endLine, r.endCharacter)
    // Scala 3 records an implicit conversion's using clause as a synthetic of its own on the
    // converted expression: `a.show` is `toShow[A](a)` plus `a(using S)`, both on `a`. Composed
    // they are the one call the compiler made, `toShow[A](a)(using S)`; apart, the using clause
    // splices onto the bare receiver (`a(using Show[A]).show`).
    val conversions: Map[(Int, Int, Int, Int), s.ApplyTree] = doc.synthetics.iterator.flatMap {
      syn =>
        (syn.tree, syn.range) match
          case (app: s.ApplyTree, Some(r)) =>
            (app.function, app.arguments) match
              case (_: s.OriginalTree, _)                                   => None
              case (_, Seq(orig: s.OriginalTree)) if orig.range.contains(r) =>
                Some(spanKey(r) -> app)
              case _ => None
          case _ => None
    }.toMap
    // Every using clause recorded on a span, in synthetic order. With a conversion on the span the
    // last one is the conversion's own; the earlier ones belong to the converted receiver
    // (`Resource.make(a)(b)` takes `(using asyncForIO)` before `toFunctorOps` wraps it).
    val usingsBySpan: Map[(Int, Int, Int, Int), List[s.ApplyTree]] = doc.synthetics.iterator
      .flatMap { syn =>
        syn.tree match
          case app: s.ApplyTree =>
            app.function match
              case orig: s.OriginalTree if orig.range == syn.range =>
                syn.range.map(r => spanKey(r) -> app)
              case _ => None
          case _ => None
      }
      .toList
      .groupMap(_._1)(_._2)
    def usingSpans(k: (Int, Int, Int, Int)): Boolean = usingsBySpan.contains(k)

    /** The one call a conversion and the using clauses on its span make, as a single tree; `None`
      * for a clause folded into the span's last one.
      */
    def composedCall(r: s.Range, app: s.ApplyTree): Option[s.Tree] =
      (conversions.get(spanKey(r)), usingsBySpan.get(spanKey(r))) match
        case (Some(conv), Some(us)) =>
          Option.when(us.lastOption.contains(app)) {
            val receiver = us
              .dropRight(1)
              .foldLeft[s.Tree](app.function)((acc, u) => s.ApplyTree(acc, u.arguments))
            s.ApplyTree(conv.copy(arguments = Seq(receiver)), app.arguments)
          }
        case _ => Some(app)
    def headSymbol(tree: s.Tree): Option[String] =
      tree match
        case t: s.IdTree        => Some(t.symbol)
        case t: s.TypeApplyTree => headSymbol(t.function)
        case t: s.SelectTree    => t.id.map(_.symbol)
        case a: s.ApplyTree     => headSymbol(a.function)
        case _                  => None
    // Scala 3 sometimes also records a conversion applied to a call's argument as an application of
    // the bare callee (`real`, not the whole `real("name")` span) to the conversion with its
    // converted argument missing: `real(testOptionsFromString(generate))` beside the exact
    // `testOptionsFromString("name")(using generate)` on the argument itself. That record is a
    // degraded duplicate, so it is dropped.
    def restatesInnerConversion(r: s.Range, app: s.ApplyTree): Boolean =
      app.function match
        case orig: s.OriginalTree if !orig.range.contains(r) =>
          val inner = conversions.iterator
            .collect {
              case ((sl, sc, el, ec), conv) if contains(r, s.Range(sl, sc, el, ec)) =>
                headSymbol(conv)
            }
            .flatten
            .toSet
          app.arguments.exists(arg =>
            arg match
              case a: s.ApplyTree => headSymbol(a).exists(inner)
              case _              => false
          )
        case _ => false
    val usingCalls = doc.synthetics.iterator.flatMap { syn =>
      syn.tree match
        case app: s.ApplyTree =>
          app.function match
            case _: s.OriginalTree if !syn.range.exists(r => restatesInnerConversion(r, app)) =>
              val r = syn.range.getOrElse(s.Range.defaultInstance)
              val enclosed = enclosingRanges.exists(parent => parent != r && contains(parent, r))
              composedCall(r, app).flatMap { composed =>
                val text = h.renderTree(composed, sourceLines, typeApps)
                Option.when(!enclosed && text.nonEmpty)(
                  SourceAnnotation(
                    r.startLine,
                    r.startCharacter,
                    r.endCharacter,
                    "full",
                    text,
                    r.endLine != r.startLine
                  )
                )
              }
            case _ => None
        case _ => None
    }.toList
    val standaloneCalls = doc.synthetics.iterator.flatMap { syn =>
      syn.tree match
        case app: s.ApplyTree =>
          app.function match
            case _: s.OriginalTree => None
            case _                 =>
              val r = syn.range.getOrElse(s.Range.defaultInstance)
              val enclosed = enclosingRanges.exists(parent => parent != r && contains(parent, r))
              // Already rendered as part of its using clause's note.
              val composedAway = conversions.contains(spanKey(r)) && usingSpans(spanKey(r))
              val text = h.renderTree(app, sourceLines, typeApps)
              Option.when(!enclosed && !composedAway && text.nonEmpty)(
                SourceAnnotation(
                  r.startLine,
                  r.startCharacter,
                  r.endCharacter,
                  "full",
                  text,
                  r.endLine != r.startLine
                )
              )
        case _ => None
    }.toList
    (usingCalls ++ standaloneCalls).distinct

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
    val renameTargets = sym :: h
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
    val fromFqn = h.joinFqn(h.packageDotted(fromOwner), name)
    val toFqn = h.joinFqn(h.packageDotted(toOwner), name)
    val occs = index.occurrencesOf(sym)
    val defLoc = occs.collectFirst:
      case (uri, occ) if occ.role == s.SymbolOccurrence.Role.DEFINITION =>
        h.location(uri, occ.range)
    val defUri = defLoc.map(_.uri)
    val references = occs
      .collect:
        case (uri, occ) if occ.role == s.SymbolOccurrence.Role.REFERENCE =>
          h.location(uri, occ.range)
      .distinct
      .toList
    // One import edit per referencing file, decided by that file's own package.
    val imports = references
      .map(_.uri)
      .distinct
      .filterNot(defUri.contains) // the definition's file moves with it
      .flatMap { uri =>
        val pkg = h.documentPackage(uri)
        pkg match
          case p if p.contains(toOwner)   => None // already in the destination package
          case p if p.contains(fromOwner) => Some(MoveImport(uri, "", toFqn))
          case _                          => Some(MoveImport(uri, fromFqn, toFqn))
      }
    MovePlan(
      sym,
      name,
      h.kindName(sym),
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
      val h = helpersFor(doc)
      val tr = rendererFor(doc)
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
        .map(sym => ExtractBinding(h.localName(sym), tr.localTypeText(sym)))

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
        .map(sym => ExtractBinding(h.localName(sym), tr.localTypeText(sym)))

      // The method the selection sits in: nearest preceding method definition in the file.
      val enclosing = occ
        .filter(o => o.role == s.SymbolOccurrence.Role.DEFINITION && index.isMethod(o.symbol))
        .filter(o => o.range.exists(r => range.start.atOrAfter(r.startLine, r.startCharacter)))
        .maxByOption(o => o.range.map(r => (r.startLine, r.startCharacter)).getOrElse((0, 0)))
        .map(o => h.symbolRef(o.symbol))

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
    val keepPath = h.bySymbolPath(pathFilter)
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
      .map(si => h.symbolRef(si.symbol))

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
    val keep = h.globMatcher(pathFilter)
    val located = index
      .occurrencesOf(sym)
      .collect:
        case (uri, occ) if keep(uri) =>
          occ.role -> h.location(uri, occ.range)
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
    h.relatedProductSymbols(sym)
      .filter((kind, _) => want(kind))
      .flatMap { (kind, related) =>
        val locs = index
          .occurrencesOf(related)
          .collect { case (uri, occ) if keep(uri) => h.location(uri, occ.range) }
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

  private def methodSignatureOf(sym: String): Option[MethodSignature] =
    index.info(sym).flatMap { info =>
      val name = index.displayName(sym)
      info.signature match
        case m: s.MethodSignature =>
          val tparams = h.scopeInfos(m.typeParameters).map(_.displayName).toList
          val plists = m.parameterLists.map { scope =>
            val params = h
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
    val keep = h.bySymbolPath(pathFilter)
    index.info(sym).map(_.signature).collect { case c: s.ClassSignature =>
      val parents = c.parents.flatMap(h.parentSymbol).filter(keep).map(h.symbolRef).toList
      ClassHierarchy(
        sym,
        index.displayName(sym),
        parents,
        h.linearize(sym).filter(keep).map(h.symbolRef),
        h.knownSubtypes(sym).filter(keep).map(h.symbolRef)
      )
    }

  // --- find-overloads -------------------------------------------------------

  /** All methods sharing the owner and simple name of `symbol` (overloads differ only by the `(+N)`
    * disambiguator in their symbol string), plus same-named methods declared in the owner's
    * ancestor types (walked via [[AnalyzerHelpers.linearize]]) so the caller also sees inherited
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
    val inheritedOverloads = h
      .linearize(own)
      .flatMap { ancestor =>
        h.declarationSymbols(ancestor)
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
    val keep = h.bySymbolPath(pathFilter)
    index.info(sym).map(_.signature).collect { case _: s.ClassSignature =>
      val declared = h.declarationSymbols(sym).filter(keep).map(h.memberInfo(_, sym))
      val declaredNames = declared.map(_.displayName).toSet
      val inherited = h
        .linearize(sym)
        .flatMap(parent => h.declarationSymbols(parent).map(h.memberInfo(_, parent)))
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
        occ.range.exists(h.rangeContains(_, position.lineValue, position.characterValue))
      )
      .minByOption(occ => occ.range.map(h.rangeSpan).getOrElse(Long.MaxValue))
      .map { occ =>
        TypeAtPosition(
          h.location(docUri, occ.range),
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
    bufferOnly(fileUri, code, docUri).map { buffer =>
      NameTokens.in(code, ranges) match
        case None =>
          FileReferences(docUri, Nil, 0, Some("the file does not parse"))
        case Some(tokens) =>
          val occurrences = buffer.documentOccurrences(docUri)
          val bufferSymbols = buffer.documentSymbols(docUri)
          // Merged (not rebuilt) per call, and lazily: the index half is computed once per
          // Analyzer, and the merge is only worth paying for when some name failed to resolve.
          lazy val candidates = suggestionCandidates(occurrences)
          val rows = tokens.map { t =>
            // Smallest covering occurrence, exactly as [[typeAtPosition]] picks one: an enclosing
            // occurrence (a select's qualifier, a synthetic apply) must never stand in for the name.
            val covering = occurrences
              .filter(occ => occ.range.exists(r => h.rangeContains(r, t.line, t.character)))
              .minByOption(occ => occ.range.map(h.rangeSpan).getOrElse(Long.MaxValue))
              .filter(_.symbol.nonEmpty)
            covering match
              case Some(occ) if index.isLocal(occ.symbol) =>
                // A local (a parameter, a local val) resolves but has no global symbol; it is not
                // a hallucination and must not be reported as one.
                Reference(
                  t.line,
                  t.character,
                  t.name,
                  t.kind,
                  t.role,
                  resolved = true,
                  Some(occ.symbol),
                  Some("project"),
                  Nil
                )
              case Some(occ) =>
                Reference(
                  t.line,
                  t.character,
                  t.name,
                  t.kind,
                  t.role,
                  resolved = true,
                  Some(occ.symbol),
                  Some(originOf(occ.symbol, bufferSymbols)),
                  Nil
                )
              case None =>
                Reference(
                  t.line,
                  t.character,
                  t.name,
                  t.kind,
                  t.role,
                  resolved = false,
                  None,
                  None,
                  suggestionsFor(t.name, candidates)
                )
          }
          // The bound NEVER drops an unresolved row: those are the only rows a caller acts on, and
          // dropping one in source order (the previous behaviour) silently hides a hallucination
          // behind 200 resolved names — two 40-line ranges over a real file already reach the cap.
          // Unresolved rows are kept whatever their number; resolved ones fill what is left, in
          // source order, and `omitted` counts only resolved rows that did not fit.
          val unresolvedCount = rows.count(!_.resolved)
          val resolvedBudget = math.max(0, Analyzer.MaxReferences - unresolvedCount)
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

  /** The occurrences of one document of THIS analyzer's index. For a [[bufferOnly]] analyzer that
    * is the presentation compiler's regenerated document and nothing else, which is what
    * [[resolveReferences]] joins against.
    */
  private def documentOccurrences(uri: String): Seq[s.SymbolOccurrence] =
    index.document(uri).toSeq.flatMap(_.occurrences)

  /** The symbols one document of THIS analyzer's index DEFINES (not the ones it mentions). */
  private def documentSymbols(uri: String): Set[String] =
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
  private def originOf(symbol: String, bufferSymbols: Set[String]): String =
    if symbol.startsWith("scala/") || symbol.startsWith("java/") then "stdlib"
    else if h.definitionUri(symbol).isDefined then "project"
    else if bufferSymbols.exists(_.startsWith(symbol)) then "project"
    else "classpath"

  /** Every global symbol of THIS index that a near-miss may be drawn from, paired with its display
    * name and that name's [[AnalyzerHelpers.charMask]], bucketed by the name's length. All three
    * are the fix for a per-name cost: the display name and the mask are resolved ONCE here instead
    * of once per candidate per unresolved name, the buckets mean a name of length n only ever
    * visits candidates of length n±2 (any greater difference already exceeds the edit bound), and
    * the mask rejects most of what survives that without running the DP. Computed once per
    * Analyzer, so a caller sweeping a batch of files pays for it once, not once per file.
    */
  private lazy val indexCandidates: Map[Int, Vector[Analyzer.Candidate]] =
    candidatesOf(index.symbols.keysIterator)

  private def candidatesOf(symbols: Iterator[String]): Map[Int, Vector[Analyzer.Candidate]] =
    symbols
      .filter(isSuggestable)
      .map { symbol =>
        val displayName = index.displayName(symbol)
        Analyzer.Candidate(symbol, displayName, AnalyzerHelpers.charMask(displayName))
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
  private def isSuggestable(symbol: String): Boolean =
    index.isGlobal(symbol) && !symbol.startsWith("build_/") &&
      !symbol.endsWith("/") && !symbol.endsWith(")") && !symbol.endsWith("]")

  /** [[indexCandidates]] plus every global symbol the buffer document MENTIONS. The second half is
    * what makes a typo of a member the buffer already uses correctly elsewhere (`label.trim` above,
    * `label.trimm` here) suggestible at all — `java/lang/String#trim().` is defined by no project
    * document, so the index alone would never offer it.
    */
  private def suggestionCandidates(
      occurrences: Seq[s.SymbolOccurrence]
  ): Map[Int, Vector[Analyzer.Candidate]] =
    candidatesOf(occurrences.iterator.map(_.symbol)).foldLeft(indexCandidates) {
      case (acc, (length, extra)) =>
        acc.updated(length, (acc.getOrElse(length, Vector.empty) ++ extra).distinct)
    }

  /** Deterministic near-misses for a name that did not resolve, CLOSEST FIRST: the edit distance
    * ranks, the symbol only breaks ties, so the answer is stable across runs without letting the
    * alphabet decide. Ranking is the point — sorting by symbol alone buried `trim` behind
    * `java/time/` for `trimm`. Names shorter than three characters are not worth guessing about; at
    * that length everything is within distance two of everything.
    */
  private def suggestionsFor(
      name: String,
      candidates: Map[Int, Vector[Analyzer.Candidate]]
  ): List[String] =
    if name.length < Analyzer.MinSuggestableLength then Nil
    else
      val mask = AnalyzerHelpers.charMask(name)
      (name.length - Analyzer.MaxEditDistance to name.length + Analyzer.MaxEditDistance).iterator
        .flatMap(length => candidates.getOrElse(length, Vector.empty))
        .filter(c => AnalyzerHelpers.maskWithin(c.mask, mask, Analyzer.MaxEditDistance))
        .flatMap(c =>
          AnalyzerHelpers
            .editDistanceWithin(c.displayName, name, Analyzer.MaxEditDistance)
            .map(distance => (distance, c.symbol))
        )
        .toVector
        .sorted
        .map((_, symbol) => symbol)
        .take(Analyzer.MaxSuggestions)
        .toList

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
        h.symbolRef(si.symbol),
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
              ImplicitChainStep(h.symbolRef(si.symbol), tr.renderType(h.producedType(si)), deps)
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
            h.symbolRef(si.symbol),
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
              Some(h.symbolRef(si.symbol)),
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
          CallEdge(h.symbolRef(a), h.symbolRef(b), loc)
        }
      }
    CallGraphPath(h.symbolRef(fromSym), h.symbolRef(toSym), nodes.map(h.symbolRef), edges)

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
      CallHierarchyNode(h.symbolRef(current), at, children)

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
      index.info(sym).map(tr.valueType).flatMap(h.parentSymbol)

    def widened(from: String, to: String): Boolean =
      (headType(from), headType(to)) match
        case (Some(a), Some(b)) => a != b
        case _                  => false

    def definitionLocation(sym: String): Option[Location] =
      index
        .occurrencesOf(sym)
        .collectFirst:
          case (uri, occ) if occ.role == DEFINITION => h.location(uri, occ.range)

    def node(sym: String, depth: Int): ValueFlowNode =
      val encMethodSym = index.ownerChain(sym).find(index.isMethod)
      ValueFlowNode(
        sym,
        index.displayName(sym),
        tr.typeString(sym),
        definitionLocation(sym),
        depth,
        encMethodSym.map(index.displayName),
        h.kindName(sym).value
      )

    def valueParamSymbols(methodSym: String): List[String] =
      index
        .info(methodSym)
        .map(_.signature)
        .collect { case m: s.MethodSignature =>
          m.parameterLists.flatMap(sc => h.scopeInfos(Some(sc)).map(_.symbol)).toList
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
        val at = h.location(uri, Some(r))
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
            (Some(current), (current, occ.symbol, h.location(doc.uri, occ.range)) :: acc)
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

object Analyzer:

  /** The output bound on [[Analyzer.resolveReferences]]: a whole-file answer over a large file
    * would otherwise be unbounded. Rows past it are counted in `omitted`, never silently dropped.
    */
  private[analysis] val MaxReferences: Int = 200

  /** The edit bound a near-miss must fit in, the most suggestions ever returned, and the shortest
    * name worth suggesting for — see [[Analyzer.suggestionsFor]].
    */
  private[analysis] val MaxEditDistance: Int = 2
  private[analysis] val MaxSuggestions: Int = 3
  private[analysis] val MinSuggestableLength: Int = 3

  /** A suggestion candidate with everything the ranking needs precomputed — see
    * [[Analyzer.indexCandidates]].
    */
  private[analysis] final case class Candidate(symbol: String, displayName: String, mask: Int)
