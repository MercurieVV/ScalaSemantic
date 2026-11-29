package com.github.mercurievv.scalasemantic.mcp
package tools

import com.github.mercurievv.scalasemantic.analysis.Analyzer
import com.github.mercurievv.scalasemantic.model.InputTypes.*
import com.github.mercurievv.scalasemantic.wire.api
import com.github.mercurievv.scalasemantic.wire.api.*
import ToolResults.{toolDef, loc}

/** The call-graph tools: whether one method reaches another, a method's callers/callees and where a
  * value flows (engine side: `CallGraphService`).
  */
private[mcp] object CallGraphTools:

  def tools(az: Analyzer): List[Tool] =
    List(
      toolDef(
        TypedTool.of[CallPathArgs, CallPathResult](
          "call_path",
          "The shortest call path from one method to another, with the call-site edges that realize it " +
            "(pass `detailed` for edge locations). Use for reachability / how A reaches B — for direct " +
            "callers of a single method, use find_usages."
        ) { a =>
          (for
            from <- MethodSymbol.from(a.from)
            to <- MethodSymbol.from(a.to)
          yield (from, to)).left.map(ToolFailure(_)).flatMap { (from, to) =>
            val p = az.callGraph.callPath(from, to)
            val reachable = p.path.nonEmpty
            Right(
              CallPathResult(
                from = p.from.displayName,
                to = p.to.displayName,
                reachable = reachable,
                path = Option.when(reachable)(p.path.toList.map(_.displayName)),
                edges = Option.when(a.detailed.getOrElse(false) && p.edges.nonEmpty)(
                  p.edges.toList
                    .map(e => s"${e.from.displayName}->${e.to.displayName}@${loc(e.at)}")
                )
              )
            )
          }
        }
      ),
      toolDef(
        TypedTool.of[CallHierarchyArgs, CallHierarchyResult](
          "method_call_hierarchy",
          "The call hierarchy for a method — callers (incoming) or callees (outgoing) — as a hierarchical " +
            "tree. `direction` is \"callers\" (who calls this method, transitively) or \"callees\" (what this " +
            "method calls, transitively). `depth` controls how many levels to expand (default 3). Cycles " +
            "are broken: a recursive call appears as a leaf with no further children. Use `call_path` to " +
            "find a shortest path between two specific methods."
        ) { a =>
          (for
            symbol <- MethodSymbol.from(a.symbol)
            depth <- PositiveInt.from(a.depth.getOrElse(3), "depth")
          yield (symbol, depth)).left.map(ToolFailure(_)).flatMap { (symbol, depth) =>
            val direction = a.direction match
              case Some("callers") => "callers"
              case _               => "callees"
            val h = az.callGraph.callHierarchy(symbol, depth, direction)
            Right(
              CallHierarchyResult(
                symbol = h.symbol,
                name = h.displayName,
                direction = h.direction,
                depth = h.depth,
                hierarchy = CallNodeOut.from(h.root)
              )
            )
          }
        }
      ),
      toolDef(
        TypedTool.of[ValueFlowArgs, Presence[ValueFlowOut]](
          "value_flow",
          "Trace how the value held by a val/binding/parameter propagates through the codebase — a BFS " +
            "over the value's references that follows it across method boundaries (into a RENAMED " +
            "parameter when passed as an argument, into a fresh local when re-bound) and classifies how " +
            "it leaves each node. Also follows a value into an implicit/`using` parameter — covering an " +
            "explicit `implicit`/`using` arg at the call site, a `using` parameter clause, and a context " +
            "bound (`[A: TC]`, which desugars to an implicit parameter) alike, since all three are the " +
            "same underlying mechanism. Returns a graph: `nodes` (positions where the value lives, with " +
            "`depth`), `edges` (`relation` = assigned_to | passed_as_arg | passed_as_implicit | " +
            "returned_from | method_receiver), `stoppedAt` (terminals: function_result | method_receiver " +
            "| type_widened | discarded | external_boundary | implicit_boundary — the last when a value " +
            "consumed as an implicit argument has no further in-project references) and `truncatedAt` " +
            "(nodes cut by `maxDepth`). Identify the start binding by `symbol`, or by `file` + `line` + " +
            "`column` (0-based) for a source position."
        ) { a =>
          val start: Either[ToolFailure, Option[SemanticDbSymbol]] =
            a.symbol.filter(_.nonEmpty) match
              case Some(s) => SemanticDbSymbol.from(s).left.map(ToolFailure(_)).map(Some(_))
              case None    =>
                a.file
                  .filter(_.nonEmpty)
                  .fold[Either[ToolFailure, Option[SemanticDbSymbol]]](Right(None)) { f =>
                    for
                      uri <- DocumentUri.from(f).left.map(ToolFailure(_))
                      pos <- SourcePosition
                        .from(a.line.getOrElse(0), a.column.getOrElse(0))
                        .left
                        .map(ToolFailure(_))
                    yield az.symbols
                      .typeAtPosition(uri, pos)
                      .flatMap(t => SemanticDbSymbol.from(t.symbol).toOption)
                  }
          start.flatMap(
            _.fold[Either[ToolFailure, Presence[ValueFlowOut]]](Right(Presence.Absent)) { sym =>
              PositiveInt
                .from(a.maxDepth.getOrElse(5), "maxDepth")
                .left
                .map(ToolFailure(_))
                .map(depth =>
                  Presence.Found(
                    ValueFlowOut.from(
                      az.callGraph.valueFlow(sym, depth, a.stopOnTypeWidening.getOrElse(true))
                    )
                  )
                )
            }
          )
        }
      )
    )
