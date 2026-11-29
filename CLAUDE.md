# ScalaSemantic

MCP server doing deep semantic analysis on Scala projects via SemanticDB — capabilities beyond standard LSP/Metals.

## Stack
- Scala 3.8.4, Mill 1.1.7 (build tool; `build.sbt`/`project/` deleted; Maven Central publish is Mill-native via `SonatypeCentralPublishModule`, see `docs/MILL_MIGRATION.md`)
- `org.scalameta:scalameta:4.13.9` — SemanticDB protobuf API (`scala.meta.internal.semanticdb`)
- `io.circe:circe-core/circe-parser:0.14.17` — JSON for the MCP wire protocol; `tapir-core` derives JSON Schema (ADR 0006)
- `org.scalameta:munit:1.2.3` — tests
- `semanticdbEnabled := true` — project emits its own SemanticDB; analyzer dogfoods on this repo.

## Layout
Mill modules (layer per module; `launcher` omitted here), package base `com.github.mercurievv.scalasemantic`:
```
core/      …​.semanticdb   SemanticIndex — loads/indexes *.semanticdb (no JSON, no MCP)
pc/        …​.pc, …​.pc.classpath   presentation-compiler backend, hole context; ClasspathResolver; dependsOn core
domain/    …​.model        plain result models + validated input types (JSON-free, engine-free); dependsOn core
analysis/  …​.analysis      the query engine; dependsOn core, pc, domain
             Analyzer            service record: ctx + symbols/source/implicits/callGraph/plans/structure, no logic
             AnalysisContext     shared index + PC context the services are built from; ProjectIndex (index loading,
                                 coverage, fingerprint) and PcBackendPool (per-module PC backends) are the seams
                                 mcp uses instead of touching core/pc
             .symbols .source .implicits .callgraph .plans .structure   one *Service per tool group + pure helpers
             .render (TypeRenderer)   PureKernels (Stainless-verified, stays pure)
wire/      …​.wire, …​.wire.api   the API contract: tool argument + result types (api), circe codecs and tapir schemas; dependsOn domain
mcp/       …​.mcp, Main    stdio JSON-RPC server + tool registry, entrypoint; dependsOn analysis, wire (test->test too)
             .protocol   McpServer (request loop, dispatch), JsonRpc (protocol types), Instructions
             .tools      one *Tools file per analysis service + ToolRegistry (hints, ordering), ToolResults
             .workspace  workspace-root / refresh tools
             ServerState current workspace state (AtomicReference; becomes a Ref in Phase 2), TypedTool, BatchTool
```
Allowed module edges: `pc→core`, `analysis→{core,pc,domain}`, `wire→domain`, `mcp→{analysis,wire,domain}`;
only `Main` (composition root) reaches `core`/`pc`/`launcher` from `mcp`. Gated by `ArchitectureSuite` /
`RefactorMetrics` against `reports/refactor-metrics/ratchet.json`.
SemanticDB is emitted per module under `out/<module>/compile.dest/classes/META-INF/semanticdb/**`.
Dogfood tests load `SemanticIndex.fromProject(".")` (repo root) so they see every module's output;
unforked tests run with cwd = repo root. `mcp` test-depends on `analysis` so fixtures compile first.
Mill leaves orphan `*.semanticdb` under `out/` for moved/deleted sources; delete them (or `./mill clean`) if dogfood
tests see stale symbols.

## Architecture
3 layers: **MCP stdio JSON-RPC** → **analysis engine** → **SemanticIndex**.
- No Scala MCP SDK exists — JSON-RPC is hand-rolled over stdin/stdout with circe.
- Signature rendering is a custom `Type`/`Signature` printer; implicit params detected via `SymbolInformation.Property.IMPLICIT` bitmask.
- Call graph: edges from `SymbolOccurrence` references within a method's definition range; BFS for path-find.

## MCP tools (target surface)
find-usages, method-signature, class-hierarchy, resolve-implicits, trait-vs-local-members,
type-at-position, cross-file-refs, find-overloads, trace-implicit-chain, call-graph-path,
rename-plan, move-plan, extract-method-plan.

## Conventions
- Symbol strings follow SemanticDB grammar (descriptors end in `#` type, `.` term, `/` package, `(...)` method disambig).
- Domain (`domain`, package `…​.model`) is JSON-free and engine-free. The API (`wire.api`: per-tool argument and result types, deliberately compact projections of the domain) owns its circe `Encoder`/`Decoder` and tapir `Schema`, each derived once; `mcp` only builds them.
- Validate every feature by dogfooding against this repo's own SemanticDB.
- New scripts under `scripts/` should preferably be written as scala-cli scripts (`.sc`, `#!/usr/bin/env scala-cli`
  shebang, `//> using scala 3.8.4`), not shell — see `scripts/smoke-tests-local-run/smoke-test-mill.sc` or `scripts/compare_grep.sc` for
  the house style. Plain `.sh` remains fine for thin wrappers/glue that only shell out to other tools.

## LLM task design
When an LLM/agent creates tasks, examples, fixtures, or test scenarios for this project:
- Make them representative of real Scala codebases and workflows, not toy-only cases.
- Write for Scala coders as the primary audience; use idiomatic Scala terminology and examples.
- Prefer tasks that save LLM tokens/context by producing compact, high-signal semantic answers.
- For tests, use the best available practices for this repo: dogfood against SemanticDB output,
  cover realistic edge cases, and keep assertions focused on externally useful behavior.

## Claude agentic task flow
When using Claude/agentic workflows to organize project tasks:
- Use `.claude/skills/task-splitting-evaluation/SKILL.md` before implementation to evaluate open
  tasks, split broad work into bounded subtasks, choose the preferred LLM/model for every executable
  leaf, and write those notes back into task comments.
- The flow is implemented by `.claude/agents/task-prioritizer.md` and
  `.claude/agents/task-plan-architect.md`.

## Build / test
```
./mill __.compile   # regenerates SemanticDB for all modules
./mill __.test
./mill prePush      # clean; checkFormatAll; compatGoldenAll; test all 4 modules; stainlessVerify
./mill mcp.runMain com.github.mercurievv.scalasemantic.mcpServer <root>  # start the server
```
`scalafixAll` is NOT in `prePush` right now — no Mill 1.x build of `mill-scalafix` exists yet
(see `docs/MILL_MIGRATION.md` §2). `build.sbt`/`project/` are gone; do not use `sbt` at all.

Agent worktrees live at `./.worktrees/<branch>`. See `scripts/worktree-new.sh`.

For worktree PR flow, use `./tree2m [--remote origin] [--base master] [--title TITLE] [--body BODY] [--draft] <branch> <commit-message>`.
`<branch>` is the new branch name, `<commit-message>` is passed to `git commit -m`, `--title`
overrides the PR title, `--body` overrides the PR body, `--base` selects the target branch, and
`--draft` opens a draft PR. The script creates the branch, stages all files, commits, pushes, waits
for the push-triggered CI workflow to pass, and merges the PR with squash merge using a strict
fail-fast chain. If the branch or PR already exists, `tree2m` reuses it: it adds another commit to
the existing branch, pushes, and reuses the existing PR instead of creating a duplicate. Do not pre-run
Mill checks (`compile`, `test`, `scalafmt`) before `tree2m`; the repository pre-push hook already
runs them. When an LLM/agent is asked to run `tree2m`, it should generate an appropriate branch
name, commit message, PR title, and PR body from the current change instead of asking the user for
those parameters.

## Releasing
PR-based: branch protection on master, squash-merge PRs with **Conventional-Commit titles**
(`feat:`, `fix:`, `perf:`, `feat(scope)!:` for breaking; `docs/refactor/test/chore/ci/build/style`
for everything else). Version is the git tag (`vX.Y.Z`); pushing a tag publishes to Maven Central
via Mill (`SonatypeCentralPublishModule/publishAll`, signed with the `PGP_*` secrets).

Cut a release on demand: `scripts/bump-{fix,minor,major}.sh` tags the latest `origin/master` commit
and pushes the tag (no opt-in — pushing is unconditional). The tag push drives CI: Maven publish +
the GitHub Release.

**Release notes are GENERATED — never hand-edit them.** [`scripts/changelog.sh`](scripts/changelog.sh)
keeps only user-facing Conventional-Commit types (`feat`/`fix`/`perf` + breaking) and OMITS
docs/refactor/test/chore; it feeds both the GitHub Release body and `docs/RELEASE_NOTES.md` (rebuilt
by [`scripts/gen-release-notes.sh`](scripts/gen-release-notes.sh) at site-build time, hence
gitignored). So note quality == PR-title quality — write good titles. Process:
[`docs/RELEASING.md`](docs/RELEASING.md).

## Scala Code Rules
@SCALA_SEMANTIC_RULES.md

@scala-rules.md
