package com.github.mercurievv.scalasemantic.analysis.source

import com.github.mercurievv.scalasemantic.analysis.AnalysisContext
import com.github.mercurievv.scalasemantic.analysis.symbols.SymbolQueries
import com.github.mercurievv.scalasemantic.model.InputTypes.DocumentUri
import com.github.mercurievv.scalasemantic.model.InputTypes.SourceFormat
import com.github.mercurievv.scalasemantic.model.Location
import com.github.mercurievv.scalasemantic.model.TextMatch
import com.github.mercurievv.scalasemantic.model.UsageHit

import java.nio.file.Files
import java.nio.file.Path
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** Reading project source files for context: gutter-numbered snippets, line windows around a usage,
  * best-effort reads and the walk over every `.scala` file under a root.
  */
object SourceContext:

  /** The source lines a [[Location]] spans, gutter-numbered exactly like `annotated_source`'s
    * `plain` format (1-based, absolute file line numbers) — reuses [[SourceView.result]] on the
    * whole file so the gutter logic is never duplicated, then slices the rendered lines down to the
    * location's range. `None` when the file cannot be read.
    */
  def sourceSnippet(root: Path, l: Location): Option[String] =
    val file = root.resolve(l.uri)
    if !Files.isRegularFile(file) then None
    else
      readFileText(file).flatMap { text =>
        val rawLines = text.split("\n", -1).toIndexedSeq
        val rendered =
          SourceView.result(l.uri, rawLines, rawLines, Nil, SourceFormat.Plain, false, Nil)
        val renderedLines = rendered.source.split("\n", -1).toIndexedSeq
        val start = math.max(0, l.range.start.line)
        val end = math.min(renderedLines.size - 1, l.range.end.line)
        if start > end then None else Some(renderedLines.slice(start, end + 1).mkString("\n"))
      }

  /** `radius` lines around `line` (0-based), clamped to `rawLines`'s bounds — used to build
    * `find_usages`'s optional `contextLines` output.
    */
  def linesAround(rawLines: IndexedSeq[String], line: Int, radius: Int): List[String] =
    rawLines.slice(math.max(0, line - radius), math.min(rawLines.length, line + radius + 1)).toList

  /** Reads each distinct `uri` among `locations` at most once and pairs every [[Location]] with the
    * `contextLines`-line window around it, wrapped in a [[UsageHit]]. A file that fails to read
    * yields an empty `context` for every hit in that uri rather than failing the whole request.
    */
  def withContext(root: Path, locations: List[Location], contextLines: Int): List[UsageHit] =
    val rawLinesByUri = locations
      .map(_.uri)
      .distinct
      .map(uri => uri -> readFileText(root.resolve(uri)).map(_.split("\n", -1).toIndexedSeq))
      .toMap
    locations.map { location =>
      val context = rawLinesByUri.get(location.uri).flatten match
        case Some(rawLines) => linesAround(rawLines, location.range.start.line, contextLines)
        case None           => Nil
      UsageHit(location, context)
    }

  /** Directory name segments to skip while walking `root` for `search_text` — build output and VCS
    * metadata are never source we want matched, and skipping them keeps the walk fast.
    */
  val SearchTextExcludedDirs: Set[String] =
    Set(".git", ".worktrees", "out", "target", "node_modules", ".bloop", ".metals")

  /** Every `.scala` file under `root`, as project-relative uri strings, sorted for deterministic
    * output. Skips [[SearchTextExcludedDirs]] entirely rather than filtering after the fact.
    *
    * Exclusions are matched on the path RELATIVE to `root`: `root` itself may legitimately sit
    * inside an excluded directory (e.g. an agent worktree under `.worktrees/`), and matching on the
    * absolute path would then exclude every file in the project.
    */
  def scalaFilesUnder(root: Path): List[String] =
    Using.resource(Files.walk(root).nn) { stream =>
      stream
        .iterator()
        .nn
        .asScala
        .map(p => (p, root.relativize(p).nn))
        .filterNot((_, rel) =>
          rel.iterator().nn.asScala.exists(seg => SearchTextExcludedDirs(seg.toString))
        )
        .filter((p, _) => Files.isRegularFile(p) && p.toString.endsWith(".scala"))
        .map((_, rel) => rel.toString)
        .toList
        .sorted
    }

  /** The lines of the `.scala` files under `root` ([[scalaFilesUnder]], those `pathFilter` matches
    * as a glob, all when absent) in which `pattern` finds a match, in file order, at most `limit`;
    * a file that cannot be read is skipped. Files are read lazily, so the walk stops reading once
    * `limit` lines matched.
    */
  def searchText(
      root: Path,
      pattern: java.util.regex.Pattern,
      pathFilter: Option[String],
      limit: Int
  ): List[TextMatch] =
    scalaFilesUnder(root)
      .filter(SymbolQueries.globMatcher(pathFilter))
      .iterator
      .flatMap { uri =>
        readFileText(root.resolve(uri)).toList.flatMap { content =>
          content
            .split("\n", -1)
            .iterator
            .zipWithIndex
            .collect {
              case (lineText, idx) if pattern.matcher(lineText).find() =>
                TextMatch(uri, idx, lineText)
            }
            .toList
        }
      }
      .take(limit)
      .toList

  /** Best-effort read of `file`'s UTF-8 text — `None` when it cannot be read (deleted between the
    * existence check and the read, permissions, etc.) rather than letting the tool crash.
    */
  def readFileText(file: Path): Option[String] =
    try Some(Files.readString(file).nn)
    catch case _: java.io.IOException => None

  /** The PC-fallback rule for a file the compiled index does not hold: a presentation-compiler-only
    * context over `text` (the file's on-disk contents when `None`) of the file at `uri`. The file
    * must exist on disk (the PC needs a resolvable path); `None` when it does not, when it cannot
    * be read, or without a PC backend. The single place that decides how such a file is
    * typechecked.
    */
  def pcFallback(
      ctx: AnalysisContext,
      root: Path,
      uri: DocumentUri,
      text: Option[String]
  ): Option[AnalysisContext] =
    val file = root.resolve(uri.value)
    if !Files.isRegularFile(file) then None
    else text.orElse(readFileText(file)).flatMap(src => ctx.bufferOnly(file.toUri, src, uri.value))

  /** The PC-only context that answers about `uri` when the compiled index does not hold it (see
    * [[pcFallback]], over the on-disk text); `None` when the index holds it, or when no fallback is
    * possible. The single rule for which engine outlines or types a file.
    */
  def unindexedFallback(
      ctx: AnalysisContext,
      root: Path,
      uri: DocumentUri
  ): Option[AnalysisContext] =
    if isIndexed(ctx, uri) then None else pcFallback(ctx, root, uri, None)

  /** Whether the compiled index of `ctx` holds the document at `uri`. */
  def isIndexed(ctx: AnalysisContext, uri: DocumentUri): Boolean =
    ctx.index.document(uri.value).isDefined

  /** Best-effort read of `file`'s bytes — `None` when it cannot be read. */
  def readFileBytes(file: Path): Option[Array[Byte]] =
    try Some(Files.readAllBytes(file).nn)
    catch case _: java.io.IOException => None

  /** The character offset into `text` of 0-based (`line`, `character`) — the sum of the lengths
    * (plus one for the `\n`) of the lines before `line`, plus `character`.
    */
  def offsetOf(text: String, line: Int, character: Int): Int =
    val lines = text.split("\n", -1).nn
    // A column past the line's end would otherwise silently point into the NEXT line.
    val clamped = lines.lift(line).map(l => character.min(l.nn.length)).getOrElse(character)
    lines.take(line).map(_.nn.length + 1).sum + clamped
