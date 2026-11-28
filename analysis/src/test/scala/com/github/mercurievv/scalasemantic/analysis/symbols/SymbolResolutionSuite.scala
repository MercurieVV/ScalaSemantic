package com.github.mercurievv.scalasemantic.analysis.symbols

import com.github.mercurievv.scalasemantic.analysis.AnalysisContext
import com.github.mercurievv.scalasemantic.analysis.Analyzer
import com.github.mercurievv.scalasemantic.model.ResolutionError
import com.github.mercurievv.scalasemantic.model.SymbolKind
import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex

import java.nio.file.Path
import java.nio.file.Paths

/** Dogfood: a tool's symbol argument resolved against this repo's own index. */
class SymbolResolutionSuite extends munit.FunSuite:

  private lazy val az = Analyzer(AnalysisContext(SemanticIndex.fromProject(".")))
  private val root: Path = Paths.get(".")

  private val AnalyzerSym = "com/github/mercurievv/scalasemantic/analysis/Analyzer#"
  private val AnalyzerFqn = "com.github.mercurievv.scalasemantic.analysis.Analyzer"
  private val AnalyzerFile =
    "analysis/src/main/scala/com/github/mercurievv/scalasemantic/analysis/Analyzer.scala"
  private val ModelsFile =
    "domain/src/main/scala/com/github/mercurievv/scalasemantic/model/Models.scala"

  test("a known dotted FQN resolves to its SemanticDB symbol"):
    assertEquals(SymbolResolution.symbolOrFqn(az, AnalyzerFqn).map(_._1), Right(AnalyzerSym))

  test("a raw symbol that is defined resolves to itself, with no note"):
    assertEquals(SymbolResolution.symbolOrFqn(az, AnalyzerSym), Right((AnalyzerSym, None)))

  test("a typo is not found, with the intended symbol among the suggestions"):
    SymbolResolution.symbolOrFqn(az, AnalyzerFqn.replace("Analyzer", "Analyzr")) match
      case Left(ResolutionError.NotFound(_, suggestions)) =>
        assert(suggestions.exists(_.symbol == AnalyzerSym), suggestions.toString)
      case other => fail(s"expected NotFound, got $other")

  test("a method symbol given where a type is wanted is the wrong kind"):
    val method = AnalyzerSym + "withBuffer()."
    assertEquals(
      SymbolResolution.typeSymbol(az, root, method),
      Left(ResolutionError.WrongKind(method, "a type", SymbolKind.Method))
    )

  test("a value symbol given where a method is wanted is a term, not a method"):
    val value = AnalyzerSym + "symbols."
    SymbolResolution.methodSymbol(az, root, value) match
      case Left(ResolutionError.WrongKind(s, wanted, kind)) =>
        assertEquals((s, wanted), (value, "a method"))
        assertEquals(kind, SymbolKind.Field)
      case other => fail(s"expected WrongKind, got $other")

  test("a symbol missing from the index is not found"):
    val missing = "com/github/mercurievv/scalasemantic/analysis/NoSuchThing#"
    SymbolResolution.methodOrTerm(az, root, missing) match
      case Left(ResolutionError.NotFound(q, _)) => assertEquals(q, missing)
      case other                                => fail(s"expected NotFound, got $other")

  test("a file path defining one type resolves to that type"):
    assertEquals(
      SymbolResolution.typeSymbol(az, root, AnalyzerFile).map(_.value),
      Right(AnalyzerSym)
    )

  test("a file path defining several types is ambiguous, listing them"):
    SymbolResolution.typeSymbol(az, root, ModelsFile) match
      case Left(ResolutionError.Ambiguous(q, candidates)) =>
        assertEquals(q, ModelsFile)
        assert(candidates.exists(_.displayName == "SymbolRef"), candidates.toString)
        assert(candidates.size > 1, candidates.toString)
      case other => fail(s"expected Ambiguous, got $other")

  test("a file path that does not exist is not found"):
    assertEquals(
      SymbolResolution.methodSymbol(az, root, "no/such/File.scala"),
      Left(ResolutionError.NotFound("no/such/File.scala", Nil))
    )

  test("a range target names a file, or the file defining a symbol"):
    assertEquals(
      SymbolResolution.rangeTarget(az, root, AnalyzerFile).map(_._1.value),
      Right(AnalyzerFile)
    )
    assertEquals(
      SymbolResolution.rangeTarget(az, root, AnalyzerFqn).map(_._1.value),
      Right(AnalyzerFile)
    )
    assert(SymbolResolution.rangeTarget(az, root, "no/such/File").isLeft)
