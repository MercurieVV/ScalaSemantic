package com.github.mercurievv.scalasemantic.mcp

import io.circe.Json

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** The server's opt-in file log: the sink, the per-tool-call line and the configuration. */
object Logging:

  /** Open the append-mode log sink for a run. Resolves the file from `SCALASEMANTIC_LOG_FILE`, else
    * `<root>/<name>.log`. Returns a `log(line)` function that prepends an ISO-8601 timestamp and
    * flushes each line (so a `tail -f` sees entries live). Parent dirs are created.
    */
  def fileLogger(rootPath: Path, name: String): String => Unit =
    val logPath = Option(System.getenv("SCALASEMANTIC_LOG_FILE"))
      .map(_.trim)
      .filter(_.nonEmpty)
      .map(Paths.get(_))
      .getOrElse(rootPath.resolve(s"$name.log"))
    Option(logPath.getParent).foreach(p => Files.createDirectories(p))
    val out = java.io.PrintWriter(
      java.io.OutputStreamWriter(
        java.io.FileOutputStream(logPath.toFile, /* append = */ true),
        "UTF-8"
      ),
      /* autoFlush = */ true
    )
    line => out.println(s"[$name] ${java.time.LocalDateTime.now()} $line")

  /** Per-tool-call logger over a `log` sink: one line per call with the tool name and its arguments
    * (long arguments are truncated).
    */
  def logToolCall(log: String => Unit)(name: String, args: Json): Unit =
    val argStr = args.noSpaces
    val shown = if argStr.length > 300 then argStr.take(300) + "…" else argStr
    log(s"call $name $shown")

  /** Logging configuration, off by default. When `enabled` is false NO log file is created — the
    * server is silent. `enabled` turns on diagnostic logging (startup line + per-tool-call lines);
    * `logOutputs` additionally records each JSON-RPC response sent back to the client (i.e. what
    * the LLM receives). `logOutputs` implies a sink, so it works even without `enabled`.
    */
  final case class LogConfig(enabled: Boolean = false, logOutputs: Boolean = false):
    /** A sink is needed if either kind of logging is on. */
    def active: Boolean = enabled || logOutputs
  object LogConfig:
    val off: LogConfig = LogConfig()
