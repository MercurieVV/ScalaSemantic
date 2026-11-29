package com.github.mercurievv.scalasemantic.architecture

import com.github.mercurievv.scalasemantic.analysis.AnalysisContext
import com.github.mercurievv.scalasemantic.analysis.Analyzer
import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex

import java.nio.file.Files
import java.nio.file.Paths
import scala.jdk.CollectionConverters.*
import scala.meta.internal.semanticdb.SymbolInformation
import scala.meta.internal.semanticdb.TextDocument
import scala.util.Using

/** Dogfood ratchet: no architecture metric may get worse than
  * `reports/refactor-metrics/ratchet.json`. A change that improves a metric regenerates the ratchet
  * (see `RefactorMetrics.main`).
  */
class ArchitectureSuite extends munit.FunSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(240, "s")

  private lazy val current = RefactorMetrics.snapshot(Paths.get("."))
  private lazy val analyzer = Analyzer(AnalysisContext(SemanticIndex.fromProject(".")))
  private lazy val ratchet =
    MetricsSnapshot.read(Paths.get("reports/refactor-metrics/ratchet.json"))

  test("no metric worse than ratchet"):
    assertEquals(RefactorMetrics.ratchetViolations(current, ratchet), Nil)

  test("no forbidden module edges"):
    assertEquals(current.forbiddenEdges, Nil)
    assertEquals(current.forbiddenEdgeRefs, 0)

  test("mcp reaches core/pc/launcher symbols only from Main (SemanticDB occurrences)"):
    assertEquals(RefactorMetrics.mcpBoundaryLeaks(Paths.get(".")), Nil)
    // the detector itself works: Main.scala (the composition root) does reference core
    assert(RefactorMetrics.mcpBoundaryLeaks(Paths.get("."), includeMain = true).nonEmpty)

  test("no main file over 600 lines"):
    assert(current.maxFileLines <= 600, s"maxFileLines = ${current.maxFileLines}")

  test("clones: at most one group, none across modules"):
    assert(current.cloneGroups <= 1, s"cloneGroups = ${current.cloneGroups}")
    assertEquals(current.crossModuleClones, 0)

  test("text counters ignore comments"):
    val src = Vector("/** null in scaladoc */", "// null here", "val x = null", "val s = \"null\"")
    assertEquals(RefactorMetrics.nullsInCode(src), 2)

  test("ratchetViolations flags only worsening"):
    val b = ratchet
    assertEquals(RefactorMetrics.ratchetViolations(b, b), Nil)
    assertEquals(
      RefactorMetrics.ratchetViolations(b.copy(maxFileLines = b.maxFileLines - 1), b),
      Nil
    )
    assertEquals(
      RefactorMetrics.ratchetViolations(b.copy(maxFileLines = b.maxFileLines + 1), b).size,
      1
    )
    val worseCohesion = b.copy(cohesion = b.cohesion.view.mapValues(_ - 0.1).toMap)
    assertEquals(
      RefactorMetrics.ratchetViolations(worseCohesion, b).size,
      b.cohesion.size
    )

  test("cohesion drops within CohesionTolerance are not violations; larger ones are"):
    val b = ratchet
    val tol = RefactorMetrics.CohesionTolerance
    val within = b.copy(cohesion = b.cohesion.view.mapValues(_ - tol / 2).toMap)
    assertEquals(RefactorMetrics.ratchetViolations(within, b), Nil)
    val beyond = b.copy(cohesion = b.cohesion.view.mapValues(_ - tol * 2).toMap)
    assertEquals(
      RefactorMetrics.ratchetViolations(beyond, b).size,
      b.cohesion.size
    )

  test("symbolsDefinedIn skips SemanticDB whose source file no longer exists"):
    // An explicit temp root: the live document has a real source there, the orphan has none.
    val root = Files.createTempDirectory("arch-orphan").nn
    val liveUri = "mcp/src/main/scala/com/example/Live.scala"
    val _ = Files.createDirectories(root.resolve("mcp/src/main/scala/com/example").nn)
    val _ = Files.writeString(root.resolve(liveUri).nn, "class Live\n")
    val orphan = TextDocument(
      uri = "analysis/src/main/scala/com/example/MovedAway.scala",
      symbols = Seq(SymbolInformation(symbol = "com/example/MovedAway#"))
    )
    val live = TextDocument(
      uri = liveUri,
      symbols = Seq(SymbolInformation(symbol = "com/example/Live#"))
    )
    val index = SemanticIndex(Vector(orphan, live))
    assertEquals(ArchitectureRules.symbolsDefinedIn(index, "analysis/", root), Nil)
    assertEquals(ArchitectureRules.symbolsDefinedIn(index, "mcp/", root), List("com/example/Live#"))

  private val AnalysisPkg = "analysis/src/main/scala/com/github/mercurievv/scalasemantic/analysis/"

  test("render methods live in TypeRenderer"):
    val az = analyzer
    val movedNames = List(
      "typeString",
      "renderMethod",
      "renderType",
      "renderLambda",
      "typeRefSymbol",
      "renderTypeSignature",
      "renderConstant",
      "localTypeText",
      "typeParameterNames",
      "valueType",
      "isImplicit",
      "methodSignatureOf"
    )
    val defined = ArchitectureRules.symbolsDefinedIn(az.ctx.index, s"${AnalysisPkg}render/")
    val missing = movedNames.filterNot(n => defined.exists(_.endsWith(s"TypeRenderer#$n().")))
    assertEquals(missing, Nil)

  test("symbols methods live in SymbolService and SymbolQueries"):
    val az = analyzer
    val serviceNames = List(
      "findSymbol",
      "findUsages",
      "relatedUsages",
      "methodSignature",
      "methodOrTermSignature",
      "classHierarchy",
      "findOverloads",
      "members",
      "typeAtPosition",
      "resolveReferences",
      "hasSymbol",
      "suggestionCandidates"
    )
    val queryNames = List(
      "documentOccurrences",
      "documentSymbols",
      "originOf",
      "candidatesOf",
      "isSuggestable",
      "joinFqn",
      "typeSymbolFqn",
      "packageDotted",
      "documentPackage",
      "localName",
      "bySymbolPath",
      "definitionUri",
      "directParents",
      "linearize",
      "knownSubtypes",
      "declarationSymbols",
      "classSymbolOf",
      "companionObjectOf",
      "isCaseLike",
      "relatedProductSymbols",
      "constructorParamNames",
      "named",
      "known",
      "memberInfo",
      "location",
      "symbolRef",
      "kindName",
      "parentSymbol",
      "rangeContains",
      "rangeSpan"
    )
    val objectNames =
      List("charMask", "maskWithin", "editDistanceWithin", "globMatcher", "suggestionsFor")
    val defined = ArchitectureRules.symbolsDefinedIn(az.ctx.index, s"${AnalysisPkg}symbols/")
    val missing =
      serviceNames.filterNot(n => defined.exists(_.endsWith(s"SymbolService#$n()."))) ++
        queryNames.filterNot(n => defined.exists(_.endsWith(s"SymbolQueries#$n()."))) ++
        objectNames.filterNot(n => defined.exists(_.endsWith(s"SymbolQueries.$n().")))
    assertEquals(missing, Nil)
    val vals = List(
      "SymbolService#findSymbolExcludedKinds.",
      "SymbolService#indexCandidates.",
      "SymbolService.MaxReferences.",
      "SymbolQueries.MaxEditDistance.",
      "SymbolQueries.MaxSuggestions.",
      "SymbolQueries.MinSuggestableLength.",
      "SymbolQueries.Candidate#"
    )
    assertEquals(vals.filterNot(v => defined.exists(_.endsWith(v))), Nil)
    val allNames = serviceNames ++ queryNames ++ objectNames
    val stale = ArchitectureRules
      .symbolsDefinedIn(az.ctx.index, s"${AnalysisPkg}Analyzer.scala")
      .filter(sym => allNames.exists(n => sym.endsWith(s"#$n().") || sym.endsWith(s".$n().")))
    assertEquals(stale, Nil, "moved, not copied")
    val mcpGlob = ArchitectureRules
      .symbolsDefinedIn(az.ctx.index, "mcp/src/main/")
      .filter(_.endsWith("mcpGlobMatcher()."))
    assertEquals(mcpGlob, Nil, "one glob matcher, in SymbolQueries")

  test("source methods live in SourceService and its helpers"):
    val az = analyzer
    val serviceNames = List(
      "holeContext",
      "definitionExcerpt",
      "outline",
      "outlineFiltered",
      "outlineSignature",
      "dottedFqn",
      "symbolDefinitionRange",
      "outlineSpan",
      "innermostContaining",
      "enclosingDefinitionRange",
      "sourceAnnotations",
      "symbolLegend",
      "explodeImports",
      "sourceMd5"
    )
    val annotationNames = List(
      "includeInOutline",
      "syntheticAnnotation",
      "insertedSymbol",
      "insertedName",
      "treeSymbols",
      "givenDisplay",
      "functionAnchor",
      "convertedText",
      "renderTree",
      "renderUsingArg",
      "typeApplyOriginalRange",
      "originalText",
      "defTypeAnnotation"
    )
    val textNames = List("stripComments", "alreadyAscribed", "ascribedInSignature")
    val looseObjects = List(
      "InlineEnrich",
      "SourceDiff",
      "SourceSentinel",
      "RangeSelector",
      "OutlineFilter",
      "HoleContextMapping"
    )
    val defined = ArchitectureRules.symbolsDefinedIn(az.ctx.index, s"${AnalysisPkg}source/")
    val missing =
      serviceNames.filterNot(n => defined.exists(_.endsWith(s"SourceService#$n()."))) ++
        annotationNames.filterNot(n => defined.exists(_.endsWith(s"SyntheticAnnotations#$n()."))) ++
        textNames.filterNot(n => defined.exists(_.endsWith(s"SourceText.$n()."))) ++
        List("ElaboratedCalls#fullAnnotations().").filterNot(n => defined.exists(_.endsWith(n))) ++
        looseObjects.filterNot(n =>
          defined.contains(s"com/github/mercurievv/scalasemantic/analysis/source/$n.")
        )
    assertEquals(missing, Nil)
    val vals = List(
      "SyntheticAnnotations#outlineKinds.",
      "SyntheticAnnotations#annotatedDefKinds.",
      "SourceText.MaxSignatureLines."
    )
    assertEquals(vals.filterNot(v => defined.exists(_.endsWith(v))), Nil)
    assert(
      ArchitectureRules
        .symbolsDefinedIn(az.ctx.index, s"${AnalysisPkg}Analyzer.scala")
        .exists(_.endsWith("Analyzer#source.")),
      "Analyzer exposes the source service"
    )
    val allNames = serviceNames ++ annotationNames ++ textNames ++ List("fullAnnotations")
    val stale = ArchitectureRules
      .symbolsDefinedIn(az.ctx.index, s"${AnalysisPkg}Analyzer.scala")
      .filter(sym =>
        allNames.exists(n => sym.endsWith(s"#$n().") || sym.endsWith(s".$n().")) ||
          List("outlineKinds", "annotatedDefKinds").exists(v => sym.endsWith(s"#$v."))
      )
    assertEquals(stale, Nil, "moved, not copied")
    val staleLoose = (looseObjects.map(n => s"$n.scala") ++ List("render/"))
      .flatMap(f => ArchitectureRules.symbolsDefinedIn(az.ctx.index, s"${AnalysisPkg}$f"))
      .filter(sym =>
        looseObjects.exists(n => sym.endsWith(s"/$n.")) || sym.endsWith("MaxSignatureLines.")
      )
    assertEquals(staleLoose, Nil, "one definition each, in analysis.source")

  test("implicits methods live in ImplicitService and ImplicitQueries"):
    val az = analyzer
    val serviceNames = List("resolveImplicits", "traceImplicitChain", "resolveImplicitTree")
    val queryNames = List(
      "implicitsProducing",
      "isGivenDefinition",
      "producedType",
      "unwrapSelfClass",
      "notObject",
      "implicitDependencyHeads",
      "implicitDependencyTypes"
    )
    val defined = ArchitectureRules.symbolsDefinedIn(az.ctx.index, s"${AnalysisPkg}implicits/")
    val missing =
      serviceNames.filterNot(n => defined.exists(_.endsWith(s"ImplicitService#$n()."))) ++
        queryNames.filterNot(n => defined.exists(_.endsWith(s"ImplicitQueries#$n()."))) ++
        List("ImplicitService#TypePattern#").filterNot(n => defined.exists(_.endsWith(n)))
    assertEquals(missing, Nil)
    assert(
      ArchitectureRules
        .symbolsDefinedIn(az.ctx.index, s"${AnalysisPkg}Analyzer.scala")
        .exists(_.endsWith("Analyzer#implicits.")),
      "Analyzer exposes the implicits service"
    )
    val allNames = serviceNames ++ queryNames
    val stale = ArchitectureRules
      .symbolsDefinedIn(az.ctx.index, s"${AnalysisPkg}Analyzer.scala")
      .filter(sym => allNames.exists(n => sym.endsWith(s"#$n().")) || sym.endsWith("#TypePattern#"))
    assertEquals(stale, Nil, "moved, not copied")

  test("callgraph methods live in CallGraphService"):
    val az = analyzer
    val serviceNames = List("callPath", "callHierarchy", "valueFlow")
    val graphVals = List("CallGraphService#callGraph.", "CallGraphService#reverseCallGraph.")
    val defined = ArchitectureRules.symbolsDefinedIn(az.ctx.index, s"${AnalysisPkg}callgraph/")
    val missing =
      serviceNames.filterNot(n => defined.exists(_.endsWith(s"CallGraphService#$n()."))) ++
        graphVals.filterNot(v => defined.exists(_.endsWith(v)))
    assertEquals(missing, Nil)
    val inAnalyzer =
      ArchitectureRules.symbolsDefinedIn(az.ctx.index, s"${AnalysisPkg}Analyzer.scala")
    assert(
      inAnalyzer.exists(_.endsWith("Analyzer#callGraph.")),
      "Analyzer exposes the call-graph service"
    )
    assertEquals(
      inAnalyzer.filter(_.contains("#callGraph")),
      List("com/github/mercurievv/scalasemantic/analysis/Analyzer#callGraph."),
      "exactly one callGraph in Analyzer: the service val"
    )
    val stale = inAnalyzer.filter(sym =>
      serviceNames.exists(n => sym.endsWith(s"#$n().")) || sym.endsWith("#reverseCallGraph.")
    )
    assertEquals(stale, Nil, "moved, not copied")

  test("plans methods live in PlanService"):
    val az = analyzer
    val serviceNames = List("renamePlan", "batchRenamePlan", "movePlan", "extractMethodPlan")
    val defined = ArchitectureRules.symbolsDefinedIn(az.ctx.index, s"${AnalysisPkg}plans/")
    val missing = serviceNames.filterNot(n => defined.exists(_.endsWith(s"PlanService#$n().")))
    assertEquals(missing, Nil)
    val inAnalyzer =
      ArchitectureRules.symbolsDefinedIn(az.ctx.index, s"${AnalysisPkg}Analyzer.scala")
    assert(inAnalyzer.exists(_.endsWith("Analyzer#plans.")), "Analyzer exposes the plan service")
    val stale = inAnalyzer.filter(sym => serviceNames.exists(n => sym.endsWith(s"#$n().")))
    assertEquals(stale, Nil, "moved, not copied")

  test("structure methods live in StructureService"):
    val az = analyzer
    val serviceNames = List(
      "analyzeDuplications",
      "structure",
      "rankedStructureSymbols",
      "selectedMetrics",
      "rankStructureMetrics",
      "metricsOf"
    )
    val serviceVals = List("structureResult", "structureBySymbol")
    val movedObjects = List(
      "DependencyGraphs",
      "GraphMetrics",
      "StructureMetrics",
      "DuplicationAnalyzer",
      "NameTokens",
      "LiteralTokens",
      "ContractClauses"
    )
    val structurePkg = "com/github/mercurievv/scalasemantic/analysis/structure/"
    val defined = ArchitectureRules.symbolsDefinedIn(az.ctx.index, s"${AnalysisPkg}structure/")
    val missing =
      serviceNames.filterNot(n => defined.exists(_.endsWith(s"StructureService#$n()."))) ++
        serviceVals.filterNot(v => defined.exists(_.endsWith(s"StructureService#$v."))) ++
        movedObjects.filterNot(n =>
          defined.contains(s"$structurePkg$n.") || defined.contains(s"$structurePkg$n#")
        )
    assertEquals(missing, Nil)
    val inAnalyzer =
      ArchitectureRules.symbolsDefinedIn(az.ctx.index, s"${AnalysisPkg}Analyzer.scala")
    assert(
      inAnalyzer.exists(_.endsWith("Analyzer#structure.")),
      "Analyzer exposes the structure service"
    )
    val stale = inAnalyzer.filter(sym =>
      serviceNames.exists(n => sym.endsWith(s"#$n().")) ||
        serviceVals.exists(v => sym.endsWith(s"#$v."))
    )
    assertEquals(stale, Nil, "moved, not copied")
    val staleLoose = (movedObjects.map(n => s"$n.scala") ++ List("graph/"))
      .flatMap(f => ArchitectureRules.symbolsDefinedIn(az.ctx.index, s"${AnalysisPkg}$f"))
    assertEquals(staleLoose, Nil, "one definition each, in analysis.structure")

  test("Task 4 exit check: Analyzer is a thin root over its services"):
    val analyzerLines = Files.readAllLines(Paths.get(s"${AnalysisPkg}Analyzer.scala")).size
    assert(analyzerLines <= 150, s"Analyzer.scala has $analyzerLines lines (max 150)")
    val oversized = Using.resource(Files.walk(Paths.get("analysis/src/main"))): paths =>
      paths.iterator.asScala
        .filter(p => p.toString.endsWith(".scala"))
        .map(p => p.toString -> Files.readAllLines(p).size)
        .filter((_, n) => n > 600)
        .toList
    assertEquals(oversized, Nil, "no analysis file over 600 lines")
    val ce = analyzer.structure
      .metricsOf("com/github/mercurievv/scalasemantic/analysis/Analyzer#")
      .map(_.combined.efferent)
    assert(ce.exists(_ <= 15), s"Analyzer# efferent coupling $ce (max 15)")
    assert(
      !Files.exists(Paths.get(s"${AnalysisPkg}AnalyzerHelpers.scala")),
      "AnalyzerHelpers.scala is gone"
    )
