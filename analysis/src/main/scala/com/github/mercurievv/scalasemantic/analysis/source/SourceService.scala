package com.github.mercurievv.scalasemantic.analysis.source

import com.github.mercurievv.scalasemantic.analysis.AnalysisContext
import com.github.mercurievv.scalasemantic.analysis.render.TypeRenderer
import com.github.mercurievv.scalasemantic.analysis.symbols.SymbolQueries
import com.github.mercurievv.scalasemantic.model.*
import com.github.mercurievv.scalasemantic.model.InputTypes.*

import java.net.URI
import scala.meta.internal.semanticdb as s

/** The source tools: a document's outline and the line span of a definition, the definition around
  * a position, the compiler insertions of `annotated_source` (synthetics, inferred types, the type
  * legend, exploded imports) and the typed-hole query. Everything it reads is its
  * [[AnalysisContext]]; the stateless primitives it composes live in [[SyntheticAnnotations]],
  * [[ElaboratedCalls]] and [[SourceText]], symbol lookups in [[symbols.SymbolQueries]].
  */
final class SourceService(val ctx: AnalysisContext):

  import ctx.index

  private val h = SyntheticAnnotations(index)
  private val tr = TypeRenderer(index)
  private val sq = SymbolQueries(index)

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
          sq.kindName(sym),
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
    * [[symbols.SymbolService.findSymbol]] uses, so a name resolving there behaves the same here.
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
        tr.methodSignatureOf(symbol).map(_.rendered).getOrElse("")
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
      uriStr <- sq.definitionUri(sym)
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
    *   1. the innermost occurrence under the cursor (`coveringOccurrence`), when ITS OWN definition
    *      range (from `symbolDefinitionRange`) actually contains `position` — i.e. the cursor sits
    *      inside that symbol's own body/signature, not merely referencing it from elsewhere (a
    *      reference to a method defined elsewhere never satisfies this, so callee/argument
    *      references correctly fall through to the walk below rather than jumping to the callee's
    *      unrelated definition).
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
        hit <- sq.coveringOccurrence(
          index.document(uri.value).toSeq.flatMap(_.occurrences),
          position.lineValue,
          position.characterValue
        )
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
      val locals = TypeRenderer.localsOf(index, doc)
      val sa = SyntheticAnnotations(index, locals)
      val calls = ElaboratedCalls(index, locals)
      val synthetic0: List[SourceAnnotation] = detail match {
        case SourceDetail.Terse =>
          val terse = doc.synthetics.iterator.flatMap(sa.syntheticAnnotation(_, sourceLines)).toList
          val elaborated = calls
            .fullAnnotations(doc, sourceLines)
            .map(a => a.copy(kind = "elaborated", text = s"elaborated: ${a.text}"))
          val elaboratedLines = elaborated.map(_.line).toSet
          terse.filterNot(a => elaboratedLines.contains(a.line)) ++ elaborated
        case SourceDetail.Full =>
          // Full merges the insertions at a call site into one note. A line with no call site to
          // merge into keeps its terse notes (an inferred type argument such as `F.pure[String]`),
          // the mirror of Terse keeping the elaborated note where one exists.
          val full = calls.fullAnnotations(doc, sourceLines)
          val fullLines = full.map(_.line).toSet
          val terse = doc.synthetics.iterator.flatMap(sa.syntheticAnnotation(_, sourceLines)).toList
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
        .flatMap(sa.defTypeAnnotation(_, sourceLines))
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
        .map(s => index.displayName(s) -> sq.typeSymbolFqn(s))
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

  /** The MD5 SemanticDB recorded for `uri`'s source text at compile time, when it recorded one.
    *
    * Compare it against the digest of the file as it is now to tell whether the annotations still
    * describe the text on disk. `None` means the index holds no digest for this file — not that the
    * two agree.
    */
  def sourceMd5(uri: String): Option[String] =
    index.document(uri).map(_.md5).filter(_.nonEmpty)
