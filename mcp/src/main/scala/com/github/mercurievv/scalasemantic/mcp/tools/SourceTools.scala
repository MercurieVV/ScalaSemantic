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

import ToolResults.{toolDef, noSourceError, toolFailure}

/** The source-reading tools: a file's outline, its enriched text, a definition's source, the code
  * around a position or symbol, text search, batched ranges and the typed-hole context at a
  * position (engine side: `SourceService`).
  */
private[mcp] object SourceTools:

  def tools(az: Analyzer, root: java.nio.file.Path): List[Tool] =
    List(
      toolDef(
        TypedTool.of[DocumentOutlineArgs, FileAnswer[DocumentOutlineResult]](
          "document_outline",
          "USE INSTEAD OF reading a whole file. A structural map of a Scala file: its types and members " +
            "nested by scope, each with kind, 0-based definition line, and a signature rendered from the " +
            "compiler (explicit implicit/using params, real resolved types — not the source's inferred " +
            "text). Use it to survey a file's API and locate where to edit without reading the source. " +
            "On a large file, narrow it with `query` (display-name substring, same matching as " +
            "find_symbol), `symbol`, `kind` and `maxDepth` — by default the enclosing scopes of a " +
            "match come back as context, so you see where it lives. Pass `source` (the file's CURRENT " +
            "text) to outline a buffer edited since — or never — compiled, instead of the last " +
            "compiled SemanticDB. Without `source`, a file that exists on disk but has no compiled " +
            "SemanticDB entry falls back to the presentation compiler automatically (marked " +
            "`pcFallback`). (The server must have been started with a classpath for `source` to " +
            "take effect.)"
        ) { a =>
          // PC-only category: an outline is a single-file structural question, so the buffer is
          // queried on its own rather than overlaid on the whole index. With `source`, the given
          // text is authoritative (liveSource). Without it, the compiled index answers when it has
          // the file; an on-disk-but-unindexed file falls back to the PC automatically (pcFallback),
          // so a never-compiled file still outlines instead of a bare `found: false`.
          val maxDepthArg: Either[String, Option[Int]] =
            a.maxDepth.fold(Right(None))(d =>
              PositiveInt.from(d, "maxDepth").map(p => Some(p.value))
            )
          (for
            uri <- DocumentUri.from(a.uri)
            maxDepth <- maxDepthArg
          yield
            val explicit =
              a.source.flatMap(src => az.bufferOnly(root.resolve(uri.value).toUri, src, uri.value))
            val autoFallback =
              if explicit.isDefined then None
              else az.unindexedFallback(root, uri)
            val engine = explicit.orElse(autoFallback).getOrElse(az)
            val hint = autoFallback.map(_ => PcFallback.hint(uri.value))
            val narrowed =
              a.query.nonEmpty || a.symbol.nonEmpty || a.kind.nonEmpty || maxDepth.nonEmpty
            engine.source.outlineFiltered(
              uri,
              a.query,
              a.symbol,
              a.includeParents.getOrElse(true),
              maxDepth,
              a.kind
            ) match
              case None          => FileAnswer.missing(uri.value, hint)
              case Some(entries) =>
                FileAnswer.Found(
                  DocumentOutlineResult.of(uri.value, explicit.isDefined, narrowed, entries, hint)
                )
          ).toolFailure
        }
      ),
      toolDef(
        TypedTool.of[AnnotatedSourceArgs, FileAnswer[SourceAccess]](
          "annotated_source",
          "READ A SCALA FILE THIS WAY — use instead of cat/head/sed/Read for *.scala. Returns the file's " +
            "source with the compiler's invisible insertions made explicit inline: the implicit " +
            "arguments & conversions it synthesised, the type arguments it inferred, and the inferred " +
            "result/value type of every definition the source left unascribed. Each note is appended to " +
            "its line after `⟹`, self-anchored to the call it applies to (e.g. `a.map[String]`, " +
            "`(using Show[A])`); lines are 1-based. The answer carries `staleIndex`: true when the " +
            "file has changed since the compile these annotations come from — the source text is " +
            "always current, but a note may then describe code the file no longer contains, so " +
            "recompile and call refresh_workspace before trusting one. The field is absent when the " +
            "index records no digest for the file and the question cannot be answered. " +
            "A plain text read MISSES all of this — this shows what the compiler actually sees. Pass " +
            "`annotationsOnly` to get just the annotated lines. Pick the `format` for your need: " +
            "`annotated` (default, densest — gutter + `⟹` notes, NOT valid Scala), `compilable` (notes as " +
            "`// ⟹` comments, no gutter — valid pasteable Scala), `plain` (the raw file, no notes), or " +
            "`diff` (a unified diff from the source as written to the enriched view — `+` lines are the " +
            "compiler's insertions, render green/red in any diff viewer). In " +
            "`annotated`/`plain` the gutter is a READ-ONLY view: never paste it into code; edit the real " +
            "file at `uri` (gutter numbers map 1:1). Pass `sentinel` to make notes machine-strippable: " +
            "each becomes a `/*SEM:...:SEM*/` block comment at the end of its line instead of a `⟹` note, " +
            "removable via `SourceSentinel.strip` without touching any real comment on the line. WRITE " +
            "MODE: pass `write` (the file's edited full text, typically read here with `sentinel=on`, " +
            "then edited) to persist it to `uri` instead of reading — every `/*SEM:...:SEM*/` block is " +
            "stripped before the file is saved, so the annotations never reach disk. LEAVE THE " +
            "`/*SEM:...:SEM*/` BLOCKS IN THE TEXT YOU SEND: removing them yourself is extra editing of " +
            "lines you did not mean to touch (and of real comments sharing those lines) for no gain — " +
            "the server strips them, exactly and only them. Send the buffer back as you read it, with " +
            "your edit applied and nothing else changed. The write " +
            "answers with a `diff`: a unified diff of what the file said on disk against what was " +
            "just written (both in stripped form, so it shows your edit, not the annotations), " +
            "plus `changed` — false when the write was a no-op. Pass `baseHash` " +
            "(the `sha256` field from an earlier read of this `uri`) to reject the write if the file " +
            "changed on disk since — omit it only when you accept overwriting a concurrent change."
        ) { a =>
          DocumentUri.from(a.uri).toolFailure.flatMap { uri =>
            val file = root.resolve(uri.value)
            if !java.nio.file.Files.isRegularFile(file) then Right(FileAnswer.missing(uri.value))
            else
              a.write match
                case Some(edited) =>
                  val previousBytes = java.nio.file.Files.readAllBytes(file).nn
                  val currentHash = Digests.sha256Hex(previousBytes)
                  val baseHash = a.baseHash.getOrElse("")
                  // What the file said before this call, in the same stripped form the write
                  // persists, so the diff shows the agent's edit and never the annotations.
                  val previous =
                    new String(previousBytes, java.nio.charset.StandardCharsets.UTF_8).nn
                  val stripped =
                    SourceSentinel.strip(edited.split("\n", -1).toIndexedSeq).mkString("\n")
                  if baseHash.nonEmpty && baseHash != currentHash then
                    Left(
                      ToolFailure(
                        s"annotated_source write rejected: '${uri.value}' changed on disk since " +
                          "baseHash was read (concurrent edit) — read it again and retry"
                      )
                    )
                  else if RangeRendering.carriesRenderedAnnotations(stripped, previous) then
                    Left(
                      ToolFailure(
                        s"annotated_source write rejected: '${uri.value}' still carries rendered " +
                          "annotations — `⟹` notes (more `⟹` than the file on disk holds) or the " +
                          "read-only line-number gutter. Only `/*SEM:...:SEM*/` blocks are " +
                          "strippable, so writing this would persist the annotations into the source. " +
                          "Re-read with format=\"compilable\", sentinel=true and edit that buffer."
                      )
                    )
                  else
                    val strippedBytes =
                      stripped.getBytes(java.nio.charset.StandardCharsets.UTF_8).nn
                    val _ = java.nio.file.Files.write(file, strippedBytes)
                    val diff = SourceDiff.unified(
                      uri.value,
                      previous.split("\n", -1).toIndexedSeq,
                      stripped.split("\n", -1).toIndexedSeq
                    )
                    Right(
                      FileAnswer.Found(
                        SourceAccess.Written(
                          SourceWriteResult(
                            uri = uri.value,
                            written = true,
                            bytesWritten = strippedBytes.length,
                            sha256 = Digests.sha256Hex(strippedBytes),
                            changed = diff.nonEmpty,
                            diff = diff
                          )
                        )
                      )
                    )
                case _ =>
                  Right(
                    RangeRendering
                      .renderFile(az, root, uri, a.viewOptions)
                      .fold(FileAnswer.missing(uri.value))(f =>
                        FileAnswer.Found(SourceAccess.Read(SourceViewResult.from(f)))
                      )
                  )
          }
        }
      ),
      toolDef(
        TypedTool.of[SymbolSourceArgs, OrNotFound[FileAnswer[SourceViewResult]]](
          "symbol_source",
          "The source of ONE symbol's definition (a method's signature+body, a class's full body, a " +
            "val's initializer) — not the whole file. Accepts a SemanticDB symbol OR a friendlier " +
            "dotted FQN (`com.ollo.SuperClass.method()`, trailing `()` optional; an ambiguous FQN " +
            "resolves to the first same-named match and the result carries a `note`). Enriched " +
            "identically to `annotated_source` — same `format`/`annotationsOnly`/`symbols`/`docs`/" +
            "`detail` args and output shape — but the `source` is sliced to just the definition's " +
            "lines, with the gutter kept at the file's real (absolute) 1-based line numbers so callers " +
            "can jump straight to the real file."
        ) { a =>
          ToolResults.orNotFound(SymbolResolution.symbolOrFqn(az, a.symbol)) { (sym, note) =>
            az.source.symbolDefinitionRange(sym) match
              case None               => OrNotFound.Missing(a.symbol)
              case Some((uri, range)) =>
                OrNotFound.Found(
                  RangeRendering
                    .render(az, root, uri, range, a.viewOptions)
                    .fold(FileAnswer.missing(uri.value))(r =>
                      FileAnswer.Found(SourceViewResult.from(r).copy(note = note))
                    )
                )
          }
        }
      ),
      toolDef(
        TypedTool.of[SourceAroundPositionArgs, FileAnswer[SourceViewResult]](
          "source_around_position",
          "The enriched source of the definition ENCLOSING a source position — like `symbol_source` " +
            "but keyed by `file`+`line`+`column` (0-based) instead of a symbol, for when you have a " +
            "cursor position (e.g. from `type_at_position` or a stack trace) rather than a resolved " +
            "symbol. Resolves the innermost method/class/val body the position sits inside — a " +
            "reference at that position (a call, an argument) does NOT jump to the callee's own " +
            "definition, it stays anchored to whatever encloses the cursor. Falls back to a fixed " +
            "±15-line window (noted in `legend`) when no enclosing definition is found. Enriched " +
            "identically to `annotated_source` — same `format`/`annotationsOnly`/`symbols`/`docs`/" +
            "`detail` args and output shape — with the gutter kept at the file's real (absolute) " +
            "1-based line numbers."
        ) { a =>
          (for
            uri <- DocumentUri.from(a.file)
            position <- SourcePosition.from(a.line, a.column)
          yield
            def view(range: SourceRange, legendNote: String): FileAnswer[SourceViewResult] =
              RangeRendering
                .render(az, root, uri, range, a.viewOptions)
                .fold(FileAnswer.missing(uri.value)) { r =>
                  val v = SourceViewResult.from(r)
                  FileAnswer.Found(v.copy(legend = v.legend + legendNote))
                }
            az.source.enclosingDefinitionRange(uri, position) match
              case Some((_, range)) => view(range, "")
              case None             =>
                val file = root.resolve(uri.value)
                if !java.nio.file.Files.isRegularFile(file) then FileAnswer.missing(uri.value)
                else
                  val totalLines =
                    java.nio.file.Files.readString(file).split("\n", -1).length
                  val startLine = math.max(0, position.lineValue - 15)
                  val endLine = math.min(totalLines, position.lineValue + 16)
                  SourceRange.from(startLine, 0, math.max(endLine, startLine + 1), 0).toOption match
                    case None        => FileAnswer.missing(uri.value)
                    case Some(range) =>
                      view(
                        range,
                        " Fallback: no enclosing definition found at this position — showing a " +
                          "fixed ±15-line window around it instead."
                      )
          ).toolFailure
        }
      ),
      toolDef(
        TypedTool.of[SearchTextArgs, SearchTextResult](
          "search_text",
          "Scoped plain-text/regex search over `.scala` files under the project root — the sanctioned " +
            "in-MCP replacement for shelling out to grep/rg. SemanticDB carries no comment/trivia model, " +
            "so this is NOT symbol-aware: it does not resolve renames, re-exports, or inferred/implicit " +
            "uses, and can over-match comments/strings/unrelated identifiers, same as grep. Use " +
            "find_symbol/find_usages for identifiers; reach for this only for string literals, " +
            "comments, or other non-symbol text."
        ) { a =>
          val query = a.query
          val patternText =
            if a.regex.getOrElse(false) then query else java.util.regex.Pattern.quote(query)
          val flags =
            if a.caseSensitive.getOrElse(false) then 0 else java.util.regex.Pattern.CASE_INSENSITIVE
          for
            limit <- PositiveInt.from(a.limit.getOrElse(200), "limit").toolFailure
            pattern <-
              try Right(java.util.regex.Pattern.compile(patternText, flags))
              catch
                case e: java.util.regex.PatternSyntaxException =>
                  Left(ToolFailure(s"invalid regex '$query': ${e.getMessage}"))
          yield
            val hits = SourceContext
              .searchText(root, pattern, a.pathFilter, limit.value)
              .map(SearchHit.from)
            SearchTextResult(query, hits.size, hits)
        }
      ),
      toolDef(
        TypedTool.of[SourceRangesArgs, SourceRangesResult](
          "source_ranges",
          "Zoom in on exact line ranges across many files/symbols in ONE call, with the " +
            "compiler's inferred types/implicits woven directly into the code (not just noted " +
            "beside it). Use this when you already know which few line spans matter — e.g. after " +
            "`annotated_source` or `document_outline` pointed at them, or a diff/error message " +
            "named them — and want the full compiler-elaborated view of just those spans without " +
            "re-reading whole files. For a single symbol's full body instead, use `symbol_source`; " +
            "for a whole file, use `annotated_source`. HOW TO CALL: `query` is one or more " +
            "`target[range;range;...]` entries separated by `;`, where `target` is a file path " +
            "(with or without extension) or a dotted symbol name (e.g. `com.foo.Bar.method`), and " +
            "each `range` is `startLine-endLine`, 1-based and inclusive, counting from the top of " +
            "the file — the same numbers an editor or stack trace would show. Multiple ranges on " +
            "one target, and multiple targets, are both allowed in a single query. EXAMPLE: " +
            "`\"src/Foo.scala[10-20;30-40];com.bar.Baz[5-8]\"` inspects lines 10-20 and 30-40 of " +
            "Foo.scala plus lines 5-8 of wherever Baz is defined, in one response. OUTPUT: each " +
            "requested range comes back as real code, but every place the compiler silently filled " +
            "something in — an inferred type, an implicit argument, an implicit conversion, an " +
            "inferred type parameter — is inserted right into the text at the exact spot it " +
            "belongs, instead of a separate note far from where it applies. A target or range that " +
            "can't be resolved comes back with `found: false` and an `error` explaining why, " +
            "without failing the other targets in the same query."
        ) { a =>
          RangeSelector.parse(a.query).left.map(err => ToolFailure(s"source_ranges: $err")).map {
            entries =>
              val options = a.copy(detail = a.detail.orElse(Some("full"))).viewOptions
              // Every target answers for itself: one that does not resolve is a `found: false`
              // entry and never fails the others.
              val results = entries.flatMap { entry =>
                SymbolResolution
                  .rangeTarget(az, root, entry.target)
                  .fold(
                    e =>
                      List(
                        RangeAnswer.missing(
                          entry.target,
                          None,
                          ToolResults.unresolvedTarget(entry.target, e)
                        )
                      ),
                    (uri, _) =>
                      entry.ranges.map { lr =>
                        val requested = s"${lr.startLine}-${lr.endLine}"
                        SourceRange
                          .from(lr.startLine - 1, 0, lr.endLine, 0)
                          .fold(
                            err => RangeAnswer.missing(entry.target, Some(requested), err),
                            range =>
                              RangeRendering
                                .renderEnriched(az, root, uri, range, options)
                                .fold(
                                  RangeAnswer.missing(
                                    entry.target,
                                    Some(requested),
                                    s"'${uri.value}' has no such range"
                                  )
                                )(r =>
                                  RangeAnswer
                                    .slice(SourceViewResult.from(r), entry.target, requested)
                                )
                          )
                      }
                  )
              }
              SourceRangesResult(a.query, results)
          }
        }
      ),
      toolDef(
        TypedTool.of[HoleContextArgs, OrNotFound[PcFallback[HoleContextResult]]](
          "hole_context",
          "Typed-hole context: the type the compiler expects at a 0-based (line, character) — a `???` " +
            "or any expression — with `confidence` (`exact` when the enclosing code prescribes it, " +
            "`unconstrained` when nothing does, then no candidates are guessed), and what in reach " +
            "satisfies it: `bindings` (in-scope values that conform), `producers` (methods/companion " +
            "members whose result fits — `match` exact or shape), `givens` (instances the compiler would " +
            "pick) — every name is one you can write as-is at that position (qualified, e.g. " +
            "`cats.effect.IO.unit`, when the owner is not imported), plus " +
            "`types` (the expected type's definitions; project types carry an excerpt). Pass " +
            "`source` with the file's CURRENT text (uncompiled is fine); without it the on-disk file is " +
            "read (marked `pcFallback`). Needs the server started with a classpath. Use it one hole at a " +
            "time — see the typed-holes skill."
        ) { a =>
          DocumentUri.from(a.uri).toolFailure.flatMap { uri =>
            val file = root.resolve(uri.value)
            // As for `type_at_position`: the pcFallback hint says the file has no compiled entry,
            // so it is only true for a disk read of a uri the index does not know.
            val (code, fromDisk) = a.source match
              case Some(src) => (Some(src), false)
              case None      => (SourceContext.readFileText(file), !az.isDocumentIndexed(uri))
            code match
              case None       => Right(OrNotFound.Missing(noSourceError(uri)))
              case Some(text) =>
                SourcePosition.from(a.line, a.character).toolFailure.flatMap { pos =>
                  val offset = SourceContext.offsetOf(text, pos.lineValue, pos.characterValue)
                  az.source
                    .holeContext(root, file.toUri, text, uri.value, offset)
                    .toRight(
                      ToolFailure(
                        "hole_context needs the presentation compiler: start the server with a " +
                          "classpath (see README → classpath)"
                      )
                    )
                    .map(r =>
                      val hint = Option.when(fromDisk)(PcFallback.hint(uri.value))
                      OrNotFound.Found(PcFallback.of(r, hint))
                    )
                }
          }
        }
      )
    )
