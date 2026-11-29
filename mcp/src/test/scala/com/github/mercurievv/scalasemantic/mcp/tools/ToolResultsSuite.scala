package com.github.mercurievv.scalasemantic.mcp.tools

import com.github.mercurievv.scalasemantic.mcp.ToolFailure
import com.github.mercurievv.scalasemantic.model.ResolutionError
import com.github.mercurievv.scalasemantic.model.SymbolKind
import com.github.mercurievv.scalasemantic.model.SymbolRef
import com.github.mercurievv.scalasemantic.wire.api.Lookup
import com.github.mercurievv.scalasemantic.wire.api.OrNotFound

/** The one mapping of a [[ResolutionError]] to a tool's result. */
class ToolResultsSuite extends munit.FunSuite:

  private val A = SymbolRef("a/A#", "A", SymbolKind.Class)
  private val B = SymbolRef("a/B#", "B", SymbolKind.Class)
  private val found: String => Lookup[String] = Lookup.Found(_)
  private val orFound: String => OrNotFound[String] = OrNotFound.Found(_)

  test("lookup: a resolved value is the tool's answer"):
    assertEquals(ToolResults.lookup(Right("a/A#"))(found), Right(Lookup.Found("a/A#")))

  test("lookup: a file defining none of the wanted kind is a miss, not an error"):
    assertEquals(
      ToolResults.lookup(Left(ResolutionError.NoneDefined("A.scala")))(found),
      Right(Lookup.Missing("A.scala"))
    )

  test("lookup: a file defining several is answered with the candidates' symbols"):
    assertEquals(
      ToolResults.lookup(Left(ResolutionError.Ambiguous("A.scala", List(A, B))))(found),
      Right(Lookup.Ambiguous(List("a/A#", "a/B#")))
    )

  test("lookup: any other failure is a tool failure carrying the plain message"):
    val e = ResolutionError.WrongKind("a/A#", "a method", SymbolKind.Class)
    assertEquals(
      ToolResults.lookup(Left(e))(found),
      Left(ToolFailure(ResolutionError.message(e)))
    )

  test("orNotFound: a symbol not found is a miss; other failures stay tool failures"):
    assertEquals(
      ToolResults.orNotFound(Left(ResolutionError.NotFound("x")))(orFound),
      Right(OrNotFound.Missing("x"))
    )
    assertEquals(
      ToolResults.orNotFound(Left(ResolutionError.FileNotIndexed("A.scala")))(orFound),
      Left(ToolFailure("file not indexed: A.scala"))
    )
