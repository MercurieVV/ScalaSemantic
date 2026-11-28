package com.github.mercurievv.scalasemantic.analysis

import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex

/** Phase 1 of the structural-metrics feature, dogfooded on this repo. The module dependency
  * direction here is known (core ← analysis ← mcp, with pc beside analysis), so the computed
  * coupling must reflect it: core is stable/foundational, mcp is unstable/top, and the modules form
  * no cycle.
  */
class AnalyzerStructureSuite extends munit.FunSuite:

  private val az = Analyzer(AnalysisContext(SemanticIndex.fromProject(".")))
  private val structure = az.structure.structure()
  private def module(m: String) =
    structure.modules
      .find(_.module == m)
      .getOrElse(fail(s"no module $m; got ${structure.modules.map(_.module)}"))

  test("structure covers the project's modules and types") {
    assert(structure.symbols.nonEmpty, "expected some in-project type nodes")
    val mods = structure.modules.map(_.module).toSet
    assert(Set("core", "analysis", "mcp").subsetOf(mods), mods.toString)
  }

  test("module instability reflects the known dependency direction (core stable, mcp unstable)") {
    // core is depended on by everything and depends on nothing in-project → low instability.
    // mcp sits at the top → high instability. (Use <= to stay robust to exact counts.)
    assert(
      module("core").instability < module("mcp").instability,
      s"core=${module("core").instability} mcp=${module("mcp").instability}"
    )
    assert(module("core").afferent > 0, "core should be depended upon")
  }

  test("the module graph has no cycle (clean layering)") {
    val cyclic = structure.modules.filter(_.inCycle).map(_.module)
    assert(cyclic.isEmpty, s"modules in a cycle: $cyclic")
  }

  test("layering puts foundations below dependents (core layer 0, mcp above)") {
    // core depends on nothing in-project → foundation, layer 0. mcp sits on top → strictly higher.
    assertEquals(module("core").layer, 0, s"core layer=${module("core").layer}")
    assert(
      module("mcp").layer > module("core").layer,
      s"core=${module("core").layer} mcp=${module("mcp").layer}"
    )
    // No cycles among the known first-party modules this suite documents (core/analysis/mcp/pc).
    // Scoped to those: `fromProject(".")` also dogfoods build.mill itself (its root package object
    // mutually referencing the module objects it defines — an inherent, harmless pattern for a
    // single-file Mill build, not a real-code cycle) and picks up unrelated fixture/test-class
    // self-references outside these modules, neither of which this suite is about.
    val firstParty = Set("core", "analysis", "mcp", "pc")
    assert(
      structure.symbols.filter(s => firstParty.contains(s.module)).forall(s => !s.combined.inCycle),
      "unexpected cycle in this repo"
    )
  }

  test("centrality favours foundations; module edges expose a clean coupling surface") {
    assert(structure.moduleEdges.nonEmpty, "expected module dependency edges")
    // clean architecture ⇒ no mutual-dependency (CYCLE) module edges.
    val cyclic = structure.moduleEdges.filter(_.inCycle)
    assert(cyclic.isEmpty, s"cyclic module edges: ${cyclic.map(e => e.from + "->" + e.to)}")
    // the most central type is a stable foundation, not an unstable leaf.
    val top = structure.symbols.maxBy(_.combined.centrality)
    assert(
      top.combined.instability < 0.5,
      s"most central type is unstable: ${top.displayName} I=${top.combined.instability}"
    )
  }

  test("per-symbol metrics carry all dimensions plus the combined overlay") {
    val s = structure.symbols.head
    assertEquals(
      s.perDimension.keySet,
      Set("extends", "typeRef", "memberType", "call", "implicit"),
      s.perDimension.keySet.toString
    )
    // instability is a proper ratio
    assert(
      structure.symbols.forall(x => x.combined.instability >= 0.0 && x.combined.instability <= 1.0)
    )
  }
