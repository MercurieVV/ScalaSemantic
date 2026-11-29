package com.github.mercurievv.scalasemantic.mcp

import io.circe.JsonObject

class ToolCliSuite extends munit.FunSuite:

  test("--args must be a JSON object") {
    assertEquals(ToolCli.argsObjectOf("{}"), Right(JsonObject.empty))
    assertEquals(ToolCli.argsObjectOf("[1]"), Left("--args must be a JSON object"))
    assertEquals(ToolCli.argsObjectOf("\"x\""), Left("--args must be a JSON object"))
    assert(ToolCli.argsObjectOf("{nope").left.exists(_.startsWith("--args is not JSON")))
  }
