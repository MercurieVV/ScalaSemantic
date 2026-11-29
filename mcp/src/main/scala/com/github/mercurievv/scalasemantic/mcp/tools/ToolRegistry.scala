package com.github.mercurievv.scalasemantic.mcp
package tools

import com.github.mercurievv.scalasemantic.analysis.Analyzer
import com.github.mercurievv.scalasemantic.model.SourceCoverage
import io.circe.Json

/** The analysis tools exposed over MCP, with token-lean JSON rendering.
  *
  * Conventions: a symbol is a SemanticDB symbol string (e.g. `pkg/Type#method().`). Results stay
  * minimal — pass `"detailed": true` to expand the structured breakdown of a result.
  */
object ToolRegistry:

  // Each tool falls into one of three backend categories (see the per-tool comments):
  //   • PC-only      — a position/buffer-local query the presentation compiler answers in full from
  //                    the buffer alone. When `source` is given, query ONLY the PC-regenerated
  //                    document (Analyzer.bufferOnly); the stale disk index is not consulted. The PC
  //                    is authoritative for the file, so falling back to disk would only add wrong
  //                    answers on edited buffers. Without `source`, an on-disk file missing from the
  //                    compiled index falls back to the PC automatically (answers marked
  //                    `pcFallback`) instead of a bare not-found. → type_at_position, document_outline
  //   • overlay      — a query that needs the whole-project index but wants ONE file fresher (e.g. to
  //                    resolve names referenced from other files). When `source`+`uri` are given,
  //                    overlay the buffer onto the index (Analyzer.withBuffer). → method_signature
  //   • index-only   — an inherently project-wide scan with no single-file input; reads the disk
  //                    index as-is. → find_symbol, find_usages, class_hierarchy, find_overloads,
  //                    members, resolve_implicits, trace_implicit_chain, call_path
  //
  // Tool construction is split across one object per analysis service (SymbolTools, ImplicitTools,
  // SourceTools, CallGraphTools, PlanTools, StructureTools). One object building every tool came
  // within one Stryker4s mutant of the JVM's 64KB-per-method bytecode cap ("Method too large");
  // wrapping each `TypedTool.of(...)` in `toolDef` (by-name) gave each tool its own synthetic
  // method, but those still lived on ONE class and the next mutant hit the per-CLASS cap ("Class
  // too large"). Separate objects (separate class files) give each group its own budget.

  def all(
      az: Analyzer,
      root: java.nio.file.Path = java.nio.file.Paths.get("."),
      coverage: SourceCoverage = SourceCoverage.empty
  ): List[Tool] =
    val base =
      SymbolTools.tools(az, root) ++ ImplicitTools.tools(az) ++ SourceTools.tools(az, root) ++
        CallGraphTools.tools(az) ++ PlanTools.tools(az, root) ++ StructureTools.tools(az, root)
    // A partially indexed project answers "0 results" for symbols it simply never saw, which is
    // byte-identical to "this does not exist" — the evidence a "nothing uses it, delete it"
    // decision rests on. Say so on the empty answers themselves (#291).
    val tools =
      if coverage.partial then
        base.map(t => t.copy(run = a => withCoverageHint(coverage)(t.run(a))))
      else base
    // The disk index being empty means SemanticDB was never emitted/compiled for this project —
    // every index-only/overlay tool will otherwise return misleadingly plain "no results" JSON that
    // reads the same as a genuine empty match. Attach a one-line hint so the caller fixes setup
    // instead of concluding the symbol doesn't exist (or falling back to grep). type_at_position is
    // exempt: with an empty index it either answers from the automatic PC fallback (on-disk file +
    // backend — where a "index is empty, compile it" hint on a live answer would be noise) or from a
    // found:false, and its own empty-index guidance already names passing `source`.
    if az.isIndexEmpty then
      tools.map(t =>
        if t.name == "type_at_position" then t
        else t.copy(run = a => withEmptyIndexHint(t.run(a)))
      )
    else tools

  private val EmptyIndexHint =
    "SemanticDB index is empty (no *.semanticdb files found) — this project likely has not been " +
      "compiled with SemanticDB enabled yet. See the Integration doc's \"Prerequisite\" section for " +
      "how to enable it for your build tool (sbt/Mill/Gradle/scalac), then recompile. If you cannot " +
      "run the build yourself (e.g. a restricted session), call refresh_workspace with compile=true " +
      "to have the server detect and run it for you; failing that, document_outline / " +
      "annotated_source / type_at_position with the current file text passed as `source` answer " +
      "from the presentation compiler alone and need no persistent index."

  private def withEmptyIndexHint(v: Json): Json =
    v.mapObject(_.add("indexEmptyHint", Json.fromString(EmptyIndexHint)))

  /** A result is "empty" when it reports nothing found — the shape that a coverage gap and a
    * genuine absence produce identically.
    */
  private def isEmptyResult(v: Json): Boolean = v.asObject.exists: o =>
    def num(k: String) = o(k).flatMap(_.asNumber).map(_.toDouble)
    num("count").contains(0.0) || num("referenceCount").contains(0.0) ||
    o("found").contains(Json.False)

  private def coverageHint(c: SourceCoverage): String =
    s"0 results, but ${c.sources - c.indexed} of ${c.sources} Scala source files are not in the " +
      "index — this may be a coverage gap rather than an absence. Check that the build compiles " +
      "the scope this symbol lives in; for scala-cli, test sources need `--test`: " +
      "`scala-cli compile . --test --semanticdb --semanticdb-sourceroot . " +
      "--semanticdb-targetroot .semanticdb`. Call get_workspace_root for the unindexed file list, " +
      "or refresh_workspace with compile=true to have the server compile the scope itself."

  private def withCoverageHint(c: SourceCoverage)(v: Json): Json =
    v.asObject match
      case Some(o) if isEmptyResult(v) =>
        Json.fromJsonObject(o.add("coverageHint", Json.fromString(coverageHint(c))))
      case _ => v
