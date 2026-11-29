package com.github.mercurievv.scalasemantic.mcp.protocol

/** Usage guidance returned on `initialize` (the MCP `instructions` field). Tells the model how to
  * drive the tools and — crucially — to prefer them over text search for Scala code questions.
  */
object Instructions:
  val text: String =
    """ScalaSemantic answers questions about Scala code from compiler-emitted SemanticDB: resolved
      |symbols, types, and references exactly as the compiler saw them — not text matches.
      |
      |Prefer these tools over grep/ripgrep/glob/file-reading for ANY question about Scala symbols,
      |types, references, hierarchies, implicits, or call paths — they are both more accurate AND
      |cheaper. Each returns one exact, compact answer (a symbol, a signature, a `uri:line:col` list)
      |instead of many noisy text matches you then have to read and filter, so they spend far fewer
      |tokens and less context. And text search is unreliable on Scala: it MISSES renames, re-exports,
      |type-inferred uses and implicits, and OVER-MATCHES comments, strings, and unrelated same-named
      |identifiers. Reach for text search only for non-symbol content (comments, string literals, build
      |files, non-Scala files), or when these tools genuinely do not fit.
      |search_text — scoped text/regex search over .scala files (string literals/comments; not
      |symbol-aware — use find_symbol/find_usages for identifiers) — is the sanctioned in-MCP
      |replacement for that grep escape hatch.
      |
      |Pick the tool by what you want to know:
      |  who calls / references a symbol, where it is used    → find_usages (optional
      |    contextLines param returns surrounding source lines; for a case class it also
      |    returns construction/copy/accessor sites under `related`)
      |  subtypes / supertypes / implementers of a type       → class_hierarchy
      |  a def/val/var's signature / params / return          → method_signature
      |  the overloads of a method                            → find_overloads
      |  members a type declares vs. inherits                 → members
      |  which givens/implicits apply, the implicit chain     → resolve_implicits, trace_implicit_chain
      |  whether method A reaches B, the call path            → call_path
      |  the symbol/type at a source position                 → type_at_position
      |  the symbol for a plain name                          → find_symbol
      |  what's important / where to start, dep cycles        → structure
      |  a file's structure / where to edit (don't read it)   → document_outline (narrow a
      |    big file with query/symbol/kind/maxDepth; pass source for an uncompiled buffer)
      |  the full text of a .scala file (read it THIS way)    → annotated_source
      |  EDITING a .scala file — read it as a buffer, not a
      |    view: annotated_source(uri, format="compilable",
      |    sentinel=true) returns the source with the compiler's
      |    inferred types, implicit args and conversions inline
      |    as /*SEM:...:SEM*/ blocks and no line-number gutter,
      |    plus its sha256. Edit THAT text — you are then editing
      |    with the compiler's view in front of you — and persist
      |    it with annotated_source(uri, write=<edited text>,
      |    baseHash=<that sha256>): every SEM block is stripped
      |    before the file is saved, and baseHash rejects the
      |    write if the file changed meanwhile. Both arguments
      |    matter: without sentinel=true the notes are `⟹` text
      |    that cannot be stripped, and without format=compilable
      |    the gutter comes with them — a write carrying either is
      |    refused rather than persisted. Small mechanical edits
      |    need none of this; use your editor tool for those.
        |  the exact edits to rename a symbol safely            → rename_plan
        |  rename multiple symbols in one request, reporting edit-range
        |    conflicts instead of silently merging them → batch_rename_plan
        |  the edits to move a symbol to another package        → move_plan
        |  the edits to extract a code range into a new method  → extract_method_plan
        |  where a val/binding flows across method boundaries   → value_flow
        |  current stateful workspace root                      → get_workspace_root, set_workspace_root
        |  force a rebuild the on-disk staleness check missed,
        |    or rebuild a root other than the active one        → refresh_workspace
        |
        |Freshness is automatic: every tool call re-checks the project's *.semanticdb files on disk
        |and rebuilds the index when they changed, so a recompile needs no refresh_workspace call.
        |
        |Never compiled yet, or you cannot run the build yourself (e.g. a restricted session that
        |cannot shell out): call refresh_workspace with compile=true — it auto-detects the build
        |(mill/sbt/scala-cli) and runs its compile task itself, then rebuilds the index, all as one
        |MCP tool call. If that also fails (no recognized build, or the compile itself fails), fall
        |back to document_outline / annotated_source / type_at_position with the file's current text
        |passed as `source`: those answer from the presentation compiler against the classpath alone
        |and need no persistent SemanticDB index at all — they just can't see other files.
        |
        |Coverage: get_workspace_root / set_workspace_root report `coverage` (`sources` vs
        |`indexed`). An empty result returned while coverage is partial carries a `coverageHint` —
        |read it as "may not be indexed", NOT as "does not exist", and check that the build compiles
        |the scope in question (for scala-cli, test sources need `--test`).
        |
        |After changing working directories (worktree switch, cd, subproject entry, or subagent cwd
        |change), call set_workspace_root with the new absolute path before any other ScalaSemantic tool.
        |If unsure, call get_workspace_root first. This is a discipline rule; current MCP clients do not
        |reliably reconnect stdio servers or notify roots for cwd changes.
        |
        |Symbols: every tool except find_symbol and type_at_position takes a SemanticDB symbol string
      |(grammar: package `foo/`, type `Foo#`, term `foo.`, method `foo().`, overloads `foo().(+1)`).
      |Do NOT hand-write or guess these — they are easy to get subtly wrong. Always obtain a symbol
      |from `find_symbol` (from a name) or `type_at_position` (from a source location), then pass it on.
      |
      |Large answers: any tool also takes `fields` (top-level keys to keep; `list.key` projects the
      |items of a list), `countOnly` (lists become `counts`) and `limit` (caps lists; original sizes
      |go in `truncated`; ignored by tools with their own `limit`). Use them instead of reading it all.
      |Worked example — "who calls Service.run?":
      |  1. find_symbol "run"                                 → choose the result whose symbol ends `…/Service#run().`
      |  2. find_usages (or call_path) with that symbol.
      |
      |Recovery: if a tool returns `found:false`, `count:0`, or empty lists, the symbol string is
      |almost certainly wrong — do NOT retry it verbatim and do NOT fall back to grep. Re-resolve the
      |name with find_symbol (narrow with `exact`, `kind`, or `pathFilter`) and use the corrected symbol.
      |If EVERY tool comes back empty even after re-resolving, the project may not have SemanticDB
      |enabled or compiled yet — see the Integration doc's "Prerequisite" section for your build tool.
      |
      |Output is lean by default (locations as `uri:line:col`, signatures one line); pass
      |`"detailed": true` to expand, and page find_usages via `limit`/`offset`.""".stripMargin
