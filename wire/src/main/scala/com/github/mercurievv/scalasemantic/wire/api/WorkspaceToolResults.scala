package com.github.mercurievv.scalasemantic.wire.api

import com.github.mercurievv.scalasemantic.model.SourceCoverage
import io.circe.Encoder
import io.circe.Json
import io.circe.JsonObject
import sttp.tapir.Schema
import sttp.tapir.Schema.annotations.description

import AnyJson.given

// Wire shapes of the workspace and meta tools (set_workspace_root, refresh_workspace,
// get_workspace_root, output_schema, batch): each result is encoded from these types, and its
// `outputSchema` is derived from the same types.

/** Schemas for JSON the server passes through without reading it: another tool's result inside a
  * `batch` answer, a call's `args`, and the JSON Schema documents `output_schema` serves.
  */
object AnyJson:
  given Schema[Json] = Schema.any[Json]
  given Schema[JsonObject] =
    Schema
      .schemaForMap[Json]
      .as[JsonObject]
      .description("a JSON Schema document, or tool name → one")

/** How much of the project's Scala source the loaded index covers. */
final case class IndexCoverage(
    @description("Scala source files under the root") sources: Int,
    @description("of those, the files the index holds") indexed: Int,
    @description("the source files the index does not hold") unindexed: List[String]
) derives Encoder.AsObject,
      Schema

object IndexCoverage:
  /** The coverage report of `c`. Informational on its own — standalone scripts and files outside
    * the build are legitimately unindexed — but it is what turns an empty result into "possibly a
    * coverage gap" rather than "does not exist" (#291).
    */
  def from(c: SourceCoverage): IndexCoverage = IndexCoverage(c.sources, c.indexed, c.unindexed)

/** The active workspace root and the index loaded for it. `cached` comes only from
  * set_workspace_root and the compile fields only from refresh_workspace with compile=true; the
  * index fields are absent while no index is loaded.
  */
final case class WorkspaceRootResult(
    @description("the workspace root, absolute") root: String,
    @description("set_workspace_root: the index came from the cache") cached: Option[Boolean],
    @description("the classpath metadata the presentation compiler uses (absent: none)")
    classpath: Option[String],
    @description("*.semanticdb files the index was loaded from") semanticdbFileCount: Option[Int],
    @description("modification time of the newest *.semanticdb file")
    semanticdbNewestMtime: Option[String],
    @description("how much of the project's source the index covers") coverage: IndexCoverage,
    @description("refresh_workspace(compile=true): the end of the build output")
    compileOutput: Option[String],
    @description("refresh_workspace(compile=true): why the build failed") compileError: Option[
      String
    ]
) derives Encoder.AsObject,
      Schema

/** One `batch` call: `result` when it answered, `error` when it did not. */
final case class BatchCallResult(
    @description("the tool called") tool: String,
    @description("whether the call answered") ok: Boolean,
    @description("the tool's own result, shaped by that call's fields/countOnly/limit")
    result: Option[Json],
    @description("why the call did not answer") error: Option[String]
) derives Encoder.AsObject,
      Schema

/** `batch`: every call's outcome, in request order. */
final case class BatchResult(results: List[BatchCallResult]) derives Encoder.AsObject, Schema
