package com.github.mercurievv.scalasemantic.architecture

import com.github.mercurievv.scalasemantic.analysis.AnalysisContext
import com.github.mercurievv.scalasemantic.analysis.Analyzer
import com.github.mercurievv.scalasemantic.analysis.source.SourceText
import com.github.mercurievv.scalasemantic.model.InputTypes.PositiveInt
import com.github.mercurievv.scalasemantic.model.StructureResult
import com.github.mercurievv.scalasemantic.model.SymbolStructure
import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import scala.jdk.CollectionConverters.*
import scala.meta.internal.semanticdb.SymbolInformation
import scala.util.Using

enum Direction:
  case LowerIsBetter, HigherIsBetter

object RefactorMetrics:
  import ArchitectureRules.*

  private val Epsilon = 1e-9
  private val JUse = """\bJ(Ops)?\.""".r
  private val MutRef = """AtomicReference\[|ConcurrentHashMap\[""".r
  private val Throw = """\bthrow\b""".r
  private val Null = """\bnull\b""".r
  private val Try = """Try\(|try \{""".r
  private val ModuleOfUri = """([^/]+)/src/main/""".r.unanchored

  private def count(r: scala.util.matching.Regex, lines: Seq[String]): Int =
    lines.iterator.map(l => r.findAllIn(l).size).sum

  /** Lines of one file with comments blanked: the text counters (`null`, `throw`, `try`, `J.`,
    * mutable refs) count code only, so prose in scaladoc can't trip them (approved by user
    * 2026-11-29).
    */
  private def code(lines: Vector[String]): IndexedSeq[String] = SourceText.stripComments(lines)

  /** `null` occurrences in code (comments excluded); exposed for the suite's counter test. */
  private[architecture] def nullsInCode(lines: Vector[String]): Int = count(Null, code(lines))

  private def isObject(info: SymbolInformation): Boolean =
    info.kind == SymbolInformation.Kind.OBJECT || info.kind == SymbolInformation.Kind.PACKAGE_OBJECT

  /** Modules whose symbols `mcp` may reach only from the composition root (Main.scala). */
  private val RootOnlyModules: Set[String] = Set("core", "pc", "launcher")

  /** References in `mcp/src/main` (outside Main.scala) to symbols defined in core, pc or launcher,
    * from SemanticDB occurrences, so nested types (e.g. `SemanticIndex.Coverage`) that the
    * structure graph misses are caught too. Each entry is `uri:line symbol`.
    */
  def mcpBoundaryLeaks(root: Path, includeMain: Boolean = false): List[String] =
    import scala.meta.internal.semanticdb.SymbolOccurrence.Role
    val docs = SemanticIndex
      .fromProject(root.toString)
      .documents
      .filter(d => isMainDoc(d) && hasSource(root)(d))
    val definedIn: Map[String, String] = docs.iterator.flatMap { d =>
      val m = d.uri.takeWhile(_ != '/')
      d.occurrences.iterator
        .filter(o =>
          o.role == Role.DEFINITION && !o.symbol.startsWith("local")
        ) // locals are per-document
        .map(_.symbol -> m)
    }.toMap
    docs.iterator
      .filter(d =>
        d.uri.startsWith("mcp/src/main/") && (includeMain || !d.uri.endsWith("/Main.scala"))
      )
      .flatMap { d =>
        d.occurrences.iterator
          .filter(o => o.role == Role.REFERENCE && definedIn.get(o.symbol).exists(RootOnlyModules))
          .map(o => s"${d.uri}:${o.range.fold(0)(_.startLine + 1)} ${o.symbol}")
      }
      .toList
      .distinct

  /** Main-source files of the scanned roots, as (module, lines). */
  private def mainFiles(root: Path): List[(String, Vector[String])] =
    (productModules ++ extraScanRoots).flatMap { m =>
      val dir = root.resolve(m).resolve("src/main")
      if Files.isDirectory(dir) then
        Using.resource(Files.walk(dir)): s =>
          s.iterator.asScala
            .filter(p => Files.isRegularFile(p) && p.getFileName.toString.endsWith(".scala"))
            .map(p => m -> Files.readAllLines(p, StandardCharsets.UTF_8).asScala.toVector)
            .toList
      else Nil
    }

  /** Main sources of the product modules only. Fixtures, docs and examples (`docExamples`,
    * `mdoc-docs`) stay out of the graph and the clone scan, so the metrics don't depend on which of
    * those modules happen to be compiled (after `clean`, mdoc-docs exists only as scalafix's
    * SemanticDB copy).
    */
  private def isMainDoc(doc: scala.meta.internal.semanticdb.TextDocument): Boolean =
    productModules.exists(m => doc.uri.startsWith(s"$m/src/main/"))

  /** Class/object-level `var`s, from SemanticDB: non-local VAR symbols (setters `x_=` excluded). */
  private def memberVars(index: SemanticIndex): Int =
    index.symbols.valuesIterator.count(si =>
      !si.symbol.startsWith("local") && !si.symbol.endsWith("_=().") &&
        si.kind != SymbolInformation.Kind.PARAMETER &&
        (si.properties & SymbolInformation.Property.VAR.value) != 0
    )

  private def isAbstract(info: SymbolInformation): Boolean =
    info.kind == SymbolInformation.Kind.TRAIT || info.kind == SymbolInformation.Kind.INTERFACE ||
      (info.kind == SymbolInformation.Kind.CLASS &&
        (info.properties & SymbolInformation.Property.ABSTRACT.value) != 0)

  private def exempt(s: SymbolStructure): Boolean = fanOutExempt.exists(s.symbol.contains)

  private def fromCompositionRoot(sym: String): Boolean = compositionRoots.exists(sym.startsWith)

  def snapshot(root: Path): MetricsSnapshot =
    val full = SemanticIndex.fromProject(root.toString)
    // main sources only: test code must not feed Ca/Ce/layer/cohesion/distance or the var count;
    // orphans of moved sources would count their symbols twice
    val index = SemanticIndex(full.documents.filter(d => isMainDoc(d) && hasSource(root)(d)))
    val analyzer = Analyzer(AnalysisContext(index))
    val st: StructureResult = analyzer.structure.structure()
    val prod = productModules.toSet
    val syms = st.symbols.filter(s => prod(s.module))
    val moduleOf = syms.map(s => s.symbol -> s.module).toMap
    val deps = st.dependencies.filter(d => moduleOf.contains(d.from) && moduleOf.contains(d.to))
    val nonExempt = syms.filterNot(exempt)

    val modEdges = st.moduleEdges.filter(e => prod(e.from) && prod(e.to) && e.from != e.to)
    val forbidden = modEdges.flatMap { e =>
      if allowed.getOrElse(e.from, Set.empty)(e.to) then None
      else
        val exemptRefs = deps
          .filter(d =>
            moduleOf(d.from) == e.from && moduleOf(d.to) == e.to && fromCompositionRoot(d.from)
          )
          .map(_.weight)
          .sum
        Option.when(e.weight - exemptRefs > 0)(e -> (e.weight - exemptRefs))
    }

    val cohesion = productModules.map { m =>
      // Outgoing edges only: being depended on is not a cohesion defect, so incoming references
      // must not count against a module (a leaf like `core` would otherwise score near zero).
      // References along an allowed module edge (e.g. mcp -> wire) are the intended layering, not
      // a cohesion defect: only intra-module and disallowed outgoing references are counted
      // (approved by user 2026-11-28; replaces the per-module wire exemption).
      val ok = allowed.getOrElse(m, Set.empty[String])
      val outgoing = deps
        .filter(d => moduleOf(d.from) == m && !ok(moduleOf(d.to)))
        .map(_.weight)
        .sum
      val intra = deps.filter(d => moduleOf(d.from) == m && moduleOf(d.to) == m).map(_.weight).sum
      m -> (if outgoing == 0 then 0.0 else intra.toDouble / outgoing)
    }.toMap

    val distance = productModules.flatMap { m =>
      // objects (incl. companions) are not types for abstractness: a companion holding helpers
      // would otherwise read as a new concrete type (approved by user 2026-11-29)
      val types = syms.filter(s => s.module == m && !index.info(s.symbol).exists(isObject))
      st.modules.find(_.module == m).filter(_ => types.nonEmpty).map { ms =>
        val a = types.count(t => index.info(t.symbol).exists(isAbstract)).toDouble / types.size
        m -> math.abs(a + ms.instability - 1.0)
      }
    }.toMap

    val top10Custom = syms
      .sortBy(s => -s.combined.centrality)
      .take(10)
      .filterNot(s => s.module == "domain" || s.module == "core" || s.symbol.contains("/wire/api/"))
      .map(_.symbol)

    val files = mainFiles(root)
    val lines = files.flatMap((_, ls) => code(ls))

    val dupGroups =
      val minSize = PositiveInt.from(40, "minSize").fold(sys.error, identity)
      analyzer.structure
        .analyzeDuplications(root, minSize, Some("/src/main/"))
        .groups
        .map(_.occurrences.map(o => (o.location.uri, o.location.range.start.line)).toSet)
        .filter(_.size >= 2)
        .distinct
    def moduleOfUri(uri: String): String = uri match
      case ModuleOfUri(m) => m
      case _              => uri

    MetricsSnapshot(
      maxFileLines = files.map(_._2.size).maxOption.getOrElse(0),
      filesOver400 = files.count(_._2.size > 400),
      forbiddenEdgeRefs = forbidden.map(_._2).sum,
      forbiddenEdges = forbidden.map((e, _) => s"${e.from}->${e.to}").sorted,
      moduleCycles = st.modules.count(m => prod(m.module) && m.inCycle),
      maxMainScc = syms.map(_.combined.sccSize).maxOption.getOrElse(0),
      maxLayer = syms.map(_.combined.layer).maxOption.getOrElse(0),
      maxEfferent = nonExempt.map(_.combined.efferent).maxOption.getOrElse(0),
      maxHub = nonExempt.map(s => s.combined.afferent * s.combined.efferent).maxOption.getOrElse(0),
      cohesion = cohesion,
      mainSequenceDistance = distance,
      customInTop10Centrality = top10Custom,
      jUses = count(JUse, lines),
      cloneGroups = dupGroups.size,
      crossModuleClones = dupGroups.count(g => g.map(l => moduleOfUri(l._1)).size > 1),
      mutableGlobals = count(MutRef, lines) + memberVars(index),
      throws = count(Throw, lines),
      nulls = count(Null, lines),
      tries = count(Try, lines)
    )

  private def scalar(
      name: String,
      dir: Direction,
      cur: Double,
      rat: Double,
      tolerance: Double = Epsilon
  ): Option[String] =
    val worse = dir match
      case Direction.LowerIsBetter  => cur > rat + tolerance
      case Direction.HigherIsBetter => cur < rat - tolerance
    Option.when(worse)(s"$name worsened: $cur vs ratchet $rat (${dir.toString})")

  private def perModule(
      name: String,
      dir: Direction,
      cur: Map[String, Double],
      rat: Map[String, Double],
      tolerance: Double = Epsilon
  ) =
    rat.toList.flatMap((m, r) =>
      cur.get(m).flatMap(c => scalar(s"$name[$m]", dir, c, r, tolerance))
    )

  /** How far a module's cohesion may drop below the ratchet before it is a violation. A service
    * split or a shared helper legitimately adds one cross-module edge (about 0.001 on `mcp`); a
    * drop larger than this is still a regression.
    */
  val CohesionTolerance: Double = 0.005

  /** Modules whose main-sequence distance is not ratcheted. `domain` (pure data model) and `wire`
    * (API contract: per-tool argument/result types) are concrete and stable by design: every new
    * result type lowers abstractness, and only do-nothing traits would move D (approved by user:
    * domain 2026-11-28, wire 2026-11-29).
    */
  val DistanceExempt: Set[String] = Set("domain", "wire")

  /** Violations = metrics worse than the ratchet (cohesion beyond [[CohesionTolerance]]);
    * improvements are never flagged.
    */
  def ratchetViolations(current: MetricsSnapshot, ratchet: MetricsSnapshot): List[String] =
    import Direction.*
    def low(name: String, c: Int, r: Int) = scalar(name, LowerIsBetter, c.toDouble, r.toDouble)
    val scalars = List(
      low("maxFileLines", current.maxFileLines, ratchet.maxFileLines),
      low("filesOver400", current.filesOver400, ratchet.filesOver400),
      low("forbiddenEdgeRefs", current.forbiddenEdgeRefs, ratchet.forbiddenEdgeRefs),
      low("moduleCycles", current.moduleCycles, ratchet.moduleCycles),
      low("maxMainScc", current.maxMainScc, ratchet.maxMainScc),
      low("maxLayer", current.maxLayer, ratchet.maxLayer),
      low("maxEfferent", current.maxEfferent, ratchet.maxEfferent),
      low("maxHub", current.maxHub, ratchet.maxHub),
      low("jUses", current.jUses, ratchet.jUses),
      low("cloneGroups", current.cloneGroups, ratchet.cloneGroups),
      low("crossModuleClones", current.crossModuleClones, ratchet.crossModuleClones),
      low("mutableGlobals", current.mutableGlobals, ratchet.mutableGlobals),
      low("throws", current.throws, ratchet.throws),
      low("nulls", current.nulls, ratchet.nulls),
      low("tries", current.tries, ratchet.tries)
    ).flatten
    val newEdges =
      current.forbiddenEdges.diff(ratchet.forbiddenEdges).map(e => s"new forbidden edge: $e")
    val newCustom =
      current.customInTop10Centrality
        .diff(ratchet.customInTop10Centrality)
        .map(s => s"new custom type in top-10 centrality: $s")
    scalars ++ newEdges ++ newCustom ++
      perModule(
        "cohesion",
        HigherIsBetter,
        current.cohesion,
        ratchet.cohesion,
        CohesionTolerance
      ) ++
      perModule(
        "mainSequenceDistance",
        LowerIsBetter,
        current.mainSequenceDistance,
        ratchet.mainSequenceDistance.removedAll(DistanceExempt)
      )

  /** `args(0)` = label: writes reports/refactor-metrics/<label>.json and prints violations vs
    * ratchet.json.
    */
  def main(args: Array[String]): Unit =
    val label = args.headOption.getOrElse("current")
    val dir = Paths.get("reports/refactor-metrics")
    val snap = snapshot(Paths.get("."))
    val _ = Files.createDirectories(dir)
    val _ = Files.writeString(
      dir.resolve(s"$label.json"),
      MetricsSnapshot.render(snap) + "\n",
      StandardCharsets.UTF_8
    )
    println(MetricsSnapshot.render(snap))
    val ratchetPath = dir.resolve("ratchet.json")
    if Files.exists(ratchetPath) then
      val v = ratchetViolations(snap, MetricsSnapshot.read(ratchetPath))
      println(
        if v.isEmpty then "ratchet: OK" else v.mkString("ratchet VIOLATIONS:\n  ", "\n  ", "")
      )
