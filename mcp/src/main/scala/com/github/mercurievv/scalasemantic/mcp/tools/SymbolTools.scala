package com.github.mercurievv.scalasemantic.mcp
package tools

import com.github.mercurievv.scalasemantic.analysis.Analyzer
import com.github.mercurievv.scalasemantic.analysis.source.*
import com.github.mercurievv.scalasemantic.analysis.symbols.SymbolResolution
import com.github.mercurievv.scalasemantic.model.*
import com.github.mercurievv.scalasemantic.model.InputTypes.*
import com.github.mercurievv.scalasemantic.wire.AnalysisCodecs.given
import com.github.mercurievv.scalasemantic.wire.api
import com.github.mercurievv.scalasemantic.wire.api.*
import cats.syntax.all.*
import ToolResults.{toolDef, round3, loc, noSourceError}

/** The symbol-lookup tools: resolve a name, its usages, signature, hierarchy, overloads, members,
  * the symbol at a position and the references of a code range (engine side: `SymbolService`).
  */
private[mcp] object SymbolTools:

  def tools(az: Analyzer, root: java.nio.file.Path): List[Tool] =
    List(
      toolDef(
        TypedTool.of[FindSymbolArgs, FindSymbolResult](
          "find_symbol",
          "Resolve a plain or partial name (e.g. 'Animal', 'show') to the SemanticDB symbol strings the " +
            "other tools require — start here whenever you have a name rather than a symbol. Ranked " +
            "exact > prefix > substring. Narrow with `exact` (name equality only), `kind` (TRAIT, CLASS, " +
            "METHOD, OBJECT, …) and `pathFilter` (glob on the symbol's definition uri)."
        ) { a =>
          val q = a.query
          val withMetrics = a.metrics.getOrElse(false)
          PositiveInt.from(a.limit.getOrElse(50), "limit").left.map(ToolFailure(_)).flatMap {
            limit =>
              val results = az.symbols.findSymbol(
                q,
                limit,
                a.exact.getOrElse(false),
                a.kind,
                a.pathFilter
              )
              Right(
                FindSymbolResult(
                  query = q,
                  count = results.size,
                  symbols = results.map { r =>
                    val m =
                      if withMetrics then az.structure.metricsOf(r.symbol).toList.headOption
                      else None
                    SymbolHit(
                      symbol = r.symbol,
                      name = r.displayName,
                      kind = r.kind.value,
                      layer = m.map(_.combined.layer),
                      centrality = m.map(s => round3(s.combined.centrality)),
                      inCycle = m.flatMap(s => Option.when(s.combined.inCycle)(true))
                    )
                  }
                )
              )
          }
        }
      ),
      toolDef(
        TypedTool.of[FindUsagesArgs, FindUsagesResult](
          "find_usages",
          "Every resolved reference to a symbol across the codebase, split into definitions and " +
            "references (paged) — including renames, re-exports, and inferred/implicit uses that text " +
            "search misses. Scope with `pathFilter` (glob, e.g. `core/*` or `*compat*`); drop sections " +
            "with `include` (subset of [\"definitions\",\"references\"]). `referenceCount` is always " +
            "returned. Set `contextLines` > 0 to also return `definitionsWithContext`/" +
            "`referencesWithContext` — each hit paired with its surrounding source lines, so you don't " +
            "have to pipe results to `rg -A`/`sed` for context. For a case class the answer also " +
            "carries a `related` section: construction sites (which resolve to the companion " +
            "object, not to the class), `copy` calls, `apply`/`unapply` and parameter-accessor " +
            "reads — the sites a plain type-reference search silently omits. Narrow that section " +
            "with `related`, or pass an empty array to drop it."
        ) { a =>
          (for
            symbol <- SemanticDbSymbol.from(a.symbol)
            limit <- PositiveInt.from(a.limit.getOrElse(100), "limit")
            offset <- NonNegativeInt.from(a.offset.getOrElse(0), "offset")
            contextLines <- NonNegativeInt.from(a.contextLines.getOrElse(0), "contextLines")
          yield (symbol, limit, offset, contextLines.value)).left.map(ToolFailure(_)).flatMap {
            (symbol, limit, offset, contextLines) =>
              val want = includeWant(a.include)
              val relatedKinds = a.related.map(_.toSet)
              val u = az.symbols.findUsages(symbol, a.pathFilter, relatedKinds)
              val page = u.references.slice(offset.value, offset.value + limit.value)
              val definitionsWithContext =
                if contextLines > 0 then
                  SourceContext.withContext(root, u.definitions, contextLines)
                else Nil
              val referencesWithContext =
                if contextLines > 0 then SourceContext.withContext(root, page, contextLines)
                else Nil
              val relatedGroups = u.related.map { g =>
                val locs = g.locations.take(limit.value)
                RelatedGroup(
                  kind = g.kind,
                  symbol = g.symbol,
                  locationCount = g.locations.size,
                  locations = locs.map(loc),
                  hits = Option.when(contextLines > 0)(
                    SourceContext.withContext(root, locs, contextLines).map(usageHitOut)
                  )
                )
              }
              Right(
                FindUsagesResult(
                  symbol = symbol.value,
                  name = u.displayName,
                  definitions = Option
                    .when(want("definitions") && u.definitions.nonEmpty)(u.definitions.map(loc)),
                  referenceCount = u.references.size,
                  references = Option.when(want("references") && page.nonEmpty)(page.map(loc)),
                  nextOffset = Option.when(
                    want("references") && offset.value + limit.value < u.references.size
                  )(offset.value + limit.value),
                  definitionsWithContext = Option.when(
                    want("definitions") && definitionsWithContext.nonEmpty
                  )(definitionsWithContext.map(usageHitOut)),
                  referencesWithContext = Option.when(
                    want("references") && referencesWithContext.nonEmpty
                  )(referencesWithContext.map(usageHitOut)),
                  related = Option.when(relatedGroups.nonEmpty)(relatedGroups)
                )
              )
          }
        }
      ),
      toolDef(
        TypedTool.of[MethodSignatureArgs, Lookup[MethodSignatureResult]](
          "method_signature",
          "The full signature of a term declared with `def`, `val` or `var` (a caller pointing at " +
            "an identifier often does not know — or care — which keyword declared it): for a method, " +
            "type parameters, (implicit/using) parameter lists, and return type; for a value, its " +
            "resolved type rendered as `val <name>: <T>` (or `var`/`lazy val`). Pass `uri` + " +
            "`source` (the defining file's path and CURRENT text) to read it from a buffer edited " +
            "since — or never — compiled: the presentation compiler regenerates it, error-tolerant, " +
            "and overlays it on the index so types referenced from other files still resolve. (The " +
            "server must have been started with a classpath for `source` to take effect.)"
        ) { a =>
          val bufferUri = a.uri.filter(_ => a.source.isDefined).traverse(DocumentUri.from)
          bufferUri.left.map(ToolFailure(_)).flatMap { bufferUri =>
            ToolResults.lookup(SymbolResolution.methodOrTerm(az, root, a.symbol)) { symbol =>
              val engine = (bufferUri, a.source) match
                case (Some(uri), Some(src)) =>
                  az.withBuffer(root.resolve(uri.value).toUri, src, uri.value)
                case _ => az
              engine.symbols.methodOrTermSignature(symbol) match
                case None    => Lookup.Missing(symbol.value)
                case Some(m) =>
                  val detailed = a.detailed.getOrElse(false)
                  Lookup.Found(
                    MethodSignatureResult(
                      symbol = symbol.value,
                      signature = m.rendered,
                      typeParameters =
                        Option.when(detailed && m.typeParameters.nonEmpty)(m.typeParameters.toList),
                      parameterLists = Option.when(detailed && m.parameterLists.nonEmpty)(
                        m.parameterLists.toList.map(pl =>
                          ParameterListOut(
                            pl.isImplicit,
                            pl.parameters.toList.map(p =>
                              ParameterOut(p.name, p.tpe, Option.when(p.isImplicit)(true))
                            )
                          )
                        )
                      ),
                      returnType = Option.when(detailed)(m.returnType)
                    )
                  )
            }
          }
        }
      ),
      toolDef(
        TypedTool.of[ClassHierarchyArgs, Lookup[ClassHierarchyResult]](
          "class_hierarchy",
          "Parents, transitive linearization, and known subtypes/implementers of a class or trait — " +
            "including subtypes anywhere in the project, which a single LSP lookup cannot give. Scope " +
            "related types with `pathFilter` (glob on a related type's definition uri); trim with " +
            "`include` (subset of [\"parents\",\"linearization\",\"knownSubtypes\"]). Accepts a symbol " +
            "OR a file path; a file defining several types returns `{ candidates }` to re-call with " +
            "one."
        ) { a =>
          ToolResults.lookup(SymbolResolution.typeSymbol(az, root, a.symbol)) { symbol =>
            val detailed = a.detailed.getOrElse(false)
            val want = includeWant(a.include)
            az.symbols.classHierarchy(symbol, a.pathFilter) match
              case None    => Lookup.Missing(symbol.value)
              case Some(h) =>
                val m =
                  if a.metrics.getOrElse(false) then
                    az.structure.metricsOf(symbol.value).toList.headOption
                  else None
                def section(name: String, rs: List[SymbolRef]): Option[List[RefOut]] =
                  Option.when(want(name) && rs.nonEmpty)(rs.map(RefOut.from(_, detailed)))
                Lookup.Found(
                  ClassHierarchyResult(
                    symbol = symbol.value,
                    name = h.displayName,
                    layer = m.map(_.combined.layer),
                    centrality = m.map(s => round3(s.combined.centrality)),
                    inCycle = m.flatMap(s => Option.when(s.combined.inCycle)(true)),
                    parents = section("parents", h.parents),
                    linearization = section("linearization", h.linearization),
                    knownSubtypes = section("knownSubtypes", h.knownSubtypes)
                  )
                )
          }
        }
      ),
      toolDef(
        TypedTool.of[FindOverloadsArgs, Lookup[FindOverloadsResult]](
          "find_overloads",
          "All overloads sharing a name and owner with the given method (they differ only by the `(+N)` " +
            "disambiguator in the symbol), plus same-named methods inherited from parent types " +
            "(`inheritedOverloads`, each suffixed `(from <Parent>)`). Pass any one overload's symbol, " +
            "or a file path — a file defining exactly one method returns its overloads; several " +
            "methods return `{ candidates }` to re-call with one."
        ) { a =>
          ToolResults.lookup(SymbolResolution.methodSymbol(az, root, a.symbol)) { symbol =>
            val o = az.symbols.findOverloads(symbol)
            Lookup.Found(
              FindOverloadsResult(
                name = o.name,
                overloads = o.overloads.toList.map(_.rendered),
                inheritedOverloads = Option.when(o.inheritedOverloads.nonEmpty)(
                  o.inheritedOverloads.toList.map(_.rendered)
                )
              )
            )
          }
        }
      ),
      toolDef(
        TypedTool.of[MembersArgs, Lookup[MembersOut]](
          "members",
          "Members a type declares versus those it inherits through its linearization (a member " +
            "re-declared locally counts as declared). Scope with `pathFilter` (glob on a member's " +
            "definition uri); trim with `include` (subset of [\"declared\",\"inherited\"]). Accepts a " +
            "symbol OR a file path; a file defining several types returns `{ candidates }` to re-call " +
            "with one."
        ) { a =>
          ToolResults.lookup(SymbolResolution.typeSymbol(az, root, a.symbol)) { symbol =>
            val detailed = a.detailed.getOrElse(false)
            val want = includeWant(a.include)
            az.symbols.members(symbol, a.pathFilter) match
              case None    => Lookup.Missing(symbol.value)
              case Some(m) =>
                Lookup.Found(
                  MembersOut(
                    symbol = symbol.value,
                    name = m.displayName,
                    declared = Option.when(want("declared") && m.declared.nonEmpty)(
                      m.declared.toList.map(mi =>
                        if detailed then NameOr.Full(MemberOut.detailed(mi))
                        else NameOr.Name(mi.displayName)
                      )
                    ),
                    inherited = Option.when(want("inherited") && m.inherited.nonEmpty)(
                      m.inherited.toList.map(mi =>
                        if detailed then MemberOut.detailed(mi) else MemberOut.brief(mi)
                      )
                    )
                  )
                )
          }
        }
      ),
      toolDef(
        TypedTool.of[TypeAtPositionArgs, Presence[PcFallback[PositionHit]]](
          "type_at_position",
          "The most specific symbol and its type at a 0-based (line, character) in a document — also the " +
            "way to turn a source location into a symbol string for the other tools. Pass `source` with " +
            "the file's CURRENT text to resolve against a buffer edited since — or never — compiled: the " +
            "presentation compiler regenerates SemanticDB in memory, error-tolerant. Without `source` it " +
            "reads the last compiled SemanticDB, and falls back to the presentation compiler for a file " +
            "that exists on disk but was never compiled into the index (marked `pcFallback`). (`source` " +
            "needs the server started with a classpath.)"
        ) { a =>
          // PC-only category: a position in one file is fully answered by the PC's regenerated document,
          // so with `source` we query THAT alone — not an overlay on the (stale-for-this-file) disk
          // index. `uri` is the index-form (relative) key; the PC needs the absolute on-disk path.
          // Without `source`, the compiled index answers when it has the file; an on-disk-but-unindexed
          // file falls back to the PC automatically (marking the answer `pcFallback`).
          for
            uri <- DocumentUri.from(a.uri).left.map(ToolFailure(_))
            pos <- SourcePosition.from(a.line, a.character).left.map(ToolFailure(_))
          yield
            val (engine, pcFallback) = a.source match
              case Some(src) =>
                (az.bufferOnly(root.resolve(uri.value).toUri, src, uri.value).getOrElse(az), false)
              case None => outlineEngine(az, root, uri)
            val hint = Option.when(pcFallback)(PcFallback.hint(uri.value))
            engine.symbols
              .typeAtPosition(uri, pos)
              .fold[Presence[PcFallback[PositionHit]]](Presence.Absent)(t =>
                Presence.Found(PcFallback.of(PositionHit(t.symbol, t.displayName, t.tpe), hint))
              )
        }
      ),
      toolDef(
        TypedTool.of[ResolveReferencesArgs, ResolveReferencesResult](
          "resolve_references",
          "Every name the given LINE RANGES of the given files refer to, and whether it resolves — " +
            "the deterministic check for hallucinated symbols. Each row carries the name as written, " +
            "its `kind` (type/term/method/package) and `role` (use/definition), and either " +
            "`resolved: true` with the SemanticDB `symbol` and its `origin` (`project` when this " +
            "index defines it, `stdlib` for scala/java, `classpath` otherwise) or `resolved: false` " +
            "with deterministic near-miss `suggestions`. A suggestion is drawn only from symbols the " +
            "project index or the buffer's own occurrences already know, so a typo of an otherwise " +
            "unused stdlib name may come back with no suggestion; suggestions are also not " +
            "restricted to the unresolved name's own owner, so unrelated owners' near-misses can " +
            "appear beside the right one. `ranges` are [startLine, " +
            "endLineExclusive], 0-based, as `git diff -U0` yields; an empty list means the whole " +
            "file, and a reference outside every range never appears. Pass `source` with the file's " +
            "CURRENT text (uncompiled is fine); without it the on-disk file is read and the result is " +
            "marked `pcFallback`. Needs the server started with a classpath. Policy — which symbols a " +
            "module MAY use — is the caller's, never this tool's. " +
            "BLIND SPOT: a few names carry no compiler occurrence and are therefore not checked at " +
            "all (they are absent from `references` rather than reported unresolved) — an " +
            "annotation on a type ascription (`(x: @unchecked)`), and, in the one shape " +
            "`val w: T = (x: @unchecked) match { ... }` — an annotated ascription as the scrutinee " +
            "of a match that is the whole right-hand side of a val/var — that statement's declared " +
            "type and the binders its right-hand side introduces. Any other placement of the " +
            "ascription is checked normally. A missing name spelled like one of those is not reported; " +
            "the surrounding signature and the rest of the right-hand side still are. " +
            "OUTPUT: `files` holds one entry per requested file, in one of three shapes — " +
            "(a) {uri, references, omitted} (the normal answer, no `error` key; `pcFallback: true` is " +
            "added when the text came from disk and the file is not indexed), " +
            "(b) {uri, error: \"no presentation compiler\"} with NO `references`/`omitted` key, " +
            "(c) {uri, references: [], omitted: 0, error: \"no source: …\"}. Rows omit `symbol` and " +
            "`origin` when absent (an unresolved name), so parse " +
            "defensively. At most 200 rows per file: UNRESOLVED rows are never dropped, resolved " +
            "ones fill what is left in source order, and `omitted` counts only the resolved rows " +
            "that did not fit."
        ) { a =>
          if a.files.isEmpty then
            Left(
              ToolFailure("resolve_references: `files` must hold at least one {uri, ranges} object")
            )
          else
            a.files
              .traverse(entry =>
                DocumentUri.from(entry.uri).left.map(ToolFailure(_)).map { uri =>
                  val file = root.resolve(uri.value)
                  val (code, fromDisk) = entry.source match
                    case Some(src) => (Some(src), false)
                    case None      => (SourceContext.readFileText(file), true)
                  // Distinguish "no PC backend at all" from "this one file has no source": a missing
                  // backend is the whole call's problem (surfaced as the no-classpath error below),
                  // not a per-file detail, so probe it even without real text.
                  az.symbols
                    .resolveReferences(file.toUri, code.getOrElse(""), uri.value, entry.rangePairs)
                    .fold(FileReferencesAnswer.noPresentationCompiler(uri.value))(res =>
                      FileReferencesAnswer.Checked(
                        code.fold[PcFallback[FileReferences]](
                          PcFallback
                            .Plain(FileReferences(uri.value, Nil, 0, Some(noSourceError(uri))))
                        ) { _ =>
                          val unindexed = fromDisk && !az.isDocumentIndexed(uri)
                          PcFallback.of(
                            res,
                            Option.when(unindexed)(PcFallback.hint(uri.value))
                          )
                        }
                      )
                    )
                }
              )
              .flatMap(answers =>
                if answers.exists(_.checked) then Right(ResolveReferencesResult(answers))
                else
                  Left(
                    ToolFailure(
                      "resolve_references needs the presentation compiler: start the server with a " +
                        "classpath (see README → classpath)"
                    )
                  )
              )
        }
      )
    )

  /** The analyzer that can answer about `uri`: the compiled index when it holds the document,
    * otherwise a PC-only typecheck of the on-disk text (see [[SourceContext.unindexedFallback]]:
    * file must exist AND a PC backend must be available). The `usedPcFallback` flag tells the
    * caller to mark the answer as PC-derived.
    */
  private def outlineEngine(
      az: Analyzer,
      root: java.nio.file.Path,
      uri: DocumentUri
  ): (Analyzer, Boolean) =
    SourceContext.unindexedFallback(az.ctx, root, uri).fold((az, false))(c => (Analyzer(c), true))

  /** Which sections to return: all when `include` is absent, else exactly the listed ones. */
  private def includeWant(include: Option[List[String]]): String => Boolean =
    val wanted = include.map(_.toSet)
    section => wanted.forall(_.contains(section))
