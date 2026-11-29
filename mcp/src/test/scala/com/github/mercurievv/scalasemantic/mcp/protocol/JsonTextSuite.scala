package com.github.mercurievv.scalasemantic.mcp.protocol

import io.circe.Json
import io.circe.syntax.*

/** Pins `JsonText.pretty` to the output of the hand-rolled printer it replaced (`J.write(j, 2)`,
  * removed in Task 8): two-space indent, `"key": value`, empty containers as `{}` / `[]` at any
  * depth, string content escaped exactly as circe's compact printer does.
  */
class JsonTextSuite extends munit.FunSuite:

  test("an empty object at the root") {
    assertEquals(JsonText.pretty(Json.obj()), "{}")
  }

  test("an empty object nested two levels deep") {
    val j = Json.obj("a" -> Json.obj("b" -> Json.obj()))
    assertEquals(JsonText.pretty(j), "{\n  \"a\": {\n    \"b\": {}\n  }\n}")
  }

  test("an empty array, at the root and as a value") {
    assertEquals(JsonText.pretty(Json.arr()), "[]")
    assertEquals(JsonText.pretty(Json.obj("xs" -> Json.arr())), "{\n  \"xs\": []\n}")
  }

  test("an array of empty objects") {
    assertEquals(JsonText.pretty(Json.arr(Json.obj(), Json.obj())), "[\n  {},\n  {}\n]")
  }

  test("a string holding a brace and an escaped newline is not mistaken for an empty object") {
    val j = Json.obj("s" -> "{\n  \n}".asJson, "t" -> "a{b".asJson)
    assertEquals(
      JsonText.pretty(j),
      "{\n  \"s\": \"{\\n  \\n}\",\n  \"t\": \"a{b\"\n}"
    )
  }

  test("a non-ASCII key and value are written as is") {
    val j = Json.obj("ключ" -> "é→".asJson, "n" -> 2.asJson)
    assertEquals(JsonText.pretty(j), "{\n  \"ключ\": \"é→\",\n  \"n\": 2\n}")
  }
