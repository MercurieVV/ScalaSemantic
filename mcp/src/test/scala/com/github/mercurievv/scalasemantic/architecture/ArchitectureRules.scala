package com.github.mercurievv.scalasemantic.architecture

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

  /** Symbol prefixes of composition roots, exempt from forbidden-edge accounting (empty until Phase
    * 1).
    */
  val compositionRoots: Set[String] = Set.empty

  /** Symbol fragments whose high fan-out is their purpose (codec registries): exempt from Ce/hub
    * gates.
    */
  val fanOutExempt: Set[String] = Set("ModelCodecs.", "AnalysisCodecs.")
