package com.github.mercurievv.scalasemantic.analysis.symbols

import com.github.mercurievv.scalasemantic.analysis.Analyzer
import com.github.mercurievv.scalasemantic.analysis.source.SourceContext
import com.github.mercurievv.scalasemantic.model.*
import com.github.mercurievv.scalasemantic.model.InputTypes.*

import java.nio.file.Files
import java.nio.file.Path
import scala.meta.internal.semanticdb.Scala.*

/** How a tool's symbol argument becomes the one symbol the tool answers about. An argument is a
  * SemanticDB symbol, a dotted FQN, or a file path standing for the symbols that file defines;
  * every way it can fail to name exactly one symbol of the wanted kind is a [[ResolutionError]],
  * never an exception, so the caller decides how a failure is reported.
  */
object SymbolResolution:

  /** A raw SemanticDB symbol (e.g. `com/ollo/SuperClass#method().`) OR a dotted FQN (e.g.
    * `com.ollo.SuperClass.method()`, a trailing `()` stripped). Tried as a raw symbol FIRST, but
    * only accepted if it resolves to a definition in the index: scalameta's symbol grammar also
    * accepts a plain dotted FQN as a (bogus, non-existent) chain of term symbols, so syntactic
    * validity alone cannot tell the two forms apart. Otherwise its leaf name is looked up exactly,
    * preferring the candidate whose own dotted FQN matches; among several same-named candidates
    * with none matching the owner path, the first is returned with a note explaining the fallback.
    * Unknown names are [[ResolutionError.NotFound]] with near misses of the leaf name.
    */
  def symbolOrFqn(az: Analyzer, raw: String): Either[ResolutionError, (String, Option[String])] =
    val src = az.source
    val direct =
      SemanticDbSymbol.from(raw).toOption.filter(v => src.symbolDefinitionRange(v.value).isDefined)
    direct match
      case Some(v) => Right((v.value, None))
      case None    =>
        val segments = raw.stripSuffix("()").split("[.#]").filter(_.nonEmpty).toList
        val leaf = segments.lastOption.toList
        val candidates = leaf.flatMap(az.symbols.findSymbol(_, exact = true))
        val ownerMatch = candidates.find(c =>
          src.dottedFqn(c.symbol).split("\\.").toList.takeRight(segments.size) == segments
        )
        (ownerMatch, candidates) match
          case (Some(exact), _)      => Right((exact.symbol, None))
          case (None, single :: Nil) => Right((single.symbol, None))
          case (None, first :: _)    =>
            Right(
              (first.symbol, Some(s"ambiguous FQN '$raw'; using first candidate ${first.symbol}"))
            )
          case (None, Nil) =>
            Left(ResolutionError.NotFound(raw, leaf.flatMap(az.symbols.nearMisses)))

  /** A type symbol, or a file path standing for the file's TOP-LEVEL classes, traits, objects and
    * type aliases.
    */
  def typeSymbol(az: Analyzer, root: Path, raw: String): Either[ResolutionError, TypeSymbol] =
    TypeSymbol
      .from(raw)
      .left
      .flatMap(_ =>
        fileSymbol(az, root, raw, "a type")(
          _.filter(e => TypeKinds.contains(e.kind)),
          TypeSymbol.from
        )
      )

  /** A method symbol, or a file path standing for every method the file defines, at any depth. */
  def methodSymbol(az: Analyzer, root: Path, raw: String): Either[ResolutionError, MethodSymbol] =
    MethodSymbol
      .from(raw)
      .left
      .flatMap(_ => fileSymbol(az, root, raw, "a method")(methodsIn, MethodSymbol.from))

  /** A method, `val` or `var` symbol, or a file path standing for the file's methods (values are
    * addressable by symbol only).
    */
  def methodOrTerm(
      az: Analyzer,
      root: Path,
      raw: String
  ): Either[ResolutionError, MethodOrTermSymbol] =
    MethodOrTermSymbol
      .from(raw)
      .left
      .flatMap(_ =>
        fileSymbol(az, root, raw, "a method or value")(methodsIn, MethodOrTermSymbol.from)
      )

  /** The document a `source_ranges` target reads: a literal file path (with `.scala` appended when
    * the path as given is no file) for a file-shaped target, or else the defining file of the
    * symbol/FQN [[symbolOrFqn]] resolves it to, with that resolution's note.
    */
  def rangeTarget(
      az: Analyzer,
      root: Path,
      target: String
  ): Either[ResolutionError, (DocumentUri, Option[String])] =
    if looksLikeFilePath(target, root) then
      val candidate =
        if Files.isRegularFile(root.resolve(target)) then target else s"$target.scala"
      DocumentUri
        .from(candidate)
        .toOption
        .filter(_ => Files.isRegularFile(root.resolve(candidate)))
        .map(uri => (uri, None))
        .toRight(ResolutionError.NotFound(target, Nil))
    else
      symbolOrFqn(az, target).flatMap { (sym, note) =>
        az.source
          .symbolDefinitionRange(sym)
          .map((uri, _) => (uri, note))
          .toRight(ResolutionError.NotFound(target, Nil))
      }

  private val TypeKinds: Set[SymbolKind] =
    Set(SymbolKind.Class, SymbolKind.Trait, SymbolKind.Object, SymbolKind.Type)

  /** Every [[OutlineEntry]] of a tree, depth-first (parents before children). */
  private def flatten(entries: List[OutlineEntry]): List[OutlineEntry] =
    entries.flatMap(e => e :: flatten(e.children))

  private def methodsIn(entries: List[OutlineEntry]): List[OutlineEntry] =
    flatten(entries).filter(_.kind == SymbolKind.Method)

  /** Whether an argument looks like a file path rather than a SemanticDB symbol. A value that
    * parses as a symbol is NEVER a file path: almost every global symbol contains `/`, so a `/`
    * check alone would misread `pkg/Type.valName.` as a file. Otherwise: it contains a `/`, ends in
    * a source-file extension, or exists as a regular file under `root`.
    */
  private def looksLikeFilePath(value: String, root: Path): Boolean =
    SemanticDbSymbol.from(value).isLeft && (
      value.contains("/") || value.endsWith(".scala") || value.endsWith(".sc") ||
        value.endsWith(".mill") || Files.isRegularFile(root.resolve(value))
    )

  /** The one symbol of the wanted kind a file-path argument stands for: `pick` chooses the outline
    * entries that count, `parse` types their symbols. A value that is no file path is a symbol of
    * the wrong kind (or no symbol at all).
    */
  private def fileSymbol[A](az: Analyzer, root: Path, raw: String, wanted: String)(
      pick: List[OutlineEntry] => List[OutlineEntry],
      parse: String => Either[String, A]
  ): Either[ResolutionError, A] =
    if !looksLikeFilePath(raw, root) then Left(notWanted(az, wanted, raw))
    else
      DocumentUri
        .from(raw)
        .toOption
        .filter(uri => Files.isRegularFile(root.resolve(uri.value))) match
        case None      => Left(ResolutionError.NotFound(raw, Nil))
        case Some(uri) =>
          outlineOf(az, root, uri) match
            case None          => Left(ResolutionError.FileNotIndexed(raw))
            case Some(entries) =>
              pick(entries).flatMap(e => parse(e.symbol).toOption.map(a => (a, e))) match
                case (a, _) :: Nil => Right(a)
                case found         =>
                  Left(
                    ResolutionError.Ambiguous(
                      raw,
                      found.map((_, e) => SymbolRef(e.symbol, e.name, e.kind))
                    )
                  )

  /** The outline of `uri`: from the compiled index when it holds the document, else from a PC-only
    * typecheck of the on-disk text when a PC backend is available.
    */
  private def outlineOf(az: Analyzer, root: Path, uri: DocumentUri): Option[List[OutlineEntry]] =
    if az.isDocumentIndexed(uri) then az.source.outline(uri)
    else
      SourceContext.pcFallback(az.ctx, root, uri, None) match
        case Some(pc) => Analyzer(pc).source.outline(uri)
        case None     => az.source.outline(uri)

  /** Why a value that is no file path is not a `wanted` symbol: no symbol at all, a symbol the
    * index does not hold (with near misses of its name), or a symbol of another kind.
    */
  private def notWanted(az: Analyzer, wanted: String, raw: String): ResolutionError =
    SemanticDbSymbol.from(raw) match
      case Right(sym) =>
        val v = sym.value
        if !az.symbols.hasSymbol(v) then
          ResolutionError.NotFound(v, az.symbols.nearMisses(v.desc.value))
        else ResolutionError.WrongKind(v, wanted, kindOf(az, v))
      case Left(_) => ResolutionError.NotFound(raw, Nil)

  /** The kind a symbol is reported as: a type's recorded kind, `Method` for a method descriptor,
    * and for a term its recorded `Object`/`PackageObject`/`Package` kind or else `Field` (a `val`/
    * `var`; Scala 3 records those as METHOD, so the descriptor, not the record, decides).
    */
  private def kindOf(az: Analyzer, v: String): SymbolKind =
    val recorded = az.ctx.index.info(v).map(i => SymbolKind.from(i.kind.toString))
    if v.desc.isType then recorded.getOrElse(SymbolKind.Type)
    else if v.desc.isMethod then SymbolKind.Method
    else recorded.filter(TermKinds.contains).getOrElse(SymbolKind.Field)

  private val TermKinds: Set[SymbolKind] =
    Set(SymbolKind.Object, SymbolKind.PackageObject, SymbolKind.Package)
