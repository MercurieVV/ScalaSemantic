package com.github.mercurievv.scalasemantic.mcp
package tools

import com.github.mercurievv.scalasemantic.analysis.Analyzer
import com.github.mercurievv.scalasemantic.model.*
import com.github.mercurievv.scalasemantic.model.InputTypes.*
import com.github.mercurievv.scalasemantic.wire.api
import com.github.mercurievv.scalasemantic.wire.api.*

/** The read-only edit-plan tools: the edits to rename, move or extract code, for the caller to
  * apply (the engine side is `PlanService`, the wire side `PlanToolResults`). Four tools keep
  * `tools` small, so unlike the larger groups they need no `toolDef` (see [[ToolRegistry]]).
  */
private[mcp] object PlanTools:

  def tools(az: Analyzer, root: java.nio.file.Path): List[Tool] =
    List(
      TypedTool.of[RenamePlanArgs, RenamePlanResult](
        "rename_plan",
        "The precise edits to rename a symbol everywhere it is used. Returns every compiler-resolved " +
          "occurrence of the name (definitions + references) as `uri:line:col-col` ranges to replace " +
          "with the new name — no grep over-match (comments, strings, unrelated same-named identifiers " +
          "are never touched). The server is read-only: apply the returned edits yourself."
      ) { a =>
        for
          symbol <- SemanticDbSymbol.from(a.symbol).left.map(ToolFailure(_))
          newName <- ScalaIdentifier.from(a.newName).left.map(ToolFailure(_))
        yield RenamePlanResult.from(az.plans.renamePlan(symbol, newName))
      },
      TypedTool.of[BatchRenamePlanArgs, BatchRenamePlanResult](
        "batch_rename_plan",
        "Renames multiple symbols in one request by running `rename_plan` once per entry, then " +
          "detecting conflicts across the results. IMPORTANT LIMITATION: conflict detection only " +
          "catches literal edit-range overlaps (two requested renames touching the same source span) " +
          "— it does NOT detect two different symbols being renamed to the same `newName` (a semantic " +
          "collision at a shared call site), which remains the caller's responsibility. The server is " +
          "read-only: apply the returned edits yourself."
      ) { a =>
        az.plans
          .batchRenamePlan(a.renames.map(r => RenameRequest(r.symbol, r.newName)))
          .left
          .map(ToolFailure(_))
          .map(BatchRenamePlanResult.from)
      },
      TypedTool.of[MovePlanArgs, MovePlanResult](
        "move_plan",
        "The edits to move a top-level definition (class/object/trait/def/val) to another package " +
          "while keeping every call and usage compiling — not just the definition itself. Three parts: " +
          "the `definition` location to cut and re-place under `newOwner`; every compiler-resolved " +
          "`reference` to it across the project (so you can confirm nothing is missed); and the per-file " +
          "`imports` to add/remove, since the move changes the symbol's fully-qualified name (a file " +
          "already in the destination package needs none). `newOwner` is the destination package symbol, " +
          "e.g. `com/foo/bar/`; the simple name is unchanged. Read-only — apply the edits yourself."
      ) { a =>
        for
          symbol <- SemanticDbSymbol.from(a.symbol).left.map(ToolFailure(_))
          newOwner <- PackageSymbol.from(a.newOwner).left.map(ToolFailure(_))
        yield MovePlanResult.from(az.plans.movePlan(symbol, newOwner))
      },
      TypedTool.of[ExtractMethodPlanArgs, FileAnswer[ExtractMethodPlanResult]](
        "extract_method_plan",
        "The edits to extract a selected source range into a new method — both the new method AND the " +
          "call that replaces the selection. From the compiler's resolved symbols/types in the range: " +
          "locals it READS but does not define become the parameters (with real types); locals it " +
          "DEFINES that later code still uses become the return. Returns the `signature` to insert in " +
          "the enclosing scope and the `call` to put where the selection was. A binding name is always " +
          "exact; an inferred local val whose type SemanticDB did not record renders as `?` for you to " +
          "fill. Give the selection as start/end line+character (0-based, end exclusive). Pass `source` " +
          "(the file's CURRENT text) to analyse a buffer edited since — or never — compiled (needs a " +
          "classpath-started server). Read-only — apply the edits yourself."
      ) { a =>
        for
          uri <- DocumentUri.from(a.uri).left.map(ToolFailure(_))
          name <- ScalaIdentifier
            .from(a.methodName.filter(_.nonEmpty).getOrElse("extracted"))
            .left
            .map(ToolFailure(_))
          range <- SourceRange
            .from(a.startLine, a.startCharacter, a.endLine, a.endCharacter)
            .left
            .map(ToolFailure(_))
        yield
          // PC-only: extraction is a single-file analysis, so when `source` is given query the PC's
          // regenerated document alone rather than overlaying the (stale-for-this-file) disk index.
          val engine = a.source match
            case Some(src) =>
              az.bufferOnly(root.resolve(uri.value).toUri, src, uri.value).getOrElse(az)
            case None => az
          engine.plans
            .extractMethodPlan(uri, range, name)
            .fold[FileAnswer[ExtractMethodPlanResult]](FileAnswer.missing(uri.value))(p =>
              FileAnswer.Found(ExtractMethodPlanResult.from(p))
            )
      }
    )
