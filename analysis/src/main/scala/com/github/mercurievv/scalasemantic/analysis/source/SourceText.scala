package com.github.mercurievv.scalasemantic.analysis.source

/** Pure scans over a file's source lines that need no index: comment blanking, and whether a
  * definition already ascribes its type (which decides if an inferred-type note is redundant).
  */
object SourceText:

  /** How many lines a definition's signature may span before `ascribedInSignature` gives up: far
    * beyond any real parameter list, small enough that an unbalanced bracket in a string cannot
    * send the scan through the rest of the file.
    */
  val MaxSignatureLines: Int = 200

  /** Whether the definition whose name starts at `nameStart` on `line` already has an explicit type
    * ascription: a top-level `:` (outside any `()`/`[]` group) before the `=` of its body.
    */
  def alreadyAscribed(line: String, nameStart: Int): Boolean =
    @annotation.tailrec
    def scan(i: Int, depth: Int): Boolean =
      if i >= line.length then false
      else
        line.charAt(i) match
          case '=' if depth == 0 => false
          case ':' if depth == 0 => true
          case '(' | '['         => scan(i + 1, depth + 1)
          case ')' | ']'         => scan(i + 1, depth - 1)
          case _                 => scan(i + 1, depth)
    nameStart >= 0 && nameStart < line.length && scan(nameStart, 0)

  /** [[alreadyAscribed]] for a signature that may continue past its first line: a parameter or
    * type-parameter list still open at the end of a line carries the scan on to the next, so
    * `def serve(\n  root: Path\n): Unit =` counts as ascribed. A line that ends outside every group
    * ends the signature, as it does in Scala. A `//` comment ends the line's scan.
    */
  def ascribedInSignature(lines: IndexedSeq[String], lineNo: Int, nameStart: Int): Boolean =
    @annotation.tailrec
    def scan(l: Int, i: Int, depth: Int): Boolean =
      lines.lift(l) match
        case None                                                       => false
        case Some(line) if i >= line.length || line.startsWith("//", i) =>
          if depth > 0 && l - lineNo < MaxSignatureLines then scan(l + 1, 0, depth)
          else false
        case Some(line) =>
          line.charAt(i) match
            case '=' if depth == 0 => false
            case ':' if depth == 0 => true
            case '(' | '['         => scan(l, i + 1, depth + 1)
            case ')' | ']'         => depth > 0 && scan(l, i + 1, depth - 1)
            case _                 => scan(l, i + 1, depth)
    lines.lift(lineNo).exists(line => nameStart >= 0 && nameStart < line.length) &&
    scan(lineNo, nameStart, 0)

  /** Blank out line and block comments while preserving line count and string literals. */
  @SuppressWarnings(
    Array(
      "org.wartremover.warts.MutableDataStructures",
      "org.wartremover.warts.Var",
      "org.wartremover.warts.While"
    )
  )
  def stripComments(lines: IndexedSeq[String]): IndexedSeq[String] =
    val text = lines.mkString("\n")
    val out = new StringBuilder(text.length)
    // scalafix:off DisableSyntax.var
    var i = 0
    var inString = false
    var inChar = false
    var block = 0
    while i < text.length do
      val c = text.charAt(i)
      val d = if i + 1 < text.length then text.charAt(i + 1) else '\u0000'
      if block > 0 then
        if c == '*' && d == '/' then
          out.append("  ")
          i += 2
          block -= 1
        else
          out.append(if c == '\n' then '\n' else ' ')
          i += 1
      else if inString then
        out.append(c)
        if c == '\\' then
          out.append(d)
          i += 2
        else
          if c == '"' then inString = false
          i += 1
      else if inChar then
        out.append(c)
        if c == '\\' then
          out.append(d)
          i += 2
        else
          if c == '\'' then inChar = false
          i += 1
      else if c == '"' then
        inString = true
        out.append(c)
        i += 1
      else if c == '\'' then
        inChar = true
        out.append(c)
        i += 1
      else if c == '/' && d == '/' then
        while i < text.length && text.charAt(i) != '\n' do
          out.append(' ')
          i += 1
      else if c == '/' && d == '*' then
        block += 1
        out.append("  ")
        i += 2
      else
        out.append(c)
        i += 1
    // scalafix:on DisableSyntax.var
    out.toString.split("\n", -1).toIndexedSeq
