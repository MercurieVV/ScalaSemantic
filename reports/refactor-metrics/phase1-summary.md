# Phase 1 refactor metrics summary

Branch `refactor/modularity`. Baseline: `reports/refactor-metrics/baseline.json` (94ef69a) and
`reports/llm-judge/baseline.json`. Phase 1: `reports/refactor-metrics/phase1.json` and
`reports/llm-judge/phase1.json`, measured at fdc8105 (2026-11-29). Orphan `*.semanticdb` check under `out/`
before the run found 0 orphans.

Commands:
`./mill mcp.test.runMain com.github.mercurievv.scalasemantic.architecture.RefactorMetrics phase1`,
`scala-cli run scripts/llm-judge/run-judges.sc -- --label phase1 --runs 3 --judges claude,gemini`,
`./mill -k __.test`, `./mill compatGoldenAll`.

## Code metrics (M1–M15)

| # | Metric | Baseline | Phase 1 | Target | Status |
|---|---|---|---|---|---|
| M1 | Max lines per main file | 2579 (McpTools.scala) | 563 (LauncherGuardHook.scala) | ≤ 600 | met (ratchet says 562, see below) |
| M2 | Main files > 400 lines | 8 | 5: LauncherGuardHook 563, Models 525\*, ToolArgs 443\*, McpServer 439, HoleContext 420 | ≤ 2, data-model files exempt | not met: 3 non-data files (\* = pure data-model files) |
| M3 | Forbidden module edges / refs | 2 edges (mcp→core, mcp→pc) / 4 refs | 0 / 0 | 0 | met |
| M4 | Module cycles; max main SCC | 0; 1 | 0; 1 (singletons only) | 0 / 0 | met |
| M5 | Max layer depth | 12 | 11 | ≤ 8, no rise per PR | not met (improved, no rise) |
| M6 | Max efferent Ce (non-codec) | 45 (Analyzer#) | 21 | ≤ 15 | not met (improved) |
| M6a | Max hub Ca×Ce | 315 | 99 | ≤ 150 | met |
| M6b | Module cohesion | domain .61, mcp .81, wire .58, analysis .32, pc .29, core .02, launcher 1.0 (old definition) | 1.0 in every module (current definition) | ≥ baseline; analysis, mcp +20% | met on the current definition. The definition changed twice with user approval (outgoing-only, 2f4b9e7; allowed edges not counted, 0e0e2dc), so baseline and phase 1 numbers are not directly comparable |
| M6c | Distance from main sequence D | core 1.0, pc .67, wire .45, analysis .25, mcp 0, launcher .82, domain .99 | core 1.0, pc .50, wire .43, analysis .25, mcp 0, launcher .82, domain .98 | core ≤ 0.3; no module worsens (domain, wire exempt) | partly met: no module worsened; core still 1.0 (concrete SemanticIndex; the SemanticIndexLoader seam is Phase 2) |
| M6d | Custom infra in top-10 centrality | J., J.V# | none | none | met |
| M6e | Cross-module implicit edges outside wire | not measured separately | not measured separately | none new | not measured (no RefactorMetrics counter) |
| M7 | Max public members per type | not baselined in Phase 0 | not measured | ≤ 25 | no data |
| M8 | `J.`/`JOps.` uses | 350 | 0 | 0 | met |
| M9 | Clone groups / cross-module | 13 / 2 | 1 / 0 | ≤ 3, 0 cross-module | met |
| M10 | Global mutable state | 8 | 7 | 0 (Phase 2) | Phase 2 |
| M11 | throw / null / try+Try | 4 / 20 / 25 | 4 / 20 / 21 | 0 / interop / interop (Phase 3) | Phase 3 (counts include comments, gate item (a)) |
| M12 | Wartremover warnings | not baselined | not measured | 0 new | no data |
| M13 | Response size, golden corpus (approx tokens) | 12245 over 40 goldens | 12245; goldens byte-identical to base 94ef69a | ≤ baseline per tool | met |
| M14 | Tests + compatGoldenAll | green | 1019 tests, 1 failure: `ArchitectureSuite` "no metric worse than ratchet" (maxFileLines 563 vs 562); compatGoldenAll clean | green | not met: ratchet off by one, see below |
| M15 | Latency | not baselined | not measured | ≤ +10% | no data |

**Ratchet off by one.** fdc8105 set `maxFileLines` to 562, but LauncherGuardHook.scala has 563 lines at both
e8360b5 and HEAD. RefactorMetrics and ArchitectureSuite both report 563. Either the ratchet goes back to 563 or the
file loses one line. This is a controller-owned gate file, so it was not edited here.

## LLM judges (J1–J6)

Judges: Claude (claude-sonnet-5-5), 3 runs per item, median. **Gemini skipped**: the `agy` probe returned
`RESOURCE_EXHAUSTED (code 429): Individual quota reached ... Resets in 120h45m`. It was not retried, and the baseline
has no Gemini data either.

Sample: the 12 baseline files. Four of them no longer exist, so their successors are judged in their place
(`scripts/llm-judge/sample.json` → `phase1Successors`): McpTools → tools/SymbolTools, Mcp → protocol/McpServer,
AnalyzerHelpers → symbols/SymbolQueries, J → protocol/JsonRpc. The J6 key
(`navigation-questions.json`) was updated to the Phase 1 locations, as the spec asks ("updated per phase").

| Prompt | Mean of medians, baseline → phase 1 | Files ≤ 2, baseline → phase 1 |
|---|---|---|
| J1 cohesion | 3.00 → 3.33 | 4 → 2 |
| J2 abstraction level | 3.33 → 3.67 | 3 → 1 |
| J3 reinvented library code | 2.92 → 3.17 | 4 → 3 |
| J4 semantic duplication (7 modules) | 2.43 → 2.29 | — |
| J5 naming | 3.33 → 3.75 | 0 → 0 |
| J6 navigation | 10/10 correct, 56 tool calls, 1645744 tokens | 10/10 correct, 54 tool calls, 1814533 tokens (+10.3%) |

J6 target: accuracy ≥ baseline (met), tokens −30% (not met: +10%). With one run per question, per-question variance
is large. pc-classpath went from 182k to 332k tokens, because the per-file classpath now sits behind
`ResolvedClasspath` in `pc.classpath`, one hop further from the mcp tool.

### Per item (median, baseline → phase 1)

| J | Item | Base | Phase 1 | Δ |
|---|---|---|---|---|
| J1 | Analyzer.scala | 2 | 4 | +2 |
| J1 | SymbolQueries.scala (was AnalyzerHelpers.scala) | 1 | 2 | +1 |
| J1 | SemanticIndex.scala | 3 | 3 | 0 |
| J1 | InputTypes.scala | 3 | 3 | 0 |
| J1 | Models.scala | 4 | 3 | -1 |
| J1 | OutputSchema.scala | 3 | 3 | 0 |
| J1 | TypedTool.scala | 4 | 4 | 0 |
| J1 | JsonRpc.scala (was J.scala) | 4 | 4 | 0 |
| J1 | McpServer.scala (was Mcp.scala) | 2 | 2 | 0 |
| J1 | SymbolTools.scala (was McpTools.scala) | 2 | 4 | +2 |
| J1 | PresentationCompilerBackend.scala | 4 | 4 | 0 |
| J1 | ToolArgs.scala | 4 | 4 | 0 |
| J2 | Analyzer.scala | 2 | 5 | +3 |
| J2 | SymbolQueries.scala (was AnalyzerHelpers.scala) | 3 | 4 | +1 |
| J2 | SemanticIndex.scala | 3 | 3 | 0 |
| J2 | InputTypes.scala | 4 | 4 | 0 |
| J2 | Models.scala | 5 | 4 | -1 |
| J2 | OutputSchema.scala | 3 | 3 | 0 |
| J2 | TypedTool.scala | 3 | 4 | +1 |
| J2 | JsonRpc.scala (was J.scala) | 4 | 4 | 0 |
| J2 | McpServer.scala (was Mcp.scala) | 2 | 3 | +1 |
| J2 | SymbolTools.scala (was McpTools.scala) | 2 | 2 | 0 |
| J2 | PresentationCompilerBackend.scala | 4 | 4 | 0 |
| J2 | ToolArgs.scala | 5 | 4 | -1 |
| J3 | Analyzer.scala | 3 | 4 | +1 |
| J3 | SymbolQueries.scala (was AnalyzerHelpers.scala) | 3 | 3 | 0 |
| J3 | SemanticIndex.scala | 3 | 3 | 0 |
| J3 | InputTypes.scala | 4 | 4 | 0 |
| J3 | Models.scala | 2 | 2 | 0 |
| J3 | OutputSchema.scala | 4 | 4 | 0 |
| J3 | TypedTool.scala | 4 | 3 | -1 |
| J3 | JsonRpc.scala (was J.scala) | 3 | 4 | +1 |
| J3 | McpServer.scala (was Mcp.scala) | 2 | 2 | 0 |
| J3 | SymbolTools.scala (was McpTools.scala) | 2 | 4 | +2 |
| J3 | PresentationCompilerBackend.scala | 3 | 3 | 0 |
| J3 | ToolArgs.scala | 2 | 2 | 0 |
| J5 | Analyzer.scala | 3 | 4 | +1 |
| J5 | SymbolQueries.scala (was AnalyzerHelpers.scala) | 3 | 4 | +1 |
| J5 | SemanticIndex.scala | 4 | 4 | 0 |
| J5 | InputTypes.scala | 3 | 3 | 0 |
| J5 | Models.scala | 4 | 4 | 0 |
| J5 | OutputSchema.scala | 3 | 3 | 0 |
| J5 | TypedTool.scala | 3 | 4 | +1 |
| J5 | JsonRpc.scala (was J.scala) | 4 | 4 | 0 |
| J5 | McpServer.scala (was Mcp.scala) | 3 | 3 | 0 |
| J5 | SymbolTools.scala (was McpTools.scala) | 3 | 4 | +1 |
| J5 | PresentationCompilerBackend.scala | 4 | 4 | 0 |
| J5 | ToolArgs.scala | 3 | 4 | +1 |
| J4 | analysis | 2 | 2 | 0 |
| J4 | core | 4 | 3 | -1 |
| J4 | domain | 2 | 2 | 0 |
| J4 | launcher | 2 | 2 | 0 |
| J4 | mcp | 2 | 2 | 0 |
| J4 | pc | 3 | 3 | 0 |
| J4 | wire | 2 | 2 | 0 |

### Drops of 1 or more, explained

| Item | Δ | Cause | Action |
|---|---|---|---|
| J1 Models.scala | 4 → 3 | Task 6 added `ResolutionError` with `message`/`phrase` (lines 73-94): user-facing error text in `domain` that re-parses the query with `InputTypes.SemanticDbSymbol`. All 3 runs flag it as belonging in mcp or wire. | Real. Deferred to Phase 3: move the rendering next to the `ToolError` ADT (mcp) or into a wire projection |
| J2 Models.scala | 5 → 4 | Same `ResolutionError.message`: message formatting mixed with query re-parsing (lines 78-85). | Same as above |
| J2 ToolArgs.scala | 5 → 4 | Task 5 added `ViewOpts.viewOptions` (lines 193-201). It compares `docs == "strip"` on the raw string, while its siblings parse into `SourceFormat`/`SourceDetail`. | Real, small. Phase 3: add a `DocsMode` enum with `.from` |
| J3 TypedTool.scala | 4 → 3 | A typed `Either[ToolFailure, _]` is collapsed into `sys.error` for the server to catch (lines 40-51), and logging reads the global `ServerState.log`. | Real. Planned: Phase 2 (logger/state into `Ref`) and Phase 3 (`ToolError` ADT, handler returns `Either`) |
| J4 core | 4 → 3 | core/src/main is unchanged since 94ef69a. The findings are identical (semanticdb file enumeration repeated); the runs went from 4,4,4 to 3,3,4. | Judge noise, no code change |

No file scores ≤ 2 that scored higher before. The files at ≤ 2 are McpServer (J1, J3), SymbolQueries (J1),
SymbolTools (J2), Models (J3), ToolArgs (J3).

## Pending gate decisions (user)

These have not been decided. None of them was applied.
- (a) Comment-free counters for nulls/throws/tries: strip comments or tokenize, then re-baseline.
- (b) ArchitectureSuite "no forbidden module edges" test, plus `compositionRoots = Set(Main.)`.
- (c) A SemanticDB-occurrence boundary scan for core/pc/launcher symbols in mcp/src/main outside Main. It closes the
  nested-type blind spot (`SemanticIndex.Coverage`/`Fingerprint`).
- (d) No `io.circe` in analysis (circe reaches analysis's classpath through pc's mvnDeps).
- (e) ArchitectureSuite "no main file > 600 lines".
- (f) ArchitectureSuite clones test (cloneGroups ≤ 1, crossModuleClones 0).
- Proposal: stop counting objects/companions as concrete types in `mainSequenceDistance`.
- New: fix the `maxFileLines` ratchet off-by-one (562 vs the measured 563).
