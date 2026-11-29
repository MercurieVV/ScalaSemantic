package com.github.mercurievv.scalasemantic.mcp
package tools

import com.github.mercurievv.scalasemantic.analysis.Analyzer
import com.github.mercurievv.scalasemantic.model.SourceCoverage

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

  /** The `tools/list` order: the registration order from before the per-service split, kept so a
    * client's tool list does not reshuffle. A tool missing here sorts last.
    */
  private val Order: Map[String, Int] = List(
    "find_symbol",
    "find_usages",
    "method_signature",
    "class_hierarchy",
    "find_overloads",
    "members",
    "type_at_position",
    "resolve_references",
    "literal_tokens",
    "contract_clauses",
    "hole_context",
    "resolve_implicits",
    "trace_implicit_chain",
    "call_path",
    "method_call_hierarchy",
    "structure",
    "document_outline",
    "annotated_source",
    "symbol_source",
    "source_around_position",
    "rename_plan",
    "batch_rename_plan",
    "move_plan",
    "extract_method_plan",
    "search_text",
    "value_flow",
    "smart_code_duplications",
    "source_ranges"
  ).zipWithIndex.toMap

  def all(
      az: Analyzer,
      root: java.nio.file.Path = java.nio.file.Paths.get("."),
      coverage: SourceCoverage = SourceCoverage.empty
  ): List[Tool] =
    val base =
      (SymbolTools.tools(az, root) ++ ImplicitTools.tools(az) ++ SourceTools.tools(az, root) ++
        CallGraphTools.tools(az) ++ PlanTools.tools(az, root) ++
        StructureTools.tools(az, root)).sortBy(t => Order.getOrElse(t.name, Order.size))
    // A partially indexed project answers "0 results" for symbols it simply never saw, which is
    // byte-identical to "this does not exist" — the evidence a "nothing uses it, delete it"
    // decision rests on. Say so on the empty answers themselves (#291).
    val tools =
      if coverage.partial then
        base.map(t => t.copy(run = a => ToolResults.withCoverageHint(coverage)(t.run(a))))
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
        else t.copy(run = a => ToolResults.withEmptyIndexHint(t.run(a)))
      )
    else tools
