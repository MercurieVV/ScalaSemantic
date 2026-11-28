package com.github.mercurievv.scalasemantic.mcp

import com.github.mercurievv.scalasemantic.wire.api.*
import io.circe.Json
import sttp.tapir.Schema
import sttp.tapir.SchemaType

// Attaches the `outputSchema` of the tools whose bodies still build JSON by hand. The result
// types themselves live in `wire.api`; only the attachment needs `OutputSchema` and so stays here.

object Alternatives:
  /** An untagged union: the wire value is exactly one of the alternatives' own objects. */
  def of(alts: List[Schema[?]]): Schema[Any] =
    Schema(SchemaType.SCoproduct[Any](alts, None)(_ => None))

/** Attaches the `outputSchema` of the tools whose bodies still build JSON by hand. */
object SourceToolSchemas:

  def attach(tools: List[Tool]): List[Tool] =
    tools.map(t =>
      PlanToolSchemas.schemaOf
        .get(t.name)
        .filter(_ => t.outputSchema.isEmpty)
        .fold(t)(s => t.copy(outputSchema = Some(s)))
    )

object PlanToolSchemas:

  private def schema[A](using s: Schema[A]): Json = OutputSchema.of[A]

  private[mcp] val schemaOf: Map[String, Json] =
    Map(
      "rename_plan" -> schema[RenamePlanResult],
      "batch_rename_plan" -> schema[BatchRenamePlanResult],
      "move_plan" -> schema[MovePlanResult],
      "extract_method_plan" -> schema(using
        Alternatives.of(List(Schema.derived[ExtractMethodPlanResult], Schema.derived[UriNotFound]))
      )
    )
