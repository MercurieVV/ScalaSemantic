package com.github.mercurievv.scalasemantic.mcp.tools

import com.github.mercurievv.scalasemantic.model.ResolutionError
import com.github.mercurievv.scalasemantic.model.SymbolKind
import com.github.mercurievv.scalasemantic.model.SymbolRef
import com.github.mercurievv.scalasemantic.wire.api.Lookup
import io.circe.Json

/** The one mapping of a [[ResolutionError]] to a tool's result. */
class ToolResultsSuite extends munit.FunSuite:

  private val A = SymbolRef("a/A#", "A", SymbolKind.Class)
  private val B = SymbolRef("a/B#", "B", SymbolKind.Class)
  private val found: String => Lookup[String] = Lookup.Found(_)

  test("lookup: a resolved value is the tool's answer"):
    assertEquals(ToolResults.lookup(Right("a/A#"))(found), Lookup.Found("a/A#"))

  test("lookup: a file defining none of the wanted kind is a miss, not an error"):
    assertEquals(
      ToolResults.lookup(Left(ResolutionError.NoneDefined("A.scala")))(found),
      Lookup.Missing("A.scala")
    )

  test("lookup: a file defining several is answered with the candidates' symbols"):
    assertEquals(
      ToolResults.lookup(Left(ResolutionError.Ambiguous("A.scala", List(A, B))))(found),
      Lookup.Ambiguous(List("a/A#", "a/B#"))
    )

  test("lookup: any other failure is a tool error carrying the plain message"):
    val e = ResolutionError.WrongKind("a/A#", "a method", SymbolKind.Class)
    val thrown = intercept[RuntimeException](ToolResults.lookup(Left(e))(found))
    assertEquals(thrown.getMessage, ResolutionError.message(e))

  test("orNotFound: a symbol not found is {symbol, found:false}; other failures stay errors"):
    assertEquals(
      ToolResults.orNotFound(Left(ResolutionError.NotFound("x")))(_ => Json.True),
      ToolResults.notFound("x")
    )
    val e = ResolutionError.FileNotIndexed("A.scala")
    val thrown = intercept[RuntimeException](ToolResults.orNotFound(Left(e))(_ => Json.True))
    assertEquals(thrown.getMessage, "file not indexed: A.scala")
