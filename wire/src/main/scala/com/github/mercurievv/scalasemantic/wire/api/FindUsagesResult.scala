package com.github.mercurievv.scalasemantic.wire.api

import com.github.mercurievv.scalasemantic.model
import io.circe.Encoder
import sttp.tapir.Schema
import sttp.tapir.Schema.annotations.description

/** A case-class relation group (`companion`, `constructors`, `copy`, `accessors`, `apply`,
  * `unapply`): the sites a plain type-reference search silently omits.
  */
final case class RelatedGroup(
    @description("relation kind") kind: String,
    @description("SemanticDB symbol of the related member") symbol: String,
    @description("total sites, before the `limit` cut") locationCount: Int,
    @description("uri:line:col, cut to `limit`") locations: List[String],
    @description("locations with source context (only when contextLines > 0)")
    hits: Option[List[UsageHitOut]]
) derives Encoder.AsObject,
      Schema

/** `find_usages`. Every section but `symbol`/`name`/`referenceCount` is omitted when empty or
  * excluded through `include`.
  */
final case class FindUsagesResult(
    @description("the queried SemanticDB symbol") symbol: String,
    @description("display name") name: String,
    @description("definition sites, uri:line:col") definitions: Option[List[String]],
    @description("total references before paging") referenceCount: Int,
    @description("this page of references, uri:line:col") references: Option[List[String]],
    @description("pass as `offset` for the next page; absent on the last page")
    nextOffset: Option[Int],
    @description("definitions with source context (contextLines > 0)")
    definitionsWithContext: Option[List[UsageHitOut]],
    @description("references with source context (contextLines > 0)")
    referencesWithContext: Option[List[UsageHitOut]],
    @description("case-class construction/copy/accessor sites") related: Option[List[RelatedGroup]]
) derives Encoder.AsObject,
      Schema

object FindUsagesResult:

  /** The page of `references` that `offset` and `limit` select. */
  def page[A](references: List[A], offset: Int, limit: Int): List[A] =
    references.slice(offset, offset + limit)

  /** The sites of a related group that are returned: its first `limit`. */
  def relatedSites(g: model.RelatedUsageGroup, limit: Int): List[model.Location] =
    g.locations.take(limit)

  /** `find_usages`' answer for `usages` of `symbol`: the references paged by `offset`/`limit`, the
    * sections `sections` keeps (`definitions`, `references`). The context hits are the ones
    * `usages` carries, read by the caller for the definitions, the [[page]] and each group's
    * [[relatedSites]]; `withContext` says they were asked for, so each related group then carries
    * `hits`, even an empty one.
    */
  def from(
      symbol: String,
      usages: model.UsagesResult,
      sections: String => Boolean,
      offset: Int,
      limit: Int,
      withContext: Boolean
  ): FindUsagesResult =
    val refs = page(usages.references, offset, limit)
    FindUsagesResult(
      symbol = symbol,
      name = usages.displayName,
      definitions = Option.when(sections("definitions") && usages.definitions.nonEmpty)(
        usages.definitions.map(Locations.format)
      ),
      referenceCount = usages.references.size,
      references = Option.when(sections("references") && refs.nonEmpty)(refs.map(Locations.format)),
      nextOffset = Option.when(sections("references") && offset + limit < usages.references.size)(
        offset + limit
      ),
      definitionsWithContext = Option.when(
        sections("definitions") && usages.definitionsWithContext.nonEmpty
      )(usages.definitionsWithContext.map(usageHitOut)),
      referencesWithContext = Option.when(
        sections("references") && usages.referencesWithContext.nonEmpty
      )(usages.referencesWithContext.map(usageHitOut)),
      related = Option.when(usages.related.nonEmpty)(usages.related.map { g =>
        RelatedGroup(
          kind = g.kind,
          symbol = g.symbol,
          locationCount = g.locations.size,
          locations = relatedSites(g, limit).map(Locations.format),
          hits = Option.when(withContext)(g.hits.map(usageHitOut))
        )
      })
    )

/** A reference hit as it goes on the wire: `uri:line:col` plus context lines when present. */
def usageHitOut(hit: com.github.mercurievv.scalasemantic.model.UsageHit): UsageHitOut =
  UsageHitOut(
    Locations.format(hit.location),
    Option.when(hit.context.nonEmpty)(hit.context.toList)
  )
