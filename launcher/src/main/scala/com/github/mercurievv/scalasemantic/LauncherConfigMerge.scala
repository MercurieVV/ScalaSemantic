package com.github.mercurievv.scalasemantic

import scala.annotation.tailrec

private[scalasemantic] object LauncherConfigMerge:
  def mergeJson(
      existing: Option[String],
      serverName: String,
      argv: Seq[String],
      extraFields: Seq[(String, String)]
  ): String =
    val fresh = renderMcpJson(serverName, argv, extraFields)
    val src = existing.getOrElse("")
    val rootOpen = if src.trim.isEmpty then -1 else src.indexOf('{')
    val rootClose = if rootOpen < 0 then -1 else matchBracket(src, rootOpen)
    if rootClose < 0 then fresh
    else
      val entry = jsonEntry(argv, extraFields)
      val msKey = findJsonKey(src, rootOpen + 1, rootClose, "mcpServers")
      if msKey < 0 then
        val block = s"""\n  "mcpServers": {\n    ${quote(serverName)}: $entry\n  }"""
        insertMember(src, rootOpen, rootClose, block)
      else
        val objOpen = src.indexOf('{', src.indexOf(':', msKey))
        val objClose = matchBracket(src, objOpen)
        val snKey = findJsonKey(src, objOpen + 1, objClose, serverName)
        if snKey >= 0 then
          val vs = skipWs(src, src.indexOf(':', snKey) + 1, objClose)
          val ve = jsonValueEnd(src, vs, objClose)
          src.substring(0, vs) + entry + src.substring(ve)
        else insertMember(src, objOpen, objClose, s"""\n    ${quote(serverName)}: $entry""")

  def mergeToml(existing: Option[String], serverName: String, argv: Seq[String]): String =
    val fresh = renderCodexToml(serverName, argv)
    val src = existing.getOrElse("")
    val body =
      if src.trim.isEmpty then fresh
      else
        val header = s"[mcp_servers.${tomlKey(serverName)}]"
        val lines = src.split("\n", -1).toVector
        val idx = lines.indexWhere(_.trim == header)
        if idx < 0 then
          val sep = if src.endsWith("\n") then "" else "\n"
          src + sep + "\n" + fresh
        else
          val end = lines.indexWhere(_.trim.startsWith("["), idx + 1) match
            case -1 => lines.length
            case e  => e
          (lines.take(idx) ++ fresh.split("\n", -1) ++ lines.drop(end)).mkString("\n")
    withTrailingNewline(body)

  def mergeYaml(existing: Option[String], serverName: String, argv: Seq[String]): String =
    val fresh = renderContinueYaml(serverName, argv)
    val src = existing.getOrElse("")
    val body =
      if src.trim.isEmpty then fresh
      else
        val item = continueItem(serverName, argv)
        val lines = src.split("\n", -1).toVector
        val msIdx = lines.indexWhere(_.matches("""mcpServers:\s*"""))
        if msIdx < 0 then
          val sep = if src.endsWith("\n") then "" else "\n"
          src + sep + "mcpServers:\n" + item
        else
          val blockEnd =
            lines.indexWhere(l => !l.startsWith(" ") && l.trim.nonEmpty, msIdx + 1) match
              case -1 => lines.length
              case e  => e
          val nameLine = s"- name: ${quote(serverName)}"
          val itemIdx =
            (msIdx + 1).until(blockEnd).find(i => lines.lift(i).exists(_.trim == nameLine))
          itemIdx match
            case Some(s0) =>
              val indent = lines.lift(s0).fold(0)(leadingSpaces)
              val e = (s0 + 1)
                .until(blockEnd)
                .find(i =>
                  lines
                    .lift(i)
                    .exists(line => leadingSpaces(line) == indent && line.trim.startsWith("- "))
                )
                .getOrElse(blockEnd)
              (lines.take(s0) ++ item.split("\n", -1) ++ lines.drop(e)).mkString("\n")
            case None =>
              (lines.take(msIdx + 1) ++ item.split("\n", -1) ++ lines.drop(msIdx + 1))
                .mkString("\n")
    withTrailingNewline(body)

  private def jsonEntry(argv: Seq[String], extraFields: Seq[(String, String)]): String =
    val (command, args) = splitArgv(argv)
    val argsJson = args.map(quote).mkString("[", ", ", "]")
    val extra = extraFields.map { case (name, value) =>
      s",\n      ${quote(name)}: $value"
    }.mkString
    s"""|{
        |      "command": ${quote(command)},
        |      "args": $argsJson$extra
        |    }""".stripMargin

  private def renderMcpJson(
      serverName: String,
      argv: Seq[String],
      extraFields: Seq[(String, String)]
  ): String =
    s"""|{
        |  "mcpServers": {
        |    ${quote(serverName)}: ${jsonEntry(argv, extraFields)}
        |  }
        |}
        |""".stripMargin

  private def renderCodexToml(serverName: String, argv: Seq[String]): String =
    val (command, args) = splitArgv(argv)
    val argsToml = args.map(quote).mkString("[", ", ", "]")
    s"""|[mcp_servers.${tomlKey(serverName)}]
        |command = ${quote(command)}
        |args = $argsToml
        |startup_timeout_sec = 60
        |tool_timeout_sec = 60""".stripMargin

  private def continueItem(serverName: String, argv: Seq[String]): String =
    val (command, argvArgs) = splitArgv(argv)
    val args =
      if argvArgs.isEmpty then ""
      else argvArgs.map(a => s"\n      - ${quote(a)}").mkString("\n    args:", "", "")
    s"""|  - name: ${quote(serverName)}
        |    command: ${quote(command)}$args
        |    connectionTimeout: 60000""".stripMargin

  private def renderContinueYaml(serverName: String, argv: Seq[String]): String =
    s"""|name: ScalaSemantic MCP
        |version: 1.0.0
        |schema: v1
        |mcpServers:
        |${continueItem(serverName, argv)}
        |""".stripMargin

  private def withTrailingNewline(s: String): String =
    s.replaceAll("\\R+\\z", "") + "\n"

  private def leadingSpaces(line: String): Int = line.takeWhile(_ == ' ').length

  private def splitArgv(argv: Seq[String]): (String, Seq[String]) =
    argv match
      case command +: args => command -> args
      case _               => "" -> Seq.empty

  private def jsonValueEnd(s: String, vs: Int, limit: Int): Int =
    s.charAt(vs) match
      case '{' | '[' => matchBracket(s, vs) + 1
      case '"'       => stringEnd(s, vs, limit)
      case _         =>
        @tailrec def scan(i: Int): Int =
          if i < limit && s.charAt(i) != ',' && s.charAt(i) != '}' then scan(i + 1) else i
        @tailrec def back(i: Int): Int =
          if i > vs && s.charAt(i - 1).isWhitespace then back(i - 1) else i
        back(scan(vs))

  private def tomlKey(value: String): String =
    if value.matches("[A-Za-z0-9_-]+") then value else quote(value)

  // ---- Text-level JSON editing, shared with LauncherSetup and LauncherGuardHook --------------
  // Find a key, match a bracket, splice a member in: every byte of the user's file outside the
  // splice is left alone, which a parse-and-reprint would not do (key order, formatting).

  /** `value` as a double-quoted string literal. The escapes are the common subset of JSON strings,
    * TOML basic strings and YAML double-quoted scalars, so one function serves all three formats.
    * Every other control character (below U+0020, and DEL) becomes a `\uXXXX` escape: TOML forbids
    * them raw in a basic string, and no output format should carry them invisibly.
    */
  def quote(value: String): String =
    "\"" + value.flatMap {
      case '"'                           => "\\\""
      case '\\'                          => "\\\\"
      case '\b'                          => "\\b"
      case '\f'                          => "\\f"
      case '\n'                          => "\\n"
      case '\r'                          => "\\r"
      case '\t'                          => "\\t"
      case c if c < ' ' || c == '\u007f' => "\\u%04x".format(c.toInt)
      case c                             => c.toString
    } + "\""

  /** The first index at or after `i` (below `limit`) that is not whitespace. */
  @tailrec def skipWs(s: String, i: Int, limit: Int): Int =
    if i < limit && s.charAt(i).isWhitespace then skipWs(s, i + 1, limit) else i

  /** The index just past the closing quote of the string literal opening at `open`; `limit` when it
    * is not closed before `limit`.
    */
  private def stringEnd(s: String, open: Int, limit: Int): Int =
    @tailrec def loop(i: Int, esc: Boolean): Int =
      if i >= limit then limit
      else
        val c = s.charAt(i)
        if esc then loop(i + 1, esc = false)
        else if c == '\\' then loop(i + 1, esc = true)
        else if c == '"' then i + 1
        else loop(i + 1, esc = false)
    loop(open + 1, esc = false)

  /** The index of the bracket closing the one at `openIdx`, skipping string literals; `-1` when it
    * is never closed.
    */
  def matchBracket(s: String, openIdx: Int): Int =
    @tailrec def loop(i: Int, depth: Int): Int =
      if i >= s.length then -1
      else
        s.charAt(i) match
          case '"'       => loop(stringEnd(s, i, s.length), depth)
          case '{' | '[' => loop(i + 1, depth + 1)
          case '}' | ']' => if depth - 1 == 0 then i else loop(i + 1, depth - 1)
          case _         => loop(i + 1, depth)
    loop(openIdx, 0)

  /** The index of the opening quote of `key` as a member name directly inside `[start, end)` (not
    * in a nested object or array); `-1` when absent.
    */
  def findJsonKey(s: String, start: Int, end: Int, key: String): Int =
    val target = "\"" + key + "\""
    def isKeyAt(i: Int): Boolean =
      s.regionMatches(i, target, 0, target.length) && {
        val j = skipWs(s, i + target.length, end)
        j < end && s.charAt(j) == ':'
      }
    @tailrec def loop(i: Int, depth: Int): Int =
      if i >= end then -1
      else
        s.charAt(i) match
          case '"' if depth == 0 && isKeyAt(i) => i
          case '"'                             => loop(stringEnd(s, i, end), depth)
          case '{' | '['                       => loop(i + 1, depth + 1)
          case '}' | ']'                       => loop(i + 1, depth - 1)
          case _                               => loop(i + 1, depth)
    loop(start, 0)

  /** `src` with `member` inserted right after the bracket at `open` (closed at `close`), followed
    * by a comma when the container already had entries.
    */
  def insertMember(src: String, open: Int, close: Int, member: String): String =
    val comma = if src.substring(open + 1, close).trim.nonEmpty then "," else ""
    src.substring(0, open + 1) + member + comma + src.substring(open + 1)
