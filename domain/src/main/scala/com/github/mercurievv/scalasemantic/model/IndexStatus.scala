package com.github.mercurievv.scalasemantic.model

/** A cheap staleness signature of a project's `*.semanticdb` files: how many there are and the
  * newest last-modified time among them. Two scans of an unchanged tree give equal fingerprints; a
  * recompile that touches any file changes at least one of the two fields.
  */
final case class IndexFingerprint(fileCount: Int, newestMtimeMillis: Long)

/** How much of the project's Scala source the loaded index covers: `sources` files on disk,
  * `indexed` of them in the index, and the paths of (at most a capped number of) those it misses.
  * `sources - indexed` is the true gap.
  */
final case class SourceCoverage(sources: Int, indexed: Int, unindexed: List[String]):
  def partial: Boolean = indexed < sources

object SourceCoverage:
  val empty: SourceCoverage = SourceCoverage(0, 0, Nil)
