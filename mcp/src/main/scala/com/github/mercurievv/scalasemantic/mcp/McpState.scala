package com.github.mercurievv.scalasemantic.mcp

import com.github.mercurievv.scalasemantic.analysis.Analyzer
import com.github.mercurievv.scalasemantic.analysis.PcBackendPool
import com.github.mercurievv.scalasemantic.model.IndexFingerprint
import com.github.mercurievv.scalasemantic.model.SourceCoverage

import java.nio.file.Path

/** One workspace root as the server holds it: the analyzer and tools built over its index, the
  * presentation-compiler backends (when a classpath was found) and the index fingerprint and
  * coverage the freshness check and the workspace tools report.
  */
private[mcp] final case class McpState(
    root: Path,
    analyzer: Analyzer,
    tools: List[Tool],
    pcBackends: Option[PcBackendPool] = None,
    classpathSource: Option[String] = None,
    fingerprint: IndexFingerprint = IndexFingerprint(0, 0L),
    coverage: SourceCoverage = SourceCoverage.empty
)
