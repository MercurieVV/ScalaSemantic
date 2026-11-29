package com.github.mercurievv.scalasemantic.mcp

import io.circe.Json

/** A single MCP tool: its name, one-line description, JSON-Schema for arguments, and a handler
  * producing a (deliberately lean) JSON result.
  */
final case class Tool(
    name: String,
    description: String,
    inputSchema: Json,
    run: Json => Json,
    outputSchema: Option[Json] = None
)
