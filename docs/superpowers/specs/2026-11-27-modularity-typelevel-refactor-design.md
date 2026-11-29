# Modularity & Typelevel refactor — design

Date: 2026-11-27 · Status: draft, awaiting approval

## Intent

Make the codebase easier to maintain and read. Concretely: every functionality lives in the module
that owns its concern, there is one way to do each thing (no coding or semantic duplicates), and
custom plumbing is replaced by Typelevel / Scala 3 idioms. Success is proven by metrics (below),
not by taste.

## Decisions (made with the user)

- **Stack:** full Typelevel — cats + cats-effect in main code (`IOApp`, `Ref`, `Resource`, fs2 for stdio),
  tagless-final where effects exist.
- **Compatibility:** the MCP server is the only product. Library modules' Scala API may break freely —
  no deprecation shims. Release as `feat!:` / major bump.
- **Nothing is frozen:** Scala API, MCP wire output (tool JSON, `tools/list` schemas, error payloads) may all change.
  Codecs are derived wherever possible; no hand-pinned field order. Goldens are regenerated deliberately, and
  every golden diff is reviewed in the PR (shape change must be intentional, not accidental).
- **Sequence:** structure first, then effects outside-in, then tightening (approach 3).

## Approaches considered

1. *Effects first, inside-out* (core → analysis → mcp in F). Rejected: migrates the 2600-line Analyzer blob
   as-is; long red build.
2. *Effects first, outside-in* (IOApp at edge, push F inward). Green per step, but still converts god
   objects before splitting them.
3. **Structure first, then effects outside-in — chosen.** Effect migration then touches small, already
   cohesive units; each phase is independently measurable and mergeable.

## Current state (baseline, 2026-11-27, main sources)

| Fact | Value |
|---|---|
| Largest files | `McpTools.scala` 2568, `Analyzer.scala` 1778, `Mcp.scala` 1137, `AnalyzerHelpers.scala` 824 lines |
| Analyzer ↔ AnalyzerHelpers | 311 call/memberType edges — one class split across two files |
| Hand-built JSON | `J.`/`JOps.` 322 call sites (mcp 305, mdoc-docs 17) parallel to typed `wire` codecs |
| Layer leaks | `analysis→wire` (2), `mcp→core` (19), `mcp→pc` (5) |
| Analysis logic in mcp | `McpToolsSupport`: `SourceView`, `renderRange`, `renderRangeEnriched`, `annotationsOf`, `withContext`, `linesAround`, `sourceSnippet` |
| Global mutable state | `AtomicReference` 6, `ConcurrentHashMap` 2, `var` 9 |
| Exceptions / nulls | `throw` 2, `null` 19, `try`/`Try` 24 |
| Clone groups (≥40 AST nodes, distinct sites) | 12 groups, 742 duplicated nodes; cross-module: AnalyzerHelpers:441↔McpTools:615, SourceDiff:107↔McpTools:299, LauncherConfigMerge↔LauncherSetup |
| cats-effect | test-scoped only (pc.test) |

## Target architecture

Rule: **pure functional core, effects at the edge.** Pure SemanticDB queries stay plain functions over an
immutable `SemanticIndex`; only file IO, presentation compiler, process state and stdio live in `F[_]`.

```
core      SemanticIndex: pure lookups; loading = SemanticIndexLoader[F: Sync] (Resource)
pc        PresentationCompiler[F] algebra + Resource-managed backend (Java interop isolated here)
domain    models + validated input types (unchanged role)
analysis  split into cohesive packages, each a small service:
            analysis.symbols    find/usages/hierarchy/members/overloads/signature
            analysis.implicits  resolve/trace implicit chain
            analysis.source     outline, annotated source, SourceView, range rendering, snippets/context
            analysis.callgraph  call path, value flow
            analysis.plans      rename/batch-rename/move/extract
            analysis.structure  graph, metrics, duplication
            analysis.pure       PureKernels (Stainless-verified — stays pure, no F)
          Analyzer becomes a thin composition root (or is deleted) — no logic.
wire      the ONLY JSON: codecs + tapir schemas for every tool arg/result (incl. what J builds today)
mcp       JSON-RPC protocol + tool registry only: TypedTool[F, A, R] (Decoder/Encoder/Schema derived once),
          server state in Ref[F, …], stdio loop on fs2, Main = IOApp
launcher  unchanged role; only its clones are removed; no effect migration
```

Allowed module edges (enforced): `pc→core`, `domain` → none, `analysis→{core,pc,domain}`, `wire→domain`,
`mcp→{analysis,wire,domain}`, `mcp.Main→launcher` (CLI entry only). Everything else is a violation.

Typelevel replacements (preferred over custom code):
- `AtomicReference`/`ConcurrentHashMap` → `Ref[F, _]` / `MapRef`; lazy init → `Deferred` / `Resource`.
- `throw`, `try`, `Try` → `Either` / `EitherT` / `ValidatedNel` in pure code, `Sync[F].blocking(...).attempt` at IO edges.
- tool dispatch errors → one ADT `ToolError` (enum) mapped to JSON-RPC errors in one place.
- result merging / hint decoration → `Semigroup`/`Monoid` instances; collections → `traverse`/`foldMap`.
- rendering → `Show` where the output is a single canonical string.
- `J`/`JOps` → deleted; circe `Encoder`s in `wire`, `deriving` where possible.

## Phases (each phase = 1..n PRs, each PR ratchets metrics, never worsens any)

**Phase 0 — measurement harness.** `scripts/refactor-metrics.sc` + `ArchitectureSuite` (dogfood munit
ratchet tests, see Metrics). Commit `reports/refactor-metrics/baseline.json`. Capture a fixture-corpus
golden: every tool's response for a fixed request set over `compat-fixtures` + `docExamples` (stable code,
unlike this repo itself, which changes during refactor).

**Phase 1 — structure (no effects).**
1. Move source/range rendering from `McpToolsSupport` into `analysis.source`; kill the two cross-module clones.
2. Split `Analyzer` + `AnalyzerHelpers` into the services above.
3. Move every `J`-built result into typed `wire` results; delete `J`/`JOps`.
4. Remove `analysis→wire`, `mcp→core`, `mcp→pc` edges.
5. Split `McpTools.scala` into one file per tool group; remove remaining clones (launcher, tokens, InputTypes).

**Phase 2 — effects, outside-in.**
1. Add cats-core, cats-effect, fs2-core/fs2-io to main deps (verify Scala 3.8.4 TASTy compatibility first,
   cf. the tapir 1.13.33 cap).
2. `Main` → `IOApp`; stdio loop on fs2; synchronous Analyzer wrapped in `Sync[F].blocking`.
3. `Mcp` state → `Ref`/`MapRef`; index + PC lifecycle → `Resource`.
4. Push `F` into the IO-touching services (source reads, PC, index loading); pure services stay pure.

**Phase 3 — tighten.** Tagless-final service traits where an effect exists; ADT `ToolError`; remove residual
`try`/`null` outside pc/launcher Java interop; lower ratchet thresholds to targets.

## Metrics

### Code-measurable (automated, ratchet-gated)

Measured by `scripts/refactor-metrics.sc` (counts) and `ArchitectureSuite` (asserts over
`SemanticIndex.fromProject(".")` / `Analyzer.structure`). Scope: `*/src/main/**` of the 7 product modules;
index noise (`out/`, absolute-path modules) filtered out.

| # | Metric | Baseline | Target | Tool |
|---|---|---|---|---|
| M1 | Max lines per main file | 2568 | ≤ 600 | wc |
| M2 | Main files > 400 lines | 8 | ≤ 2 (pure data-model files exempt) | wc |
| M3–M6 | Modularity (dependency graph) | see below | see below | structure |
| M7 | Max public members per object/class | Phase 0 | ≤ 25 | members / outline |
| M8 | `J.`/`JOps.` uses | 322 | 0 | search_text |
| M9 | Clone groups ≥40 nodes, distinct sites | 12 (742 nodes) | ≤ 3, 0 cross-module | smart_code_duplications |
| M10 | Global mutable state (`AtomicReference`, `ConcurrentHashMap`, `var`) | 6 / 2 / 9 | 0 (pc interop documented) | search_text |
| M11 | `throw` / `null` / `try`+`Try` | 2 / 19 / 24 | 0 / interop-only / interop-only | search_text |
| M12 | Wartremover warnings (main) | Phase 0 | 0 new, then ↓ | compile log |
| M13 | Response size on fixture corpus (tokens per tool response — the product's core value) | Phase 0 golden | ≤ baseline per tool; information content unchanged (diff reviewed) | Phase 0 golden |
| M14 | Test suite + `compatGoldenAll` | green | green | ./mill prePush |
| M15 | Latency: tools/list, structure over repo | Phase 0 | ≤ +10% | timed run |

Note: `smart_code_duplications` currently emits ~440 self-groups (one location repeated 3×) and
`structure` reports phantom modules `out`/`Users` — harness dedups/filters; file separate bugs.

### Modularity metrics — scala-semantic `structure` dependency graph

Primary modularity instrument (user's call): the project's own `structure` tool, dogfooded. It gives per type
and per module Ca, Ce, instability I, layer (longest dependency chain), PageRank centrality, SCCs, over five edge
dimensions (extends, typeRef, memberType, call, implicit) + combined, plus `moduleEdges`. The harness calls
it with `limit` large enough to cover all in-project types and filters fixture/test/phantom modules.

| # | Metric | Baseline | Target |
|---|---|---|---|
| M3 | Forbidden module edges (vs allowed list), refs | 3 edges / 26 refs | 0 |
| M4 | Module cycles; type-level SCCs in main code | 0 / 0 (only fixture A#↔B#) | 0 / 0 |
| M5 | **Max layer depth** (longest type-dependency chain) — the direct over-layering measure | 12 (`Mcp.`) | ≤ 8, no rise per PR |
| M6 | Max efferent Ce of a non-codec type (god-class signal) | 45 `Analyzer#`, 24 `McpToolsSupport.` | ≤ 15 |
| M6a | Max Ca × Ce product of one type (hub that everyone uses and that uses everything) | 945 `Analyzer#` | ≤ 150 |
| M6b | Module cohesion = intra-module edge weight / (intra + outgoing cross-module edge weight), i.e. over edges *from* the module only (from `dependencies`); incoming references do not count against a module | Phase 0 per module | ≥ baseline each module; `analysis` and `mcp` +20%. References along an allowed module edge (e.g. `mcp`→`wire`, `wire`→`domain`) are not counted as outgoing: they are the intended layering, not a cohesion defect; forbidden edges are gated separately (approved by user 2026-11-28; replaces the earlier `wire` exemption) |
| M6c | Module distance from main sequence D = abs(A + I − 1); A = abstract types / types (from SemanticIndex kinds) | Phase 0 per module | `core` ≤ 0.3; no module worsens. `domain` excluded: pure data-model module, concrete and stable by design, D ≈ 1 expected; only do-nothing traits would move it (approved by user 2026-11-28). `wire` excluded likewise: API contract of concrete per-tool argument/result types; each typed tool adds a concrete type (approved by user 2026-11-29) |
| M6d | Custom infrastructure in top-10 centrality | `J.` (Ca 39), `J.V#` | none (only domain types like `Location`, `Range`) |
| M6e | Per-dimension check: `implicit` edges cross only typeclass-instance boundaries (wire codecs, cats instances) | Phase 0 | no new cross-module implicit edges outside wire |

Codec registries (`ModelCodecs.` Ce 50, `AnalysisCodecs.`) are exempt from M6: high fan-out is their purpose.
Graph-level gates also run inside `ArchitectureSuite` over `Analyzer.structure` directly, so they fail `./mill __.test`.

### LLM-judged (properties code can't measure)

Run each prompt over a **fixed sample** (the 12 largest/most-central main files + each module as a whole),
with **two judges from different families** (Claude via Agent tool, Gemini via `agy`), temperature 0,
median per item; baseline before Phase 1, rerun after each phase. Judges return strict JSON; any score
without cited evidence lines is discarded.

**J1 — Cohesion / single responsibility (per file)**
```
You are reviewing one Scala 3 source file from an MCP server that analyses SemanticDB.
Module purposes: core=index loading/lookup; pc=presentation compiler; domain=models;
analysis=query engine; wire=JSON codecs+schemas; mcp=JSON-RPC protocol+tool registry; launcher=install CLI.
File: <path>  Module: <module>
<source>

Score 1-5: does this file have ONE reason to change, and does it belong in its module?
5 = one concern, fits module purpose. 3 = 2-3 concerns or one misplaced concern. 1 = grab-bag.
Return JSON: {"score":n,"concerns":[{"name":..,"lines":"a-b","belongsIn":"<module>"}],"evidence":"..."}
```

**J2 — Abstraction-level consistency (per file)**
```
Same context. Within each function, are all statements at the same level of abstraction
(business intent vs. JSON/string/IO plumbing)? Flag functions mixing levels.
Score 1-5 (5 = every function reads at one level). JSON:
{"score":n,"mixedFunctions":[{"name":..,"lines":"a-b","levels":["..",".."]}],"evidence":".."}
```

**J3 — Reinvented library code (per file)**
```
Same context. The project uses cats, cats-effect, fs2, circe, tapir, refined, Scala 3.
List code that hand-rolls something these provide (JSON building, error handling via exceptions,
mutable state instead of Ref, manual folds instead of traverse/foldMap, ad-hoc typeclasses,
string-typed enums instead of enum/opaque types). Score 1-5 (5 = none).
JSON: {"score":n,"findings":[{"lines":"a-b","custom":"..","replaceWith":".."}]}
```

**J4 — Semantic duplication (per module, cross-file)**
```
You get all main sources of module <module> plus the public signatures of its dependencies.
Find places where the SAME concept is implemented more than once in different ways
(not textual clones — e.g. two location formatters, two ways to resolve a symbol by name,
two error-to-JSON paths). Score 1-5 (5 = each concept has one implementation).
JSON: {"score":n,"duplicates":[{"concept":"..","sites":["path:line",..],"keep":"path:line"}]}
```

**J5 — Naming & readability for a Scala newcomer (per file)**
```
You are a mid-level Scala developer new to this repo. Read the file once.
Score 1-5: can you state what each public definition does from its name and signature alone?
List names that mislead or need the body to understand. JSON:
{"score":n,"unclear":[{"name":..,"line":n,"why":".."}],"oneLineSummary":".."}
```

**J6 — Navigation probe (task-based, the business outcome)**
A fresh agent with only the repo + scala-semantic MCP answers a fixed set of 10 maintenance questions
(e.g. "where is the edit list for rename_plan computed?", "add a field to find_usages output — which files
change?", "where is server state mutated?"). Measure per question: correct (graded against a key written
at Phase 0 and updated per phase), tool calls, tokens. Target: accuracy ≥ baseline, tokens −30%.
```
You maintain this repository. Answer the question using the tools available. When done, output
JSON: {"answer":"..","files":["path:line",..]} and nothing else.
Question: <q>
```

Aggregate: J1–J5 median ≥ 4 on every sampled file after Phase 3; no file scores ≤ 2.

## Constraints

- Scala 3.8.4, Mill 1.1.7; new libs must be TASTy-compatible with 3.8.4.
- `PureKernels` stays pure (Stainless). Stryker config paths updated if files move.
- No `unsafeRun*` outside tests; `IOApp` is the only runtime.
- Each PR goes through `tree2m` (pre-push hook runs checks); Conventional-Commit titles; PR body records
  investigation, decisions, rationale, metric deltas.
- Wartremover strict warts must not regress.

## Non-goals / anti-goals

- No new tools or new features. Wire may change for simplicity, never to carry less information or more tokens.
- Not an effect migration of `launcher`.
- Anti-goal: deeper layering for its own sake (extra traits/wrappers with one impl and no effect), or
  tagless-final on pure code. A refactor that raises M6/M7 or J2 is a failure even if green.

## Calls made during review (proposals — correctable)

- **Wire freedom (user: "refactor anything"):** guard is M13 — responses may not grow in tokens or lose information.
- **Composition root:** only `mcp.Main` may depend on `core`/`pc`/`launcher` (it wires `Resource`s); the rest of
  `mcp` sees only `analysis`, `wire`, `domain`. No wrapper types to hide `core` types from `analysis`'s API.
- **Concurrency:** request handling stays sequential and in order; cancellation/timeout behavior unchanged.
  No per-request fibers. `Ref[F, Map]` suffices; `MapRef` only if profiling says so.
- **mdoc-docs:** migrated off `J` onto `wire` codecs; allowed edges `mdoc-docs→{mcp,wire,core,pc}`. Counted in M8.
- **M10/M11 counting:** class/object-level `var` + every `AtomicReference`/`ConcurrentHashMap` count. Method-local
  `var` in a referentially transparent function (hot loops in structure/duplication) is allowed — no rewrite
  that risks M15. "Interop" = `pc`, `launcher`, protobuf parsing in `core`.
- **LLM judges:** report at phase boundaries, not a per-PR gate. No temperature requirement; 3 runs per judge,
  median. A J score drop ≥ 1 on any sampled file blocks the phase from closing until explained or fixed.
- **Releases:** allowed between PRs (server works at every merge). PRs breaking Scala API use `refactor!:`
  (changelog keeps breaking types); first one triggers the major bump.

## Left to the builder

Exact service/package names and file split boundaries; whether `Analyzer` survives as a facade; fs2 vs
plain `IO` loop details; MapRef vs Ref[Map]; harness implementation; PR granularity within a phase;
the 10 J6 questions and their answer key.

## Gate changes approved by user 2026-11-29
- Text counters (null/throw/try/J./mutable refs) count code only; comments are blanked first. Baseline re-set.
- M6c abstractness ignores objects (including companions): a helper object no longer counts as a concrete type. Baseline re-set.
- New ArchitectureSuite tests: no forbidden module edges (compositionRoots = Main); mcp references core/pc/launcher symbols only from Main.scala (SemanticDB occurrence scan, nested types included); no main file over 600 lines; at most 1 clone group, none across modules.
- Rejected: the "no io.circe in analysis" rule.
