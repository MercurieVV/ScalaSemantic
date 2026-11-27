# Modularity Refactor — Phase 0 + Phase 1 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Install the measurement harness, then restructure the code (no effect system yet) so each concern lives in its owning module, `J`/`JOps` are gone, and the god files are split — every step ratchet-gated by metrics.

**Architecture:** Phase 0 adds a metrics snapshot + ratchet suite (dogfooding `Analyzer.structure` / `analyzeDuplications`) and LLM-judge runners. Phase 1 splits `Analyzer`/`AnalyzerHelpers` into per-concern services under `analysis.*`, moves analysis logic out of `mcp`, types every tool output in `wire`, deletes `J`, moves classpath resolution to `pc`, and splits `McpTools.scala`/`Mcp.scala`. Phase 2 (cats-effect) and Phase 3 get their own plan once Phase 1 has fixed the service interfaces.

**Tech Stack:** Scala 3.8.4, Mill 1.1.7, scalameta SemanticDB 4.13.9, circe 0.14.17, tapir-core 1.13.33, munit 1.2.3, scala-cli (scripts).

**Spec:** `docs/superpowers/specs/2026-11-27-modularity-typelevel-refactor-design.md`

## Global Constraints

- Scala 3.8.4 / Mill 1.1.7; never use sbt.
- Nothing frozen: Scala API and wire output may change; every golden diff is reviewed in its PR.
- Response size per tool on the golden corpus must not grow (M13); information content unchanged.
- Allowed module edges: `pc→core`; `domain→∅`; `analysis→{core,pc,domain}`; `wire→domain`; `mcp→{analysis,wire,domain}`; `mcp.Main→{core,pc,launcher}` (composition root only); `mdoc-docs→{mcp,wire,core,pc}`.
- `PureKernels` stays pure and Stainless-verified; update `stryker4s.conf` paths for moved files.
- No metric may worsen in any PR (ratchet). Codec registries (`ModelCodecs.`, `AnalysisCodecs.`) exempt from the fan-out gate.
- Method-local `var` inside a referentially transparent function is allowed; class/object-level `var`, `AtomicReference`, `ConcurrentHashMap` count. Interop scope = `pc`, `launcher`, protobuf parsing in `core`.
- No new features, no new tools. Anti-goal: wrappers/traits with one impl and no effect.
- Every task = one PR via `./tree2m` (pre-push hook runs checks — do not pre-run them). Titles: `refactor!:` when a library-module public API changes, else `refactor:`/`test:`/`chore:`. PR body: investigation, decisions, rationale, metric deltas (paste `RefactorMetrics` diff).
- Read/edit `.scala` only through scala-semantic MCP tools (`annotated_source`, `source_ranges`, `move_plan`, `rename_plan`, `extract_method_plan`).

## Review Focus

1. **Index freshness after the split** — a recompile mid-session must be seen by every service; services built from a captured old `SemanticIndex` would silently serve stale answers. Test added in Task 4 (`McpFreshnessSuite`: "every service group sees a symbol added after rebuild").
2. **Uncompiled-buffer analysis** (`withBuffer`/`bufferOnly`, `document_outline` with `source`) — services must be derived from the buffer-augmented index, not the disk one. Test in Task 4 (`AnalyzerSuite`: "outline of an unindexed buffer via SourceService").
3. **PC fallback for unindexed files** (`pcFallbackFields`, `diskPcAnalyzer`) — moved code must still fall back and still report the fallback flag. Test kept green: `AnnotatedSourcePcFallbackSuite`; Task 5 adds "range rendering on an unindexed file reports pcFallback=true".
4. **Errors stay tool errors** — once outputs are typed, not-found / ambiguous-symbol / bad-arg cases must still return an MCP result with `isError: true` and the candidate list, never a JSON-RPC protocol error or a thrown exception. Test in Task 7 (`TypedInputSuite`: one case per tool group).
5. **Empty-index and coverage hints** still decorate typed outputs (`withEmptyIndexHint`, `withCoverageHint`). Test in Task 7 (`UnresolvedRootSuite`/`McpSuite`: "empty index → typed result carries hint").

---

## Phase 0 — measurement harness

### Task 1: Metrics snapshot + ratchet suite

**Files:**
- Create: `mcp/src/test/scala/com/github/mercurievv/scalasemantic/architecture/MetricsSnapshot.scala`
- Create: `mcp/src/test/scala/com/github/mercurievv/scalasemantic/architecture/ArchitectureRules.scala`
- Create: `mcp/src/test/scala/com/github/mercurievv/scalasemantic/architecture/RefactorMetrics.scala`
- Create: `mcp/src/test/scala/com/github/mercurievv/scalasemantic/architecture/ArchitectureSuite.scala`
- Create: `reports/refactor-metrics/baseline.json`, `reports/refactor-metrics/ratchet.json`

**Interfaces:**
- Produces:
  - `final case class MetricsSnapshot(maxFileLines: Int, filesOver400: Int, forbiddenEdgeRefs: Int, forbiddenEdges: List[String], moduleCycles: Int, maxMainScc: Int, maxLayer: Int, maxEfferent: Int, maxHub: Int, cohesion: Map[String, Double], mainSequenceDistance: Map[String, Double], customInTop10Centrality: List[String], jUses: Int, cloneGroups: Int, crossModuleClones: Int, mutableGlobals: Int, throws: Int, nulls: Int, tries: Int)` with circe `Codec.AsObject` derived.
  - `object ArchitectureRules { val productModules: List[String]; val allowed: Map[String, Set[String]]; val compositionRoots: Set[String] /* symbol prefixes exempt, e.g. "com/github/mercurievv/scalasemantic/Main." */; val fanOutExempt: Set[String] }`
  - `object RefactorMetrics { def snapshot(root: java.nio.file.Path): MetricsSnapshot; def main(args: Array[String]): Unit /* args(0) = label; writes reports/refactor-metrics/<label>.json and prints a diff vs ratchet.json */ }`
  - `enum Direction { case LowerIsBetter, HigherIsBetter }`; `def ratchetViolations(current: MetricsSnapshot, ratchet: MetricsSnapshot): List[String]`

- [ ] **Step 1: Write the failing ratchet test**

```scala
class ArchitectureSuite extends munit.FunSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(240, "s")
  lazy val current = RefactorMetrics.snapshot(java.nio.file.Paths.get("."))
  lazy val ratchet = readSnapshot("reports/refactor-metrics/ratchet.json")

  test("no metric worse than ratchet"):
    assertEquals(RefactorMetrics.ratchetViolations(current, ratchet), Nil)

  test("baseline facts reproduced"):
    assert(current.maxFileLines >= 2500)          // McpTools.scala 2568
    assertEquals(current.jUses, 322)
    assert(current.forbiddenEdges.toSet == Set("analysis->wire", "mcp->core", "mcp->pc"))
    assertEquals(current.maxLayer, 12)
```

- [ ] **Step 2: Run — expect compile FAIL (types missing)**

Run: `./mill mcp.test.testOnly com.github.mercurievv.scalasemantic.architecture.ArchitectureSuite 2>&1 | grep -iE "error|fail" | head`

- [ ] **Step 3: Implement `RefactorMetrics.snapshot`**

Sources: `Analyzer.structure()` (`StructureResult`: modules, moduleEdges, symbols, dependencies, cycles) with all in-project types (no limit); `Analyzer.analyzeDuplications(root, PositiveInt(40), Some("/src/main/"))` deduped to groups with ≥2 distinct locations; line/regex counts over `ArchitectureRules.productModules` `src/main/**/*.scala` read with `java.nio.file.Files` (regexes exactly as the spec baseline: `\bJ(Ops)?\.`, `AtomicReference\[`, `ConcurrentHashMap\[`, class/object-level `var `, `\bthrow `, `\bnull\b`, `Try\(|try \{`). Filter structure modules to `productModules` (drops `out`, `Users`, fixtures). Hub = `ca*ce`. Cohesion per module = intra-module dependency weight / all dependency weight touching it. Distance D = |A + I − 1|, A = (traits + abstract classes) / types of the module from `SemanticIndex` symbol kinds/properties. Forbidden edges = `moduleEdges` not in `allowed`, excluding edges whose source symbols all start with a `compositionRoots` prefix. Before Phase 1 `compositionRoots` is empty.

- [ ] **Step 4: Generate baseline and ratchet**

Run: `./mill mcp.test.runMain com.github.mercurievv.scalasemantic.architecture.RefactorMetrics baseline` then `cp reports/refactor-metrics/baseline.json reports/refactor-metrics/ratchet.json`.
Expected: values match the spec table (max lines 2568, J 322, clone groups 12, layer 12, Analyzer Ce 45, hub 945). Investigate any mismatch before continuing.

- [ ] **Step 5: Run suite — PASS**

- [ ] **Step 6: PR** — `./tree2m refactor/metrics-harness "test: add architecture metrics ratchet"`. Rule for all later tasks: when a task improves a metric, regenerate `ratchet.json` in the same PR.

### Task 2: Response-size ratchet over the golden corpus

**Files:**
- Modify: `mcp/src/test/scala/com/github/mercurievv/scalasemantic/mcp/TokenMetricsSuite.scala`
- Create: `reports/refactor-metrics/response-size.json`

**Interfaces:**
- Consumes: golden files `mcp/src/test/resources/docs-golden/*.json` (produced by `DocsToolExamplesGoldenSuite`, `DocsEnrichingExamplesGoldenSuite`).
- Produces: `def approxTokens(s: String): Int = (s.length + 3) / 4`; `response-size.json` = `Map[goldenFileName, Int]`.

- [ ] **Step 1: Failing test** — `test("no golden response grew")`: for each golden file, `assert(approxTokens(text) <= ratchet(name), name)`; missing ratchet file → fail.
- [ ] **Step 2: Run — FAIL (file missing).** `./mill mcp.test.testOnly *TokenMetricsSuite`
- [ ] **Step 3: Write `response-size.json` from current goldens** (one-off `test("write response-size ratchet")` gated by env `SCALASEMANTIC_WRITE_RATCHET=1`).
- [ ] **Step 4: Run — PASS.**
- [ ] **Step 5: PR** — `test: ratchet golden response sizes`.

### Task 3: LLM-judge runner + baseline run

**Files:**
- Create: `scripts/llm-judge/prompts/J1-cohesion.md` … `J5-naming.md`, `J6-navigation.md` (copy prompt text verbatim from spec "LLM-judged")
- Create: `scripts/llm-judge/navigation-questions.json` (10 questions + answer key: `[{id, question, expectedFiles: ["path:line"], expectedAnswer}]`)
- Create: `scripts/llm-judge/sample.json` (12 files: the 4 god files + 8 next by Ca from `structure`; plus module list)
- Create: `scripts/llm-judge/run-judges.sc` (scala-cli, `//> using scala 3.8.4`, house style of `scripts/compare_grep.sc`)
- Create: `reports/llm-judge/baseline.json`

**Interfaces:**
- Produces: `scala-cli run scripts/llm-judge/run-judges.sc -- --label <label> [--judges claude,gemini] [--runs 3]` → `reports/llm-judge/<label>.json` = `{judge: {prompt: {item: {median: Double, runs: [json]}}}, navigation: {judge: [{id, correct: Boolean, toolCalls: Int, tokens: Int}]}}`.
- Claude judge: `claude -p <prompt> --output-format json`; Gemini judge: `agy -p <prompt> --output-format stream-json --model <gemini-model> --dangerously-skip-permissions`. Discard a run whose JSON lacks evidence/lines fields. J6 runs a fresh agent per question with scala-semantic MCP and counts tool calls/tokens from the stream.

- [ ] **Step 1:** Write prompts, sample, questions (questions must cover: rename_plan edit computation, where server state is mutated, adding a field to find_usages output, where classpath for PC is resolved, how a tool's input schema is produced, where annotated_source strips SEM blocks, where empty-index hint is added, where structure layers are computed, how implicit chain is traced, where duplication groups are formed).
- [ ] **Step 2:** `scala-cli run scripts/llm-judge/run-judges.sc -- --label baseline --runs 1 --judges claude` on 2 files — expect valid JSON for each prompt.
- [ ] **Step 3:** Full baseline run (`--runs 3 --judges claude,gemini`). Commit report.
- [ ] **Step 4: PR** — `chore: add LLM-judge harness and baseline`.

---

## Phase 1 — structure (no effects)

Target package map (analysis module, base `com.github.mercurievv.scalasemantic.analysis`):

| Package | Service | Takes from Analyzer.scala | Takes from AnalyzerHelpers.scala |
|---|---|---|---|
| `.symbols` | `SymbolService`, `SymbolQueries` | findSymbol, findSymbolExcludedKinds, findUsages, relatedUsages, methodSignature*, classHierarchy, findOverloads, members, typeAtPosition, resolveReferences, documentOccurrences/Symbols, originOf, indexCandidates, candidatesOf, isSuggestable, suggestion*, Candidate, Max* consts, hasSymbol | symbolInfo, nameOf, locals, joinFqn, typeSymbolFqn, packageDotted, documentPackage, localName, bySymbolPath, definitionUri, directParents, linearize, knownSubtypes, declarationSymbols, classSymbolOf, companionObjectOf, isCaseLike, relatedProductSymbols, constructorParamNames, named, known, memberInfo, location, symbolRef, kindName, parentSymbol, scopeInfos, rangeContains, rangeSpan, globMatcher, charMask, maskWithin, editDistanceWithin |
| `.render` | `TypeRenderer` | — | typeString, renderMethod, renderType, renderLambda, typeRefSymbol, renderTypeSignature, renderConstant, localTypeText, typeParameterNames, valueType, isImplicit, MaxSignatureLines |
| `.source` | `SourceService`, `SyntheticAnnotations` | outline*, dottedFqn, symbolDefinitionRange, outlineSpan, innermostContaining, enclosingDefinitionRange, sourceAnnotations, symbolLegend, explodeImports, stripComments, sourceMd5, fullAnnotations, definitionExcerpt, withBuffer, bufferOnly, holeContext | outlineKinds, includeInOutline, syntheticAnnotation, insertedSymbol, insertedName, treeSymbols, givenDisplay, functionAnchor, convertedText, renderTree, renderUsingArg, typeApplyOriginalRange, originalText, annotatedDefKinds, defTypeAnnotation, alreadyAscribed, ascribedInSignature, stripComments (merge with Analyzer's) |
| `.implicits` | `ImplicitService` | resolveImplicits, traceImplicitChain, TypePattern, resolveImplicitTree | implicitsProducing, isGivenDefinition, producedType, unwrapSelfClass, notObject, implicitDependencyHeads, implicitDependencyTypes |
| `.callgraph` | `CallGraphService` | callPath, callHierarchy, valueFlow, callGraph, reverseCallGraph | — |
| `.plans` | `PlanService` | renamePlan, batchRenamePlan, movePlan, extractMethodPlan | — |
| `.structure` | `StructureService` | analyzeDuplications, structure, rankedStructureSymbols, structureResult, structureBySymbol, selectedMetrics, rankStructureMetrics, metricsOf | — (+ existing `graph/*`, `DuplicationAnalyzer`, `NameTokens`, `LiteralTokens`, `ContractClauses`) |

Existing loose files go to: `InlineEnrich`, `SourceDiff`, `SourceSentinel`, `RangeSelector`, `OutlineFilter`, `HoleContextMapping` → `.source`; `PureKernels` stays at `analysis` root (Stainless paths unchanged).

### Task 4: Split Analyzer + AnalyzerHelpers into services

One PR per row of the table above, in order: render → symbols → source → implicits → callgraph → plans → structure. Each PR follows the same steps.

**Files (per row):** Create `analysis/src/main/scala/com/github/mercurievv/scalasemantic/analysis/<pkg>/<Service>.scala` (+ helper file named in table); Modify `Analyzer.scala`, `AnalyzerHelpers.scala`, callers in `mcp`, `mdoc-docs`, and analysis/mcp tests.

**Interfaces:**
- Produces:
  - `final case class AnalysisContext(index: SemanticIndex, pc: Option[PresentationCompilerBackend], pcSelector: Option[String => Option[PresentationCompilerBackend]])` in `analysis/AnalysisContext.scala` (first PR).
  - Each service: `final class <Name>Service(ctx: AnalysisContext, <deps>: <OtherService>*)` with the moved methods, same parameter/return types as today (domain types). Pure helper objects (`TypeRenderer`, `SymbolQueries`, `SyntheticAnnotations`) take `(index: SemanticIndex, locals: Map[String, SymbolInformation])` exactly like `AnalyzerHelpers` today.
  - `final case class Analyzer(ctx: AnalysisContext)` keeps only: `lazy val symbols: SymbolService; source: SourceService; implicits: ImplicitService; callGraph: CallGraphService; plans: PlanService; structure: StructureService`, plus `isIndexEmpty`, `isDocumentIndexed`, `withBuffer`, `bufferOnly` (these return a new `Analyzer`, so every service sees the buffer). No forwarding methods — callers write `az.symbols.findUsages(...)`.
  - After the last PR `AnalyzerHelpers.scala` is deleted.

- [ ] **Step 1: Failing structural test** in `ArchitectureSuite`:

```scala
test("<pkg> methods live in <Service>"):
  val az = analyzer
  val movedNames = List(/* the row's method names */)
  assert(movedNames.forall(n => symbolsDefinedIn(az.ctx.index, "analysis/<pkg>/").exists(_.endsWith(s"#$n()."))))
```
(`def symbolsDefinedIn(index: SemanticIndex, uriPrefix: String): List[String]` — add to `ArchitectureRules` as a test helper over the index's documents.) For the first PR also add the Review Focus #1 and #2 tests (see Review Focus).
- [ ] **Step 2: Run — FAIL.**
- [ ] **Step 3: Move with `move_plan`** per symbol where it is a top-level/object member; for class methods, cut via `annotated_source` compilable+sentinel read and write. Update callers (`find_usages` per moved symbol). Merge the duplicate `stripComments` (Analyzer:511 / AnalyzerHelpers:397) and `globMatcher` / `McpToolsSupport.mcpGlobMatcher` into one in `.symbols.SymbolQueries`.
- [ ] **Step 4: `./mill __.compile 2>&1 | grep -E "\[error\]" | head` → none; `./mill analysis.test + mcp.test` → green (existing suites just retargeted call sites).**
- [ ] **Step 5: Regenerate metrics** (`RefactorMetrics phase1-<pkg>`); ratchet must hold; update `ratchet.json` for improvements.
- [ ] **Step 6: PR** — `refactor!: extract <Service> from Analyzer`.

Exit check after the last row: `Analyzer.scala` ≤ 150 lines, no file in `analysis` > 600 lines, `Analyzer#` Ce ≤ 15.

### Task 5: Move source rendering out of mcp into analysis.source

**Files:**
- Create: `analysis/src/main/scala/com/github/mercurievv/scalasemantic/analysis/source/SourceView.scala` (from `McpToolsSupport.SourceView`, lines 155-396)
- Create: `analysis/.../source/RangeRendering.scala` (`renderRange`, `renderRangeEnriched`, `annotationsOf`, `carriesRenderedAnnotations`, `noteArrows`, `diskPcAnalyzer`, `pcFallbackFields` logic)
- Create: `analysis/.../source/SourceContext.scala` (`sourceSnippet`, `linesAround`, `withContext`, `readFileText`, `offsetOf`, `scalaFilesUnder`, `SearchTextExcludedDirs`)
- Create: `analysis/.../source/Digests.scala` (`sha256Hex`, `md5Hex`, `staleAgainstIndex`)
- Create: `domain/src/main/scala/com/github/mercurievv/scalasemantic/model/SourceModels.scala`
- Modify: `McpTools.scala` (delete moved members; call new API), `wire/.../api/SourceToolResults.scala` (encoders for new models)

**Interfaces:**
- Produces (all JSON-free):
  - `final case class RenderedRange(uri: String, startLine: Int, endLine: Int, source: String, annotationCount: Int, pcFallback: Boolean, stale: Option[Boolean])`
  - `final case class SourceViewResult(...)` — field-for-field what `SourceView.result` writes into JSON today.
  - `final case class UsageHit(location: Location, context: List[String])` (moved from mcp).
  - `object RangeRendering { def render(az: Analyzer, root: Path, uri: DocumentUri, range: SourceRange, opts: ViewOptions): Option[RenderedRange]; def renderEnriched(...): Option[RenderedRange] }` where `ViewOptions` (domain) replaces `wire.api.ViewOpts` as the engine-side input; `wire` keeps `ViewOpts` → `ViewOptions` conversion.
- Consumes: `SourceService` from Task 4.

- [ ] **Step 1: Failing tests** — move the relevant cases from `SourceRangesSuite`/`SourceRangesFqnSuite` into `analysis/src/test/.../source/RangeRenderingSuite.scala` calling `RangeRendering.render` directly and asserting on `RenderedRange` fields; add Review Focus #3: `test("unindexed file renders via PC with pcFallback = true")`.
- [ ] **Step 2: Run — FAIL.**
- [ ] **Step 3: Move code; McpTools tools call the analysis API and encode the domain result through wire.** Removes clone pairs AnalyzerHelpers:441↔McpTools:615 and SourceDiff:107↔McpTools:299 (keep the analysis-side copy).
- [ ] **Step 4: Run `analysis.test`, `mcp.test` — PASS; golden diffs (if any) reviewed; response-size ratchet holds.**
- [ ] **Step 5: Metrics + PR** — `refactor!: move source rendering from mcp to analysis.source`.

### Task 6: Symbol-argument resolution into analysis.symbols

**Files:**
- Create: `analysis/.../symbols/SymbolResolution.scala`
- Create: `mcp/src/main/scala/com/github/mercurievv/scalasemantic/mcp/tools/ToolResults.scala` (holds `fromResolution`; Task 11 moves the hint helpers in)
- Modify: `domain/.../model/Models.scala` (add `ResolutionError`), `McpTools.scala` (delete `resolveSymbolOrFqn`, `looksLikeFilePath`, `notWantedSymbolError`, `resolveRangeTarget`, `resolveTypeArg`×2, `resolveMethodArg`×2, `resolveMethodOrTermArg`×2, `candidatesJson`, `notFound`, `notFoundUri`)

**Interfaces:**
- Produces:
  - `enum ResolutionError { case NotFound(query: String, suggestions: List[SymbolRef]); case Ambiguous(query: String, candidates: List[SymbolRef]); case WrongKind(symbol: String, wanted: String, actual: SymbolKind); case FileNotIndexed(uri: String) }` in domain.
  - `object SymbolResolution { def symbolOrFqn(az: Analyzer, s: String): Either[ResolutionError, String]; def typeSymbol(az: Analyzer, s: String): Either[ResolutionError, TypeSymbol]; def methodSymbol(az: Analyzer, s: String): Either[ResolutionError, MethodSymbol]; def methodOrTerm(az: Analyzer, s: String): Either[ResolutionError, SemanticDbSymbol]; def rangeTarget(az: Analyzer, target: String): Either[ResolutionError, (DocumentUri, Option[String])] }`
  - `wire`: `given Encoder.AsObject[ResolutionError]` producing today's error payload; mcp maps `Left` → tool error result in one place: `def fromResolution[A](e: Either[ResolutionError, A])(f: A => Json): Json` in `mcp/tools/ToolResults.scala`.

- [ ] **Step 1: Failing tests** `analysis/src/test/.../symbols/SymbolResolutionSuite.scala`: known FQN `com.github.mercurievv.scalasemantic.analysis.Analyzer` → `Right("com/github/mercurievv/scalasemantic/analysis/Analyzer#")`; typo `Analyzr` → `Left(NotFound(_, suggestions))` with suggestions containing `Analyzer#`; method symbol given to `typeSymbol` → `Left(WrongKind(...))`.
- [ ] **Step 2: FAIL. Step 3: implement by moving bodies (overload pairs collapse to one function each). Step 4: PASS + mcp tests green. Step 5: Metrics + PR** — `refactor!: move symbol argument resolution to analysis`.

### Task 7: Type every tool output; delete untyped tool plumbing

Four PRs, one per group:
- 7a source: `annotated_source` (McpTools:1920), `symbol_source` (2058), `source_around_position` (2083), `source_ranges` (2497), `document_outline` (1861)
- 7b analysis: `type_at_position` (1407), `resolve_references` (1445), `literal_tokens` (1544), `contract_clauses` (1585), `hole_context` (1627), `structure` (1757), `value_flow` (2358), `smart_code_duplications` (2435), `search_text` (2213)
- 7c plans: `rename_plan` (2135), `batch_rename_plan` (2161), `move_plan` (2273), `extract_method_plan` (2309)
- 7d workspace/meta: `set_workspace_root` (Mcp:986), `refresh_workspace` (Mcp:1104), `get_workspace_root`, `output_schema` (OutputSchemaResources:79)

**Files:** Modify `wire/.../api/{SourceToolResults,AnalysisToolResults,PlanToolResults}.scala`, create `wire/.../api/WorkspaceToolResults.scala`; Modify `McpTools.scala`, `Mcp.scala`, `OutputSchemaResources.scala`, `TypedTool.scala`; test schema suites (`SourceToolSchemaSuite`, `AnalysisToolSchemaSuite`, `PlanToolSchemaSuite`, `CallGraphSchemaSuite`).

**Interfaces:**
- Produces: one `final case class <Tool>Result(...) derives Encoder.AsObject` (+ `Schema` via existing tapir derivation pattern) per tool; every tool built with `TypedTool.of[In, Out]`. After 7d: delete `TypedTool.withArgs`, `TypedTool.apply`, `McpToolsSupport.tool`, `jobj`, `opt`, all `arg*` helpers, `validatedArg`, `error`, `memberJson`, `refs`, `strs`, `outlineJson`, `usageHitJson`, `candidatesJson`.
- Error path: `TypedTool.of` takes `run: In => Either[ToolFailure, Out]` where `final case class ToolFailure(message: String, details: Option[Json])`; `Left` → result with `isError: true`.

- [ ] **Step 1: Failing tests per group** — in the group's schema suite, `test("<tool> declares outputSchema")`: `assert(tool.outputSchema.nonEmpty)` and `SchemaConformance.conforms(result, tool.outputSchema.get)` on a dogfood call. Plus Review Focus #4: `test("<group>: bad symbol → isError result with candidates")`; Review Focus #5 (7a only): `test("empty index → typed result carries emptyIndexHint")`.
- [ ] **Step 2: FAIL. Step 3: define result types + switch to `TypedTool.of`. Step 4: PASS; regenerate goldens with `SCALASEMANTIC_UPDATE_GOLDEN=1` (or the suites' existing update switch), review every diff, response-size ratchet holds. Step 5: Metrics + PR** — `refactor!: typed outputs for <group> tools`.

Exit check after 7d: `TypedTool.of` is the only tool constructor; `jUses` only in `Mcp.scala`, `OutputSchema*`, `ResultShaping`, `BatchTool`, `ToolCli`, `Main`, `ToolRunner`.

### Task 8: JSON-RPC protocol types; delete J/JOps

**Files:**
- Create: `mcp/src/main/scala/com/github/mercurievv/scalasemantic/mcp/protocol/JsonRpc.scala`
- Modify: `Mcp.scala` (`handle`, `process`, `requestId`, `internalError`, `ok`, `err`, `textBlock`, `obj`, `coverageJson`), `OutputSchema.scala`, `OutputSchemaResources.scala`, `ResultShaping.scala`, `BatchTool.scala`, `ToolCli.scala`, `Main.scala`, `mdoc-docs/src/main/scala/scalasemantic/docs/ToolRunner.scala`
- Delete: `mcp/.../mcp/J.scala`

**Interfaces:**
- Produces: `final case class RpcRequest(jsonrpc: String, id: Option[Json], method: String, params: Option[JsonObject])`, `final case class RpcResponse(jsonrpc: String, id: Json, result: Option[Json], error: Option[RpcError])`, `final case class RpcError(code: Int, message: String, data: Option[Json])`, `final case class ToolCallResult(content: List[ContentBlock], structuredContent: Option[Json], isError: Option[Boolean])`, `final case class ContentBlock(`type`: String, text: String)` — all with derived circe codecs; `object RpcError { val ParseError = -32700; InvalidRequest = -32600; MethodNotFound = -32601; InvalidParams = -32602; InternalError = -32603 }`. `OutputSchema` operates on circe `Json`/`JsonObject` directly (`Json.obj`, `.asObject`, optics-free).

- [ ] **Step 1: Failing test** `ArchitectureSuite`: `test("J removed") { assertEquals(current.jUses, 0) }`.
- [ ] **Step 2: FAIL. Step 3: replace each J/JOps call with circe API or protocol case classes; `ResultShaping` (fields/countOnly/limit) operates on `JsonObject`. Step 4: `McpSuite`, `CallOnceSuite`, `BatchToolSuite`, `ResultShapingSuite`, `OutputSchemaResourcesSuite`, mdoc build (`./mill mdoc-docs.compile`) green. Step 5: Metrics + PR** — `refactor!: replace J/JOps with circe protocol types`.

### Task 9: Classpath resolution → pc; workspace tools and server state out of Mcp.scala

**Files:**
- Create: `pc/src/main/scala/com/github/mercurievv/scalasemantic/pc/classpath/ClasspathResolver.scala` (Mcp.scala 462-965: `ResolvedClasspath`, `ResolvedClasspathModule`, `ModulePresentationCompilerBackends`, `ResolvedClasspathWithSource`, `resolveClasspath*`, `explicitClasspathSpec`, `classpathSpecFor`, `discoverClasspathMetadata*`, `scanVisibleClasspathMetadata`, `*MetadataFiles*`, `moduleMetadataDirs`, `shouldSearchDirectory`, `splitClasspath`, `resolvePath`, `pathForUri`)
- Create: `mcp/.../mcp/workspace/WorkspaceTools.scala` (`setWorkspaceRootTool`, `refreshWorkspaceTool`, `getWorkspaceRootTool`, `detectCompileCommand`, `runCompile`, `coverageJson`)
- Create: `mcp/.../mcp/ServerState.scala` (`McpState`, `state`, `stateCache`, `backendFor`, `log`, `stateFactory`, `currentState`, `currentRoot`, `activeTools`, `activateState`, `rebuildState`, `ensureFresh`, `buildState`) — still Atomic* (Phase 2 converts to `Ref`)
- Create: `mcp/.../mcp/protocol/McpServer.scala` (`handle`, `process`, `serve`, `callOnce`, `runLoop*`, `guarded`, `runToolGuarded`, `shapedResult`, `toolResult`, `Instructions`, protocol constants); `mcp/.../mcp/Logging.scala` (`fileLogger`, `logToolCall`, `LogConfig`)
- Delete: `Mcp.scala`; Move: `ClasspathSpecForSuite` → `pc/src/test/...`

**Interfaces:**
- Produces: `object ClasspathResolver { def resolve(root: Path): ResolvedClasspathWithSource; def backends(root: Path, resolved: ResolvedClasspathWithSource): ModulePresentationCompilerBackends }` — exact signatures = today's, package changes only. `object McpServer { def serve(root: Path): Unit; def handle(req: RpcRequest, tools: List[Tool], onToolCall: (String, Json) => Unit, structured: Boolean): Option[RpcResponse]; def callOnce(...) }` (today's params).

- [ ] **Step 1: Failing test** `ArchitectureSuite`: `test("no mcp file > 600 lines and classpath lives in pc")` — `maxLines("mcp/") <= 600` excluding `McpTools.scala` (Task 11), and `symbolsDefinedIn(az.ctx.index, "pc/src/main/scala/com/github/mercurievv/scalasemantic/pc/classpath/").nonEmpty`.
- [ ] **Step 2: FAIL. Step 3: `move_plan` per object/class; fix callers. Step 4: all mcp + pc tests green; `McpFreshnessSuite`, `RefreshWorkspaceCompileSuite`, `UnresolvedRootSuite` especially. Step 5: Metrics + PR** — `refactor!: split Mcp.scala into protocol, state, workspace; classpath resolution to pc`.

### Task 10: Remove forbidden module edges

**Files:** Modify `analysis/.../Analyzer.scala` (add loader), `mcp/...` callers of `SemanticIndex` / `pc.*` (`ServerState`, `McpTools`, `ToolCli`, `ToolSchemas`), `ArchitectureRules.compositionRoots`.

**Interfaces:**
- Produces: `object Analyzer { def load(root: Path, log: String => Unit): Analyzer /* SemanticIndex.fromProject + ClasspathResolver + backends */; def empty: Analyzer }` in analysis. `ServerState` builds state only via `Analyzer.load`; `ToolSchemas` stops referencing pc types (use domain/wire types). `compositionRoots = Set("com/github/mercurievv/scalasemantic/Main.")`.
- The `analysis→wire` edge: locate with `structure(detailed=true, pathFilter="analysis")` dependency list; move the referenced type into `domain` or drop the reference.

- [ ] **Step 1: Failing test** `ArchitectureSuite`: `test("no forbidden module edges") { assertEquals(current.forbiddenEdges, Nil) }`.
- [ ] **Step 2: FAIL (lists 3 edges). Step 3: fix edges. Step 4: PASS + all tests. Step 5: Metrics + PR** — `refactor!: enforce module boundaries (mcp sees only analysis/wire/domain)`.

### Task 11: Split McpTools.scala per service

**Files:**
- Create under `mcp/src/main/scala/com/github/mercurievv/scalasemantic/mcp/tools/`: `SymbolTools.scala` (find_symbol, find_usages, method_signature, find_overloads, class_hierarchy, members, type_at_position, resolve_references), `ImplicitTools.scala`, `SourceTools.scala` (annotated_source, symbol_source, source_around_position, source_ranges, document_outline, search_text), `CallGraphTools.scala` (call_path, method_call_hierarchy, value_flow), `PlanTools.scala`, `StructureTools.scala` (structure, smart_code_duplications, literal_tokens, contract_clauses, hole_context), `ToolResults.scala` (exists from Task 6; add hints: `EmptyIndexHint`, `withEmptyIndexHint`, `isEmptyResult`, `coverageHint`, `withCoverageHint`, `metricFields`, `round2`, `round3`, `fromResolution`), `ToolRegistry.scala` (`def all(az: Analyzer, root: Path, coverage: Coverage): List[Tool]`, formerly `McpTools.all`)
- Delete: `McpTools.scala` (`McpToolsGroupA..D` dissolve into the files above; `SearchTextHit` → `SourceTools`; `structureMermaid`/`mermaidNodeId` → `StructureTools`)

**Interfaces:**
- Produces: each `object <X>Tools { def tools(az: Analyzer, root: Path): List[Tool] }`; `ToolRegistry.all` concatenates in today's tool order (tools/list order preserved).

- [ ] **Step 1: Failing test** `ArchitectureSuite`: `test("no main file > 600 lines") { assert(current.maxFileLines <= 600) }` and `McpSuite`: `test("tools/list order unchanged")` against a list captured from current `McpTools.all`.
- [ ] **Step 2: FAIL. Step 3: move groups. Step 4: PASS + all tests. Step 5: Metrics + PR** — `refactor: split McpTools into per-service tool files`.

### Task 12: Remove remaining clones

**Files / pairs** (from baseline): `LauncherConfigMerge.scala` 182↔206, 241↔253, `LauncherConfigMerge` 228 ↔ `LauncherSetup` 287; `LiteralTokens` 27 ↔ `NameTokens` 23; `InputTypes` 109↔118; `SyntheticAnnotations` (ex-AnalyzerHelpers 194↔223 in `renderTree`); `McpTools` ex-1098↔1105 and ex-702↔705 (arg helpers — likely already gone after Task 7); `ToolRunner` 226↔267.

**Interfaces:**
- Produces: `launcher/.../JsonConfigEdit.scala` with the shared merge function used by both launcher files; `analysis/structure/TokenScanner.scala` shared by `LiteralTokens`/`NameTokens`; in `InputTypes`, a single `private def refinedFrom[T](...)` used by both validators (or Scala 3 `inline` given).

- [ ] **Step 1: Failing test** `ArchitectureSuite`: `test("clones") { assert(current.cloneGroups <= 3); assertEquals(current.crossModuleClones, 0) }`.
- [ ] **Step 2: FAIL. Step 3: extract shared functions via `extract_method_plan`. Step 4: PASS + launcher/analysis/domain tests. Step 5: Metrics + PR** — `refactor: remove duplicated code`.

### Task 13: Phase 1 close-out

- [ ] **Step 1:** `./mill mcp.test.runMain com.github.mercurievv.scalasemantic.architecture.RefactorMetrics phase1`; check spec targets M1–M9 (M10/M11 are Phase 2/3).
- [ ] **Step 2:** `scala-cli run scripts/llm-judge/run-judges.sc -- --label phase1 --runs 3 --judges claude,gemini`; any J score drop ≥ 1 on a sampled file → fix or explain before closing.
- [ ] **Step 3:** Write `reports/refactor-metrics/phase1-summary.md` (baseline vs phase1 table for M1–M15, J1–J6).
- [ ] **Step 4:** Update `CLAUDE.md` Layout section (new packages, `Analyzer` as service record) and `stryker4s.conf` paths.
- [ ] **Step 5: PR** — `docs: phase 1 refactor metrics summary`.
- [ ] **Step 6:** Write the Phase 2 plan (`docs/superpowers/plans/<date>-typelevel-effects-phase2.md`) against the Phase 1 service interfaces: deps (cats-core, cats-effect, fs2-core/io, TASTy check vs 3.8.4), `Main` → `IOApp`, fs2 stdio loop (sequential), `ServerState` → `Ref`, `Resource` for index + PC, `F` pushed into `SourceService`/`SourceContext`/`ClasspathResolver` IO; Phase 3: `ToolError` ADT, residual `try`/`null`, ratchet → targets.
