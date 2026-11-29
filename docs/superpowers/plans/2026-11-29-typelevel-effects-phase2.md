# Typelevel Effects — Phase 2 (+ Phase 3 outline) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Move the effects out to the edge on top of the Phase 1 service interfaces. Main becomes an `IOApp` with a
sequential fs2 stdio loop. Server state moves into `Ref`/`MapRef`, and the index and PC lifecycle into `Resource`.
File, classpath and PC IO gets `F[_]`, while the pure query services stay pure functions.

**Architecture:** Outside-in. Add the deps first and prove that they read under Scala 3.8.4. Then split
state-building out of `McpServer` (`ServerAssembly`). Then make `Main` an `IOApp` with the fs2 loop and `Tool[F]`, so
that every caller is in `F` before `ServerState` becomes a `Ref` holder created in `Main.run`. Then add `Resource`
for the PC pool and the index, then push `F[_]: Sync` into `SourceContext`/`SourceService` reads and `ClasspathResolver` discovery.
Synchronous analysis calls are wrapped in `Sync[F].blocking` at the tool edge (`TypedTool`), not inside services.

**Tech Stack:** Scala 3.8.4, Mill 1.1.7, cats-core, cats-effect 3.6.x, fs2-core/fs2-io 3.x (exact versions pinned in
Task 1 after the TASTy check), circe 0.14.17, tapir-core 1.13.33, munit 1.2.3, munit-cats-effect.

**Spec:** `docs/superpowers/specs/2026-11-27-modularity-typelevel-refactor-design.md` (Phase 2, Phase 3; metrics
M10, M11, M14, M15). Phase 1 results: `reports/refactor-metrics/phase1-summary.md`.

## Global Constraints

- Scala 3.8.4 / Mill 1.1.7; never use sbt.
- Every new dependency must be readable by Scala 3.8.4 (TASTy ≤ 28.8). tapir is capped at 1.13.33 for this reason;
  apply the same check to cats/cats-effect/fs2/munit-cats-effect.
- Nothing frozen: Scala API and wire output may change; every golden diff is reviewed in its PR.
- Response size per tool on the golden corpus must not grow (M13); information content unchanged.
- Allowed module edges: `pc→core`; `domain→∅`; `analysis→{core,pc,domain}`; `wire→domain`;
  `mcp→{analysis,wire,domain}`; `mcp.Main→{core,pc,launcher}` (composition root only). Third-party deps are not edges.
- Pure services (`SymbolService`, `ImplicitService`, `CallGraphService`, `PlanService`, `StructureService`,
  the `SymbolQueries`/`TypeRenderer` helpers, `PureKernels`) take no `F`. `PureKernels` stays Stainless-verified.
- Abstract over `F[_]` with the weakest typeclass that compiles (`Sync`, `Concurrent`, `Async`); `IO` appears only
  in `Main`/`ToolCli` and tests. Never `unsafeRun*`; tests extend `munit.CatsEffectSuite`.
- `Ref`/`MapRef`/`Deferred`/`Resource` replace `AtomicReference`/`ConcurrentHashMap`/lazy init. Java-interop
  mutable state is allowed only in `pc` and `launcher`, with a one-line comment saying why.
- The stdio loop is sequential: one request is answered before the next is read. No new concurrency semantics.
- No metric may worsen in any PR (ratchet); `ratchet.json` and the gate files are controller-owned.
- No new features, no new tools. Anti-goal: tagless-final traits with one impl and no effect (those are Phase 3,
  and only where an effect exists).
- Every task = one PR via `./tree2m` (pre-push hook runs checks — do not pre-run them). Titles: `refactor!:` when a
  library-module public API changes, else `refactor:`/`build:`/`test:`. PR body: investigation, decisions,
  rationale, metric deltas (paste the `RefactorMetrics` diff).
- Read/edit `.scala` only through scala-semantic MCP tools. After an `annotated_source` write, check `git diff` for
  `SEM:` leakage in multi-line strings.
- Before every metrics run, delete orphan `*.semanticdb` under `out/` for deleted sources.

## Review Focus

1. **Index freshness with `Ref` state.** A recompile mid-session must still be picked up by `ensureFresh`. A
   state read once at startup and then closed over would serve stale answers. Test: Task 4,
   `McpFreshnessSuite` "fresh index after recompile through the Ref-backed state".
2. **Errors stay tool errors.** Once `run` lives in `F`, a thrown exception or a `raiseError` inside a tool must
   still come back as an MCP result with `isError: true`, not a JSON-RPC protocol error and not a dead loop. Test:
   Task 3, `McpStdioSuite` "tool failure → isError result, loop continues".
3. **Malformed stdin and EOF.** A non-JSON line gets no reply, as in Phase 1 (`RpcError.ParseError` in `JsonRpc.scala`
   is documented as not sent), and the next request is still served. The skip is kept on purpose: an unparsable line
   has no `id`, JSON-RPC 2.0 would answer it with `"id": null`, and MCP's `JSONRPCError` requires a non-null
   `RequestId`, so a client cannot route that reply. EOF ends the stream cleanly and releases the PC pool. Test:
   Task 3, `McpStdioSuite` "non-JSON line is skipped, next request answered"; Task 5, "EOF releases resources".
4. **PC backends released exactly once.** `set_workspace_root` switches pools, and shutdown closes every backend
   once, including when a close fails. Test: Task 5, `PcBackendPoolResourceSuite` "release closes each backend
   once; a failing close does not skip the others".
5. **Response order and stdout purity.** Responses come back in request order, and nothing but JSON-RPC lines
   reaches stdout: logs go to the file logger or stderr. Test: Task 3, `McpStdioSuite` "two requests → two responses
   in order, no extra lines".

---

## Phase 2 — effects, outside-in

### Task 1: Typelevel deps + TASTy compatibility check

**Files:**
- Modify: `build.mill` (object `V`: `cats`, `catsEffect`, `fs2`, `munitCatsEffect`; drop `catsEffectTest`, use
  `V.catsEffect` in `pc.test`)
- Create: `scripts/tasty-check.sc` (scala-cli, house style)
- Test: `mcp/src/test/scala/com/github/mercurievv/scalasemantic/mcp/EffectsSmokeSuite.scala`

**Interfaces:**
- Produces: main deps `cats-effect` (brings cats-core and cats-effect-kernel) on `core`, `pc`, `analysis`, `mcp`;
  `fs2-core` + `fs2-io` on `mcp` only; test dep `munit-cats-effect` on every module that gets `F` code.
- `scripts/tasty-check.sc <coursier-coords...>` exits 1 when any class file in the resolved jars carries a TASTy
  major.minor above 28.8 (Scala 3.8), printing `<artifact> <tasty version>`.

- [ ] **Step 1:** Write `scripts/tasty-check.sc`. Resolve the coordinates with coursier's API, read the `.tasty`
  header (magic `0x5CA1AB1F`, then major/minor varints) of the first `.tasty` entry per jar, and compare.
- [ ] **Step 2:** Run it on the candidate latest versions of cats-core, cats-effect, fs2-core, fs2-io and
  munit-cats-effect. Pin the newest version of each that passes, and record the rejected ones in a `build.mill`
  comment next to `V`, like the tapir note.
- [ ] **Step 3: Failing test** `EffectsSmokeSuite extends CatsEffectSuite`:
  `test("fs2 lines round-trip under IO")` asserts
  `Stream("a\nb\n").through(fs2.text.lines).filter(_.nonEmpty).compile.toList` is `List("a", "b")`.
- [ ] **Step 4:** Add the deps. `./mill mcp.test.testOnly ...EffectsSmokeSuite` PASS, and `./mill __.compile` is clean.
- [ ] **Step 5:** Check that the proguard/launcher assembly keeps `cats.**` and `fs2.**` (add an `fs2` keep rule next
  to the existing `cats` one), and that the assembled jar answers `tools/list` (smoke script
  `scripts/smoke-tests-local-run/smoke-test-mill.sc`).
- [ ] **Step 6: PR** — `build: add cats-effect and fs2 main dependencies`.

### Task 2: `ServerAssembly` — state-building out of `McpServer`; break the protocol↔mcp mutual import

**Files:**
- Create: `mcp/src/main/scala/com/github/mercurievv/scalasemantic/mcp/ServerAssembly.scala` (moves from
  `McpServer`: `toolsFor`, `workspaceTools`, `unresolvedRootTools`, `buildState`, `stateOf`; `stateFactory` is
  removed and becomes a constructor parameter)
- Modify: `mcp/.../mcp/protocol/McpServer.scala`, `mcp/.../mcp/workspace/WorkspaceTools.scala`, `Main.scala`
- Test: `mcp/src/test/scala/com/github/mercurievv/scalasemantic/mcp/PackageBoundarySuite.scala`

**Interfaces:**
- Produces: `object ServerAssembly { def toolsFor(az: Analyzer, root: Path, coverage: SourceCoverage): List[Tool];
  def buildState(startRoot: Path, classpath: Option[String], rootPath: Path, log: String => Unit): McpState;
  def stateOf(root: Path, pc: Option[(PcBackendPool, String)]): McpState }`. These are today's signatures, moved.
- `McpServer` keeps only the protocol: `handle`, `respond`, `process`, `runToolGuarded`, `shapedResult`,
  `toolResult`, `ok`, `err` and the constants. It receives `tools` and a `Path => McpState` factory as arguments.
- Package rule: `mcp.protocol` references only `mcp.Tool`, `mcp.ResultShaping`, `mcp.Logging`,
  `mcp.OutputSchemaResources` (`resources/list`, `resources/read`, `structuredDefault`), `mcp.McpState` (the type
  the `Path => McpState` factory returns), `wire`, `domain`. Nothing under `mcp.protocol` references `mcp.tools`,
  `mcp.workspace`, `ServerState` or `ServerAssembly`.

- [ ] **Step 1: Failing test** `PackageBoundarySuite`: `test("mcp.protocol does not depend on tools, workspace or state")`.
  Over `SemanticIndex.fromProject(".")`, take every occurrence in documents under `mcp/src/main/.../mcp/protocol/`
  whose symbol starts with `.../mcp/tools/`, `.../mcp/workspace/`, `.../mcp/ServerState.` or
  `.../mcp/ServerAssembly.`, and assert the list is empty (the message lists `uri:line symbol`).
- [ ] **Step 2:** FAIL (`McpServer` uses `ServerState` and `WorkspaceTools`).
- [ ] **Step 3:** Use `move_plan` for each moved def. `Main` wires the factory. `WorkspaceTools` takes the state
  operations as parameters instead of reaching into `McpServer`.
- [ ] **Step 4:** Run `./mill mcp.test` → green (especially `McpFreshnessSuite`, `UnresolvedRootSuite`,
  `RefreshWorkspaceCompileSuite`). `mutableGlobals` drops by 1 (`stateFactory`).
- [ ] **Step 5: PR** — `refactor: move server state assembly out of McpServer`.

### Task 3: `Main` → `IOApp`; sequential fs2 stdio loop; `ToolCli` without `sys.exit`

**Files:**
- Modify: `mcp/.../Main.scala` (`object Main extends IOApp`), `mcp/.../mcp/protocol/McpServer.scala` (`serve`,
  `runLoop`, `runLoopWithTools`, `process`, `callOnce`), `mcp/.../mcp/ToolCli.scala`, `mcp/.../mcp/Tool.scala`,
  `mcp/.../mcp/TypedTool.scala`, `mcp/.../mcp/Logging.scala`
- Test: `mcp/src/test/scala/com/github/mercurievv/scalasemantic/mcp/McpStdioSuite.scala` (new), `ToolCliSuite`

**Interfaces:**
- Consumes: `ServerAssembly` (Task 2). `ServerState` is still the Atomic-backed object here (Task 4 converts it), and the PC pool is still closed by `close()` (Task 5 converts it).
- Produces:
  - `final case class Tool[F[_]](name: String, description: String, inputSchema: Json, run: Json => F[Json], outputSchema: Option[Json])`.
    `TypedTool.of` wraps the synchronous service call in `Sync[F].blocking`.
  - `object McpServer { def handleLine[F[_]: Sync](tools: F[List[Tool[F]]], onToolCall: (String, Json) => F[Unit], structured: Boolean)(line: String): F[Option[String]];
    def serveStream[F[_]: Sync](lines: Stream[F, String], ...): Stream[F, String] }`, implemented as
    `lines.filter(_.trim.nonEmpty).evalMap(handleLine(...)).unNone`, which is sequential by construction.
  - `Main.run(args: List[String]): IO[ExitCode]`: `fs2.io.stdinUtf8[IO](4096).through(text.lines)` →
    `serveStream` → `.map(_ + "\n").through(text.utf8.encode).through(fs2.io.stdout)`, with the PC pool closed by `Stream.bracket` until Task 5 makes it a `Resource`.
  - `ToolCli.run(args: List[String]): IO[ExitCode]`: usage error → `ExitCode(2)`, tool error → `ExitCode(1)`.
    `exitWith` is removed.

- [ ] **Step 1: Failing tests** `McpStdioSuite extends CatsEffectSuite` (in-memory `Stream.emits(lines)`, fake tools):
  - `test("two requests → two responses in order, no extra lines")`
  - `test("non-JSON line is skipped, next request answered")`: a non-JSON line followed by a valid request gives
    exactly one output line, the result of the second (Phase 1 behaviour, see Review Focus 3; no `-32700` is sent).
  - `test("tool failure → isError result, loop continues")`: a tool raising `RuntimeException("boom")` gives a result
    with `isError: true` and text containing `boom`, and the next request is answered.
  - `test("EOF ends the stream and runs the shutdown finalizer")`: a `Stream.bracket` finalizer counter is 1 after completion.
  - `ToolCliSuite`: `test("unknown tool → ExitCode(1)")`, `test("missing --tool → ExitCode(2)")`.
- [ ] **Step 2:** FAIL. **Step 3:** Implement. Remove the `Iterator`-based `process`, and port its tests to
  `serveStream`. Logging writes only to the file logger or stderr.
- [ ] **Step 4:** Run `./mill mcp.test` → green. Run the smoke script against the assembled jar. Time `tools/list`
  and `structure` over the repo (M15) and record both in the PR body; this PR sets the M15 baseline, since Phase 0
  never captured one.
- [ ] **Step 5: PR** — `refactor!: IOApp entrypoint and fs2 stdio loop`.

### Task 4: `ServerState` → `Ref` / `MapRef`

**Files:**
- Modify: `mcp/.../mcp/ServerState.scala` (object → final class), `ServerAssembly.scala`, `WorkspaceTools.scala`,
  `TypedTool.scala`, `Main.scala`
- Test: `mcp/src/test/scala/com/github/mercurievv/scalasemantic/mcp/ServerStateSuite.scala` (new), `McpFreshnessSuite`

**Interfaces:**
- Consumes: `ServerAssembly.buildState` (Task 2); `Tool[F]` and the `IOApp` wiring (Task 3), so every caller is already in `F`.
- Produces:
  `final class ServerState[F[_]: Sync](current: Ref[F, Option[McpState]], cache: MapRef[F, Path, Option[McpState]],
  log: Ref[F, String => F[Unit]])`, with
  `def currentState: F[Option[McpState]]`, `def currentRoot: F[Path]`,
  `def activeTools(fallback: List[Tool[F]]): F[List[Tool[F]]]` (the `Tool[F]` of Task 3), `def activateState(next: McpState): F[Unit]`,
  `def rebuildState(root: Path, reason: String, build: Path => F[McpState]): F[McpState]`,
  `def ensureFresh(build: Path => F[McpState]): F[Unit]`,
  `def selectRoot(root: Path, build: Path => F[McpState]): F[(McpState, Boolean)]`;
  `object ServerState { def create[F[_]: Sync]: F[ServerState[F]] }`.
- `TypedTool` logs unknown args through a `String => F[Unit]` passed in, not through a global.

- [ ] **Step 1: Failing tests** `ServerStateSuite extends CatsEffectSuite`:
  - `test("selectRoot caches per root: second call reuses, reports switched=false")`: build counter = 1 after two calls on the same root.
  - `test("ensureFresh rebuilds when the fingerprint changed")`: a fake `build` returning a new fingerprint; `currentState` holds the rebuilt state.
  - `test("activateState replaces the current state atomically")`.
  - `McpFreshnessSuite`: `test("fresh index after recompile through the Ref-backed state")`.
- [ ] **Step 2:** FAIL (no class `ServerState[F]`).
- [ ] **Step 3:** Implement. The `fingerprint` comparison stays the existing `ProjectIndex.fingerprint`, wrapped in
  `Sync[F].blocking`. `Main.run` creates the state with `ServerState.create[IO]` and passes it to `ServerAssembly`/`WorkspaceTools`.
- [ ] **Step 4:** Run `./mill mcp.test` → green. `mutableGlobals` −3 (`state`, `stateCache`, `log`).
- [ ] **Step 5: PR** — `refactor!: server state in Ref/MapRef`.

### Task 5: `Resource` for the PC backend pool and index loading

**Files:**
- Create: `core/src/main/scala/com/github/mercurievv/scalasemantic/semanticdb/SemanticIndexLoader.scala`
- Modify: `analysis/.../analysis/PcBackendPool.scala`, `analysis/.../analysis/AnalysisContext.scala` (`ProjectIndex`),
  `pc/.../pc/PresentationCompilerBackend.scala`, `ServerAssembly.scala`
- Test: `analysis/src/test/scala/com/github/mercurievv/scalasemantic/analysis/PcBackendPoolResourceSuite.scala`,
  `core/src/test/scala/com/github/mercurievv/scalasemantic/semanticdb/SemanticIndexLoaderSuite.scala`

**Interfaces:**
- Consumes: `ServerState[F]` (Task 4), `Main.run` (Task 3).
- Produces:
  - `object SemanticIndexLoader { def fromProject[F[_]: Sync](root: Path): F[SemanticIndex]; def fromRoots[F[_]: Sync](roots: Seq[Path]): F[SemanticIndex] }`:
    `Sync[F].blocking` around today's `SemanticIndex.fromProject`/`fromRoots`. The synchronous ones stay for the
    Stainless/dogfood tests.
  - `object PcBackendPool { def resource[F[_]: Sync](moduleFor: String => Option[PcModule], workspace: Path, log: String => Unit): Resource[F, PcBackendPool] }`.
    Release = `closeAll`, collecting failures and logging each one. `close()` becomes private.
  - The lazy per-module memo moves into `pc` as `final class PresentationCompilerBackends` (Java-interop scope:
    the backend is a Java object booted on first use; the comment says so). `PcBackendPool` holds it, so analysis
    keeps no `ConcurrentHashMap`.
  - `ProjectIndex.load[F[_]: Sync](root: String, pool: Option[PcBackendPool]): F[AnalysisContext]`.

- [ ] **Step 1: Failing tests** `PcBackendPoolResourceSuite extends CatsEffectSuite`:
  - `test("release closes each backend once; a failing close does not skip the others")`: three fake backends, the
    second throws on close; after `use`, the close counters are `1,1,1` and the logged failures are `1`.
  - `test("backend is created lazily and reused per module")`.
  - `SemanticIndexLoaderSuite`: `test("fromProject(F) equals the synchronous fromProject on the repo")` (same
    document count and symbol set).
- [ ] **Step 2:** FAIL. **Step 3:** Implement. `ServerAssembly.buildState` returns `Resource[F, McpState]`, and
  switching roots in `ServerState.selectRoot` releases the previous pool's resource via the stored finalizer
  (`Resource.allocated` held in the cache entry). This also fixes a pre-existing leak: today the stale branch of
  `ServerState.selectRoot` drops the cached entry (`stateCache.remove(root)`) without closing its PC backends,
  while `rebuildState` does close them. Add `test("selectRoot on a stale root releases the dropped state's pool")`
  to `PcBackendPoolResourceSuite` or `ServerStateSuite`: after a fingerprint change and a second `selectRoot`, the
  first pool's release counter is 1.
- [ ] **Step 4:** In `McpStdioSuite`, replace the Task 3 bracket test with `test("EOF releases resources")`: the pool release counter is 1 after the stream completes. Run `./mill core.test analysis.test pc.test mcp.test` → green. `mutableGlobals` −1 (`backends`).
- [ ] **Step 5: PR** — `refactor!: Resource-managed PC pool and index loading`.

### Task 6: `F` into source reads and classpath discovery

**Files:**
- Modify: `analysis/.../analysis/source/SourceContext.scala` (`readFileText`, `readFileBytes`, `sourceSnippet`,
  `withContext`, `scalaFilesUnder`, `pcFallback`, `unindexedFallback`), `analysis/.../analysis/source/SourceService.scala`
  (`definitionExcerpt`, `holeContext`), `analysis/.../analysis/source/RangeRendering.scala`,
  `pc/.../pc/classpath/ClasspathResolver.scala` (`resolveClasspath*`, `discoverClasspathMetadata*`,
  `scanVisibleClasspathMetadata`, `*MetadataFilesIn`, `readModules`), the mcp tool files that call them
- Test: existing source and classpath suites ported to `CatsEffectSuite`, plus
  `analysis/src/test/scala/com/github/mercurievv/scalasemantic/analysis/source/SourceContextEffectSuite.scala`

**Interfaces:**
- Produces: `def readFileText[F[_]: Sync](file: Path): F[Option[String]]`; the same shape for `readFileBytes`,
  `sourceSnippet`, `withContext`, `scalaFilesUnder`, `pcFallback`, `unindexedFallback`;
  `SourceService#definitionExcerpt[F[_]: Sync](root: Path, symbol: String, maxLines: Int): F[Option[String]]`;
  `ClasspathResolver.resolveClasspathWithSource[F[_]: Sync](spec: Option[String], rootPath: Path): F[Option[ResolvedClasspathWithSource]]`,
  with the same shape for the discovery functions. Pure helpers (`linesAround`, `offsetOf`, `splitClasspath`,
  `resolvePath`, `pathForUri`, `moduleFor`, `classpathFor`) stay pure.
- `Analyzer#unindexedFallback` becomes `F`-returning; the pure services keep taking already-read text.

- [ ] **Step 1: Failing tests** `SourceContextEffectSuite`: `test("missing file → None, not an exception")`,
  `test("withContext over 3 locations reads each file once")` (a counting reader), and
  `test("unindexed file still falls back with pcFallback=true")` (keeps `AnnotatedSourcePcFallbackSuite` meaning).
- [ ] **Step 2:** FAIL. **Step 3:** Implement, removing the `try`/`Try` around file IO in favour of
  `Sync[F].blocking(...).attempt`. Split this task into 6a (source) and 6b (classpath) if the diff exceeds about 600 lines.
- [ ] **Step 4:** Run `./mill __.test` and `compatGoldenAll` → green; goldens byte-identical (M13). `tries` drops.
- [ ] **Step 5: PR** — `refactor!: effectful source reads and classpath discovery`.

### Task 7: Phase 2 close-out

- [ ] **Step 1:** Delete orphan `*.semanticdb`, then run `RefactorMetrics phase2`. Check M10: 0 outside `pc`/`launcher`
  interop; the two method-local `AtomicReference`s in `LauncherDoctor`/`WorkspaceTools` are interop or move to `Ref`.
  Also check M14 green and M15 ≤ +10% of the Task 3 baseline.
- [ ] **Step 2:** `scala-cli run scripts/llm-judge/run-judges.sc -- --label phase2 --runs 3 --judges claude,gemini`.
  Before the run, update `sample.json` `phase2Successors` and the J6 key for moved symbols. Fix or explain any drop of 1 or more.
- [ ] **Step 3:** Write `reports/refactor-metrics/phase2-summary.md` (baseline / phase 1 / phase 2), update the
  `CLAUDE.md` Layout and `stryker4s.conf`, and open the PR `docs: phase 2 refactor metrics summary`.

---

## Phase 3 — tighten (outline; full plan written at Phase 2 close-out)

- **`ToolError` ADT** (enum: `NotFound`, `Ambiguous(candidates)`, `BadArgument`, `NotIndexed`, `Internal`), mapped to
  the MCP `isError` result in one place. `TypedTool` stops collapsing `Either` into `sys.error` (J3 drop in
  TypedTool.scala). `ResolutionError.message`/`phrase` move out of `domain` next to it (J1/J2 drop in Models.scala).
  `PlanService.batchRenamePlan` already returns `Either[String, BatchRenamePlan]`, so it needs no change.
- **Residual `try`/`null`**: 0 outside `pc`/`launcher` interop and protobuf parsing in `core`. The counters become
  comment-free first, if the user approves gate item (a).
- **`DocsMode` enum** for `ViewOpts.docs` (J2 drop in ToolArgs.scala).
- **Tagless-final service traits only where an effect exists** (source reads, classpath, PC), never for the pure services.
- **Ratchet → spec targets**: M2 ≤ 2 (split LauncherGuardHook, McpServer, HoleContext), M5 ≤ 8, M6 ≤ 15,
  M6c core ≤ 0.3, J1–J5 median ≥ 4 with no file ≤ 2, J6 tokens −30%.
