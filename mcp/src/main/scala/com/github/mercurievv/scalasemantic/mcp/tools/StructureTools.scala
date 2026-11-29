package com.github.mercurievv.scalasemantic.mcp
package tools

import com.github.mercurievv.scalasemantic.analysis.Analyzer
import com.github.mercurievv.scalasemantic.analysis.structure.ContractClauses
import com.github.mercurievv.scalasemantic.analysis.structure.LiteralTokens
import com.github.mercurievv.scalasemantic.analysis.source.*
import com.github.mercurievv.scalasemantic.model.*
import com.github.mercurievv.scalasemantic.model.ContractResult
import com.github.mercurievv.scalasemantic.model.FileContracts
import com.github.mercurievv.scalasemantic.model.InputTypes.*
import com.github.mercurievv.scalasemantic.wire.AnalysisCodecs.given
import com.github.mercurievv.scalasemantic.wire.api
import com.github.mercurievv.scalasemantic.wire.api.*
import cats.syntax.all.*
import ToolResults.{toolDef, round3, noSourceError}

/** The structure tools: module/symbol dependency metrics and cycles, code duplication, and the
  * per-file literal, contract-clause and typed-hole views (engine side: `StructureService`).
  */
private[mcp] object StructureTools:

  def tools(az: Analyzer, root: java.nio.file.Path): List[Tool] =
    List(
      toolDef(
        TypedTool.of[LiteralTokensArgs, LiteralResult](
          "literal_tokens",
          "Every LITERAL in the given line ranges of the given files — the syntax fact behind a " +
            "memorisation check that compares production literals with test literals. Syntax only: " +
            "no presentation compiler and no classpath, so it answers wherever the file parses. " +
            "Each row carries `line`/`character` (0-based), `kind` (int/long/double/float/string/" +
            "char — booleans, null and () are never reported), `value` normalised so the same " +
            "literal written two ways compares equal (0x10 and 16 are both \"16\", 1_000 is " +
            "\"1000\", string escapes resolved; an interpolation contributes its literal parts), " +
            "and `enclosing` {kind, name, line}: the nearest enclosing def/val/var/object/class/" +
            "trait/enum/given (absent when none encloses it). `ranges` are [startLine, " +
            "endLineExclusive], 0-based; absent or empty means the whole file. Pass `source` for " +
            "the buffer's text, else the on-disk file is read. No policy: every literal is " +
            "returned, including 0 and 1. OUTPUT: `files` holds {uri, literals, omitted, error} " +
            "per requested file; `error` is absent on success, and names the problem (no source, " +
            "does not parse) with `literals` empty otherwise. At most 2000 literals per file, " +
            "`omitted` counting the rest."
        ) { a =>
          if a.files.isEmpty then
            Left(ToolFailure("literal_tokens: `files` must hold at least one {uri} object"))
          else
            a.files
              .traverse(entry =>
                DocumentUri.from(entry.uri).left.map(ToolFailure(_)).map { uri =>
                  entry.source.orElse(SourceContext.readFileText(root.resolve(uri.value))) match
                    case None    => FileLiterals(uri.value, Nil, 0, Some(noSourceError(uri)))
                    case Some(t) => LiteralTokens.forFile(uri.value, t, entry.rangePairs)
                }
              )
              .map(LiteralResult(_))
        }
      ),
      toolDef(
        TypedTool.of[ContractClausesArgs, ContractResult](
          "contract_clauses",
          "Every def's Stainless CONTRACT — its `require`, `ensuring` and `decreases` clauses — the " +
            "syntax fact behind a guard that keeps a human-owned contract from being edited by the " +
            "agent writing the body. Syntax only: no presentation compiler and no classpath. Clauses " +
            "are found where Stainless puts them: `require`/`decreases` count only as the first " +
            "statements of the body; `ensuring` counts as the outermost call on the body or on its " +
            "last expression (infix, `.ensuring(…)` or `.ensuring[T](…)`). " +
            "Each def carries `key` (owner path + name, e.g. `PureKernels.toPcm16`; defs sharing a key " +
            "get kind-marked owners — `class:K`, `trait:T`, `enum:E`, and `pkg:a` segments when the " +
            "file has several package blocks — then, if still shared, their typed parameter list, " +
            "e.g. `K.f(a: Int, b: String)` (an extension's receiver first), then `#1`, `#2`, … in " +
            "source order), `line` (0-based, the first annotation's line for an annotated def), " +
            "`requires` (list), " +
            "`ensuring` and `decreases` (each a clause, absent when there is none). A clause is {text, shape}: `shape` hashes " +
            "the clause's syntax tree, so reformatting keeps it and any edit to the clause changes " +
            "it. Only defs with at least one clause are listed. Pass `source` for the buffer's text, " +
            "else the on-disk file is read. OUTPUT: `files` holds {uri, defs, error} per requested " +
            "file; `error` is absent on success, and names the problem (no source, does not parse) " +
            "with `defs` empty otherwise."
        ) { a =>
          if a.files.isEmpty then
            Left(ToolFailure("contract_clauses: `files` must hold at least one {uri} object"))
          else
            a.files
              .traverse(entry =>
                DocumentUri.from(entry.uri).left.map(ToolFailure(_)).map { uri =>
                  entry.source.orElse(SourceContext.readFileText(root.resolve(uri.value))) match
                    case None    => FileContracts(uri.value, Nil, Some(noSourceError(uri)))
                    case Some(t) => ContractClauses.forFile(uri.value, t)
                }
              )
              .map(ContractResult(_))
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
          DocumentUri.from(a.uri).left.map(ToolFailure(_)).flatMap { uri =>
            val file = root.resolve(uri.value)
            // As for `type_at_position`: the pcFallback hint says the file has no compiled entry,
            // so it is only true for a disk read of a uri the index does not know.
            val (code, fromDisk) = a.source match
              case Some(src) => (Some(src), false)
              case None      => (SourceContext.readFileText(file), !az.isDocumentIndexed(uri))
            code match
              case None       => Right(OrNotFound.Missing(noSourceError(uri)))
              case Some(text) =>
                SourcePosition.from(a.line, a.character).left.map(ToolFailure(_)).flatMap { pos =>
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
      ),
      toolDef(
        TypedTool.of[StructureArgs, api.StructureResult](
          "structure",
          "Whole-project dependency metrics from the symbol graph — use to judge what matters and where " +
            "to start. Per in-project type: afferent coupling Ca (fan-in = how many depend on it), " +
            "efferent Ce (fan-out), instability Ce/(Ca+Ce) (0 = stable foundation, 1 = unstable leaf), " +
            "`layer` (longest dependency-chain depth: 0 = foundation, higher = built on deeper chains), " +
            "`centrality` (PageRank — importance weighted by who depends on it), and cycle membership. " +
            "Over five edge dimensions (extends, typeRef, memberType, call, implicit) + a combined overlay, with a " +
            "module rollup, `dependencies` (symbol-level edges among returned symbols with dimensions and " +
            "weight = number of semantic dependency observations collapsed into the edge), " +
            "and `moduleEdges` (the module coupling surface; edges marked CYCLE are mutual-dependency " +
            "violations). High centrality / Ca, low instability / layer = core to " +
            "understand first. A cyclic node shares its cycle's layer (intra-cycle order undefined) and " +
            "is marked `inCycle` — never given a faked layer."
        ) { a =>
          val res = az.structure.structure()
          for
            dim <- StructureDimension.from(a.dimension.getOrElse("")).left.map(ToolFailure(_))
            sortKey <- StructureSort.from(a.sort.getOrElse("")).left.map(ToolFailure(_))
            limit <- PositiveInt.from(a.limit.getOrElse(30), "limit").left.map(ToolFailure(_))
          yield
            val ranked = az.structure.rankedStructureSymbols(dim, sortKey, limit, a.pathFilter)
            val rankedSymbols = ranked.map(_._1.symbol).toSet
            api.StructureResult(
              dimension = dim.value,
              sort = sortKey.value,
              modules = res.modules.map(m =>
                StructureModule(
                  m.module,
                  m.typeCount,
                  m.layer,
                  m.afferent,
                  m.efferent,
                  round2(m.instability),
                  Option.when(m.inCycle)(true)
                )
              ),
              dependencies = res.dependencies
                .filter(e => rankedSymbols.contains(e.from) && rankedSymbols.contains(e.to))
                .map(e => StructureEdge(e.from, e.to, e.dimensions.toList, e.weight)),
              moduleEdges = Option.when(res.moduleEdges.nonEmpty)(
                res.moduleEdges.map(e =>
                  s"${e.from}->${e.to} (${e.weight})${if e.inCycle then " CYCLE" else ""}"
                )
              ),
              symbols = ranked.map((s, m) =>
                StructureSymbol(
                  symbol = s.symbol,
                  name = s.displayName,
                  module = s.module,
                  layer = m.layer,
                  ca = m.afferent,
                  ce = m.efferent,
                  instability = round2(m.instability),
                  centrality = round3(m.centrality),
                  inCycle = Option.when(m.inCycle)(true),
                  perDimension = Option.when(a.detailed.getOrElse(false))(
                    scala.collection.immutable.ListMap.from(
                      s.perDimension.toList
                        .sortBy(_._1)
                        .map((d, dm) =>
                          d -> api
                            .DimensionMetrics(dm.afferent, dm.efferent, round2(dm.instability))
                        )
                    )
                  )
                )
              ),
              cycles = Option.when(res.cycles.nonEmpty)(
                res.cycles.map(c => StructureCycle(c.dimension, c.members.toList))
              ),
              mermaid = Option.when(a.graph.getOrElse(false))(structureMermaid(res.moduleEdges))
            )
        }
      ),
      toolDef(
        TypedTool.of[SmartCodeDuplicationsArgs, api.DuplicationsResult](
          "smart_code_duplications",
          "Analyze code duplications (clones) across the project or scoped by path. Normalizes ASTs " +
            "by abstracting over variable/internal names, literal values, and types, reporting identical " +
            "structures. Excludes nested blocks that are already reported as part of a larger clone group. " +
            "Pass `showSource: true` to also get the duplicated source lines for every occurrence " +
            "(as a `groupsSource` field), gutter-numbered like `annotated_source`'s `plain` format."
        ) { a =>
          PositiveInt.from(a.minSize.getOrElse(15), "minSize").left.map(ToolFailure(_)).map {
            minSize =>
              val res = az.structure.analyzeDuplications(root, minSize, a.pathFilter)
              api.DuplicationsResult.of(
                res.groups,
                Option.when(a.showSource.getOrElse(false))(l =>
                  SourceContext.sourceSnippet(root, l).getOrElse("")
                )
              )
          }
        }
      )
    )

  /** Sanitize a module name into a mermaid-safe node id (alphanumerics, `_`, `-` only). */
  private def mermaidNodeId(module: String): String =
    module.replaceAll("[^A-Za-z0-9_-]", "_")

  /** Render `structure`'s `moduleEdges` as a `graph TD` mermaid diagram: one line per edge,
    * labelled with the weight when > 1 and `CYCLE` when the edge is part of a module-level
    * dependency cycle.
    */
  private def structureMermaid(edges: List[ModuleEdge]): String =
    val lines = edges.map { e =>
      val from = mermaidNodeId(e.from)
      val to = mermaidNodeId(e.to)
      if e.inCycle then s"  $from -->|CYCLE| $to"
      else if e.weight > 1 then s"  $from -->|${e.weight}| $to"
      else s"  $from --> $to"
    }
    ("graph TD" :: lines).mkString("\n")

  private def round2(d: Double): Double = math.round(d * 100.0) / 100.0
