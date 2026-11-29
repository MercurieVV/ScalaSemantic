package com.github.mercurievv.scalasemantic.pc.classpath

import io.circe.Decoder
import io.circe.parser

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import scala.jdk.CollectionConverters.*

/** A build's compile classpath, per module, as read from `.scala-semantic/classpath-*.json`
  * metadata or a flat classpath.
  */
final case class ResolvedClasspath(modules: Vector[ResolvedClasspathModule]):
  lazy val merged: Seq[Path] =
    modules.iterator.flatMap(_.classpath).toVector.distinct

  def moduleFor(uri: String, rootPath: Path): Option[ResolvedClasspathModule] =
    val sourcePath = pathForUri(uri, rootPath)
    val matched = modules
      .filter(module => sourcePath.startsWith(module.baseDir))
      .sortBy(module => -module.baseDir.getNameCount)
      .headOption
    matched.orElse:
      Option.when(merged.nonEmpty):
        ResolvedClasspathModule(
          id = "merged",
          baseDir = rootPath,
          scalaVersion = None,
          configuration = None,
          classpath = merged
        )

  def classpathFor(uri: String, rootPath: Path): Seq[Path] =
    moduleFor(uri, rootPath).map(_.classpath).getOrElse(Nil)

  private def pathForUri(uri: String, rootPath: Path): Path =
    val raw =
      scala.util
        .Try(java.net.URI.create(uri))
        .toOption
        .filter(u => Option(u.getScheme).isDefined) match
        case Some(parsed) if parsed.getScheme == "file" => Paths.get(parsed)
        case _                                          => Paths.get(uri)
    if raw.isAbsolute then raw.normalize().nn else rootPath.resolve(raw).normalize().nn

final case class ResolvedClasspathModule(
    id: String,
    baseDir: Path,
    scalaVersion: Option[String],
    configuration: Option[String],
    classpath: Seq[Path]
)

/** A resolved classpath and a description of where it came from (the spec, or the metadata files
  * that were discovered).
  */
final case class ResolvedClasspathWithSource(
    classpath: ResolvedClasspath,
    source: String
)

/** Finds and reads the compile classpath of the build at a root, for the presentation compiler: an
  * explicit spec (CLI argument or `SCALASEMANTIC_CLASSPATH`), else the `.scala-semantic` classpath
  * metadata discovered under the root.
  */
object ClasspathResolver:

  /** Resolve the classpath spec (arg or `SCALASEMANTIC_CLASSPATH`) to classpath metadata. If
    * neither is supplied, discover project-local `.scala-semantic/classpath-*.json` files from the
    * active root and visible subdirectories, including build output directories. A spec that names
    * an existing JSON file is parsed as module-aware metadata. A spec that names any other existing
    * file is read as a flat classpath file (newline- or path-separator-delimited). Anything else is
    * treated as a literal path-separated classpath.
    */
  def resolveClasspath(
      arg: Option[String],
      rootPath: Path
  ): Option[ResolvedClasspath] =
    resolveClasspathWithSource(explicitClasspathSpec(arg), rootPath).map(_.classpath)

  /** The explicit classpath spec: the CLI argument, else `SCALASEMANTIC_CLASSPATH`; blank is
    * absent.
    */
  def explicitClasspathSpec(arg: Option[String]): Option[String] =
    arg.orElse(Option(System.getenv("SCALASEMANTIC_CLASSPATH"))).map(_.trim).filter(_.nonEmpty)

  /** The classpath spec that governs `root`. An explicit spec describes the build the server was
    * started on, so it applies to that root only. Any other root (`set_workspace_root` to a
    * different project) discovers its own metadata; reusing the spec there would run that project's
    * presentation compiler on the first project's classpath and report the first project's
    * classpath file.
    */
  def classpathSpecFor(
      startRoot: Path,
      explicit: Option[String],
      root: Path
  ): Option[String] =
    explicit.filter(_ => root.toAbsolutePath.normalize == startRoot.toAbsolutePath.normalize)

  /** Resolve an already-chosen spec (see [[explicitClasspathSpec]]; no env lookup here), else
    * discover metadata under `rootPath`.
    */
  def resolveClasspathWithSource(
      spec: Option[String],
      rootPath: Path
  ): Option[ResolvedClasspathWithSource] =
    spec
      .map(_.trim)
      .filter(_.nonEmpty) match
      case Some(spec) =>
        val cp = resolveClasspathSpec(spec, rootPath)
        Option.when(cp.merged.nonEmpty)(ResolvedClasspathWithSource(cp, spec))
      case None =>
        val files = discoverClasspathMetadata(rootPath)
        resolveClasspathMetadataFiles(files, rootPath)
          .filter(_.merged.nonEmpty)
          .map(cp => ResolvedClasspathWithSource(cp, files.map(_.toString).mkString(", ")))

  def resolveClasspathSpec(spec: String, rootPath: Path): ResolvedClasspath =
    val fileRef = !spec.contains(java.io.File.pathSeparator)
    val asFile = if fileRef then resolvePath(spec, rootPath) else Paths.get(spec)
    val missingFileRef = fileRef && !Files.exists(asFile)
    if missingFileRef then ResolvedClasspath(Vector.empty)
    else if fileRef && Files.isRegularFile(asFile) && spec.endsWith(".json") then
      resolveClasspathMetadata(asFile, rootPath).getOrElse(ResolvedClasspath(Vector.empty))
    else
      val raw = if fileRef && Files.isRegularFile(asFile) then Files.readString(asFile) else spec
      ResolvedClasspath(
        Vector(
          ResolvedClasspathModule(
            id = "flat",
            baseDir = rootPath,
            scalaVersion = None,
            configuration = None,
            classpath = splitClasspath(raw).map(resolvePath(_, rootPath))
          )
        )
      )

  def discoverClasspathMetadata(rootPath: Path): Vector[Path] =
    val root = rootPath.toAbsolutePath.normalize().nn
    val direct = classpathMetadataFilesIn(root)
    val structured = discoverClasspathMetadataFromModules(root)
    val discovered = (direct ++ structured).distinct
    if discovered.nonEmpty then discovered else scanVisibleClasspathMetadata(root)

  private def discoverClasspathMetadataFromModules(root: Path): Vector[Path] =
    val maxDepth = 16
    val maxDirs = 5000
    def loop(
        queue: Vector[(Path, Int)],
        seenDirs: Set[Path],
        seenFiles: Set[Path],
        visited: Int,
        found: Vector[Path]
    ): Vector[Path] =
      queue.headOption match
        case None                               => found
        case Some((_, _)) if visited >= maxDirs => found
        case Some((dir, depth))                 =>
          val classpathFiles = classpathMetadataFilesIn(dir)
          val nextFiles = moduleMetadataFilesIn(dir).filterNot(seenFiles.contains)
          val childDirs =
            if depth >= maxDepth then Vector.empty
            else nextFiles.flatMap(moduleMetadataDirs(_, root))
          val nextDirs = childDirs
            .map(_.toAbsolutePath.normalize().nn)
            .filter(Files.isDirectory(_))
            .filterNot(seenDirs.contains)
          loop(
            queue.drop(1) ++ nextDirs.map(_ -> (depth + 1)),
            seenDirs ++ nextDirs,
            seenFiles ++ nextFiles,
            visited + 1,
            found ++ classpathFiles
          )

    loop(Vector(root -> 0), Set(root), Set.empty, 0, Vector.empty).distinct

  private def scanVisibleClasspathMetadata(root: Path): Vector[Path] =
    val maxDepth = 8
    val maxDirs = 2000
    def loop(
        queue: Vector[(Path, Int)],
        seen: Set[Path],
        visited: Int,
        found: Vector[Path]
    ): Vector[Path] =
      queue.headOption match
        case None                               => found.distinct
        case Some((_, _)) if visited >= maxDirs => found.distinct
        case Some((dir, depth))                 =>
          val nextFound =
            if depth > 0 then found ++ classpathMetadataFilesIn(dir)
            else found
          val children =
            if depth >= maxDepth then Vector.empty
            else
              scala.util
                .Try {
                  scala.util.Using.resource(Files.list(dir)) { stream =>
                    stream.iterator().asScala.toVector
                  }
                }
                .getOrElse(Vector.empty)
          val nextChildren = children
            .filter(p => Files.isDirectory(p) && shouldSearchDirectory(p))
            .map(_.toAbsolutePath.normalize().nn)
            .filterNot(seen.contains)
          loop(
            queue.drop(1) ++ nextChildren.map(_ -> (depth + 1)),
            seen ++ nextChildren,
            visited + 1,
            nextFound
          )

    loop(Vector(root -> 0), Set(root), 0, Vector.empty)

  private def classpathMetadataFilesIn(dir: Path): Vector[Path] =
    val metadataDir = dir.resolve(".scala-semantic").nn
    if !Files.isDirectory(metadataDir) then Vector.empty
    else
      val preferred = Vector(
        "classpath-sbt.json",
        "classpath-mill.json",
        "classpath-scala-cli.json",
        "classpath.json"
      ).map(metadataDir.resolve(_).nn).filter(p => Files.isRegularFile(p))
      val millFragments =
        scala.util
          .Try {
            scala.util.Using.resource(Files.list(metadataDir)) { stream =>
              stream.iterator().asScala.toVector.filter { p =>
                Files.isRegularFile(p) &&
                p.getFileName.toString.startsWith("classpath-mill-") &&
                p.getFileName.toString.endsWith(".json")
              }
            }
          }
          .getOrElse(Vector.empty)
      (preferred ++ millFragments).distinct

  private def moduleMetadataFilesIn(dir: Path): Vector[Path] =
    val metadataDir = dir.resolve(".scala-semantic").nn
    if !Files.isDirectory(metadataDir) then Vector.empty
    else
      Vector(
        "modules-sbt.json",
        "modules-mill.json",
        "modules-scala-cli.json",
        "modules.json"
      ).map(metadataDir.resolve(_).nn).filter(p => Files.isRegularFile(p)).distinct

  private def moduleMetadataDirs(path: Path, rootPath: Path): Vector[Path] =
    scala.util
      .Try {
        readModules[ModuleDirs](path).flatMap(_.dirs.map(resolvePath(_, rootPath)))
      }
      .getOrElse(Vector.empty)

  private def shouldSearchDirectory(path: Path): Boolean =
    val name = path.getFileName.toString
    !name.startsWith(".") &&
    !Set("node_modules", "project").contains(name)

  private def resolveClasspathMetadata(path: Path, rootPath: Path): Option[ResolvedClasspath] =
    resolveClasspathMetadataFiles(metadataFilesFor(path), rootPath)

  private def metadataFilesFor(path: Path): Vector[Path] =
    if path.getFileName.toString == "classpath-mill.json" then
      val parent = path.getParent
      if Option(parent).isDefined && Files.exists(parent) then
        scala.util.Using.resource(Files.list(parent)) { stream =>
          stream
            .iterator()
            .asScala
            .filter(p =>
              Files.isRegularFile(p) && p.getFileName.toString
                .startsWith("classpath-mill-") && p.getFileName.toString.endsWith(".json")
            )
            .toVector
        } :+ path
      else Vector(path)
    else Vector(path)

  private def resolveClasspathMetadataFiles(
      paths: Vector[Path],
      rootPath: Path
  ): Option[ResolvedClasspath] =
    scala.util.Try {
      val files = paths.flatMap(metadataFilesFor).distinct
      val modules = files.distinct.filter(Files.exists(_)).flatMap { f =>
        readModules[ClasspathModuleJson](f).flatMap { module =>
          val classpath = module.classpath.map(resolvePath(_, rootPath)).distinct
          if classpath.isEmpty then None
          else
            Some(
              ResolvedClasspathModule(
                id = module.id.getOrElse(""),
                baseDir = resolvePath(module.baseDir.getOrElse("."), rootPath),
                scalaVersion = module.scalaVersion,
                configuration = module.configuration,
                classpath = classpath
              )
            )
        }
      }
      ResolvedClasspath(modules)
    }.toOption

  private def splitClasspath(raw: String): Vector[String] =
    raw
      .split("[\\n" + java.io.File.pathSeparator + "]")
      .iterator
      .map(_.trim)
      .filter(_.nonEmpty)
      .toVector

  private def resolvePath(path: String, rootPath: Path): Path =
    val p = Paths.get(path)
    if p.isAbsolute then p.normalize().nn else rootPath.resolve(p).normalize().nn

  // --- build metadata (`.scala-semantic/*.json`) -----------------------------

  /** The `modules` array of a build-metadata file. A malformed file fails the read (callers fall
    * back to no metadata).
    */
  private def readModules[A: Decoder](file: Path): Vector[A] =
    parser
      .parse(Files.readString(file))
      .flatMap(_.hcursor.get[Vector[A]]("modules"))
      .fold(e => sys.error(s"$file: ${e.getMessage}"), identity)

  /** A module's source and output directories in `modules-*.json` (snake or camel case keys). */
  private final case class ModuleDirs(dirs: Vector[String])

  private given Decoder[ModuleDirs] = Decoder.instance: c =>
    def either(snake: String, camel: String): Decoder.Result[Option[String]] =
      c.get[Option[String]](snake)
        .flatMap(_.fold(c.get[Option[String]](camel))(s => Right(Some(s))))
    for
      sources <- either("path_from_root", "pathFromRoot")
      out <- either("path_to_out_dir", "pathToOutDir")
    yield ModuleDirs(Vector(sources, out).flatten)

  /** One module of a `classpath-*.json` file. */
  private final case class ClasspathModuleJson(
      id: Option[String],
      baseDir: Option[String],
      scalaVersion: Option[String],
      configuration: Option[String],
      classpath: Vector[String]
  ) derives Decoder
