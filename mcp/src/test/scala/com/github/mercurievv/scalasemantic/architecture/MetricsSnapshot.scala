package com.github.mercurievv.scalasemantic.architecture

import io.circe.Codec
import io.circe.parser.decode
import io.circe.syntax.*

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/** One point-in-time reading of every architecture metric the modularity refactor ratchets. */
final case class MetricsSnapshot(
    maxFileLines: Int,
    filesOver400: Int,
    forbiddenEdgeRefs: Int,
    forbiddenEdges: List[String],
    moduleCycles: Int,
    maxMainScc: Int,
    maxLayer: Int,
    maxEfferent: Int,
    maxHub: Int,
    cohesion: Map[String, Double],
    mainSequenceDistance: Map[String, Double],
    customInTop10Centrality: List[String],
    jUses: Int,
    cloneGroups: Int,
    crossModuleClones: Int,
    mutableGlobals: Int,
    throws: Int,
    nulls: Int,
    tries: Int
) derives Codec.AsObject

object MetricsSnapshot:

  def parse(json: String): Either[io.circe.Error, MetricsSnapshot] = decode[MetricsSnapshot](json)

  def render(s: MetricsSnapshot): String = s.asJson.spaces2

  /** Reads a snapshot file; a missing or malformed file is a test-harness failure. */
  def read(path: Path): MetricsSnapshot =
    parse(Files.readString(path, StandardCharsets.UTF_8))
      .fold(e => sys.error(s"$path: $e"), identity)
