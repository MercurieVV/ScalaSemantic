package com.github.mercurievv.scalasemantic.architecture

import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import scala.meta.internal.semanticdb.TextDocument

/** The intended module dependency rules, and the exemptions the metrics honour. */
object ArchitectureRules:

  /** Mill modules whose `src/main` is the product (fixtures, docs and test modules are excluded).
    */
  val productModules: List[String] =
    List("core", "pc", "domain", "analysis", "wire", "mcp", "launcher")

  /** Extra source roots counted by the text scans only (they are not Mill modules in the graph). */
  val extraScanRoots: List[String] = List("mdoc-docs")

  /** module -> modules it may depend on; every other cross-module edge is forbidden. */
  val allowed: Map[String, Set[String]] = Map(
    "core" -> Set.empty,
    "pc" -> Set("core"),
    "domain" -> Set.empty,
    "analysis" -> Set("core", "pc", "domain"),
    "wire" -> Set("domain"),
    "mcp" -> Set("analysis", "wire", "domain"),
    "launcher" -> Set.empty
  )

  /** Symbol prefixes of composition roots, exempt from forbidden-edge accounting: `Main` (the
    * top-level `@main` and its generated class) may wire core/pc/launcher into mcp.
    */
  val compositionRoots: Set[String] =
    Set(
      "com/github/mercurievv/scalasemantic/Main$package.",
      "com/github/mercurievv/scalasemantic/main#"
    )

  /** Symbol fragments whose high fan-out is their purpose (codec registries): exempt from Ce/hub
    * gates.
    */
  val fanOutExempt: Set[String] = Set("ModelCodecs.", "AnalysisCodecs.")

  /** False for an orphan: a SemanticDB document whose source file under `root` no longer exists.
    * Mill keeps the `.semanticdb` of a moved or deleted source until a clean build, so an orphan
    * still names symbols at their old location.
    */
  def hasSource(root: Path)(doc: TextDocument): Boolean = Files.exists(root.resolve(doc.uri))

  /** The non-local symbols the index records as defined in documents whose uri starts with
    * `uriPrefix` — which package directory a symbol physically lives in, for the structural tests
    * that pin each Analyzer service's methods to its own package. Orphan documents (see
    * [[hasSource]], resolved against `root`) are skipped.
    */
  def symbolsDefinedIn(
      index: SemanticIndex,
      uriPrefix: String,
      root: Path = Paths.get(".")
  ): List[String] =
    index.documents.iterator
      .filter(d => d.uri.startsWith(uriPrefix) && hasSource(root)(d))
      .flatMap(_.symbols.iterator.map(_.symbol))
      .filterNot(index.isLocal)
      .toList
