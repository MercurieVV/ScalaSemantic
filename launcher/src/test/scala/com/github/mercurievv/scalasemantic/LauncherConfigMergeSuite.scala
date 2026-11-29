package com.github.mercurievv.scalasemantic

import org.scalacheck.Gen
import org.scalacheck.Prop.forAll

/** [[LauncherConfigMerge.quote]]: the one string-literal encoder behind every JSON, TOML and YAML
  * value the launcher writes into a client's config file.
  */
class LauncherConfigMergeSuite extends munit.ScalaCheckSuite:

  private def q(s: String) = LauncherConfigMerge.quote(s)

  test("a plain string is only wrapped in quotes"):
    assertEquals(q("scalasemantic-mcp"), "\"scalasemantic-mcp\"")

  test("quote and backslash are escaped"):
    assertEquals(q("C:\\a \"b\""), "\"C:\\\\a \\\"b\\\"\"")

  test("the short escapes \\b \\t \\n \\f \\r"):
    assertEquals(q("\b\t\n\f\r"), "\"\\b\\t\\n\\f\\r\"")

  test("any other control character and DEL become \\u escapes"):
    assertEquals(q("a\u0001b"), "\"a\\u0001b\"")
    assertEquals(q("\u001f\u007f"), "\"\\u001f\\u007f\"")

  test("non-ASCII text is kept as is"):
    assertEquals(q("ünïcödé → ok"), "\"ünïcödé → ok\"")

  private val anyText: Gen[String] =
    Gen
      .listOf(Gen.frequency(3 -> Gen.choose('\u0000', '\u00ff'), 1 -> Gen.oneOf('"', '\\')))
      .map(_.mkString)

  property("quote output never carries a raw control character or DEL"):
    forAll(anyText) { s =>
      q(s).forall(c => c >= ' ' && c != '\u007f')
    }

  property("quote output is one literal: no unescaped quote inside"):
    forAll(anyText) { s =>
      val body = q(s).drop(1).dropRight(1)
      val unescapedQuote = body
        .foldLeft((false, false)) { case ((found, esc), c) =>
          if esc then (found, false)
          else if c == '\\' then (found, true)
          else (found || c == '"', false)
        }
        ._1
      q(s).startsWith("\"") && q(s).endsWith("\"") && !unescapedQuote
    }
