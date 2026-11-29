package com.github.mercurievv.scalasemantic.mcp.protocol

import io.circe.Json
import io.circe.syntax.*

class RpcResponseSuite extends munit.FunSuite:

  test("a null result is still written: a response carries exactly one of result and error") {
    assertEquals(
      RpcResponse.ok(Json.fromInt(1), Json.Null).asJson.noSpaces,
      """{"jsonrpc":"2.0","id":1,"result":null}"""
    )
  }

  test("an error response has no result key, and an absent error data is dropped") {
    assertEquals(
      RpcResponse.failure(Json.fromInt(7), RpcError.InvalidRequest, "bad").asJson.noSpaces,
      """{"jsonrpc":"2.0","id":7,"error":{"code":-32600,"message":"bad"}}"""
    )
  }
