package com.github.mercurievv.scalasemantic.analysis.source

import com.github.mercurievv.scalasemantic.analysis.AnalysisContext
import com.github.mercurievv.scalasemantic.analysis.Analyzer
import com.github.mercurievv.scalasemantic.model.InputTypes.*
import com.github.mercurievv.scalasemantic.model.ViewOptions
import com.github.mercurievv.scalasemantic.pc.PresentationCompilerBackend
import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex

import java.nio.file.Files
import java.nio.file.Paths

/** [[RangeRendering]] against this repo's own SemanticDB (dogfooding) plus the
  * presentation-compiler fallback for an on-disk file the index does not hold. Assertions pin line
  * 1 of a file (its `package` clause), which reformatting further down cannot move.
  */
class RangeRenderingSuite extends munit.FunSuite:

  private val root = Paths.get(".").nn
  private lazy val az = Analyzer(AnalysisContext(SemanticIndex.fromProject(".")))

  private val RangeSelectorUri =
    "analysis/src/main/scala/com/github/mercurievv/scalasemantic/analysis/source/RangeSelector.scala"
  private val PackageLine = "package com.github.mercurievv.scalasemantic.analysis.source"

  private def uriOf(s: String): DocumentUri = DocumentUri.from(s).fold(e => fail(e), identity)
  private def lines(start: Int, endExclusive: Int): SourceRange =
    SourceRange.from(start, 0, endExclusive, 0).fold(e => fail(e), identity)
  private def opts(format: SourceFormat, detail: SourceDetail = SourceDetail.Terse): ViewOptions =
    ViewOptions(
      format = format,
      annotationsOnly = false,
      symbols = false,
      stripDocs = false,
      detail = detail,
      sentinel = false
    )

  test("renders the requested range of an indexed file with its absolute gutter"):
    val rr = RangeRendering
      .render(az, root, uriOf(RangeSelectorUri), lines(0, 1), opts(SourceFormat.Annotated))
      .getOrElse(fail("no rendering"))
    assertEquals(rr.view.uri, RangeSelectorUri)
    assertEquals(rr.view.format, "annotated")
    assertEquals(rr.startLine, 0)
    assertEquals(rr.endLine, 1)
    assertEquals(rr.pcFallback, false)
    assertEquals(rr.view.source, s"    1  $PackageLine")
    assert(rr.view.legend.nonEmpty)

  test("compilable format drops the gutter"):
    val rr = RangeRendering
      .render(az, root, uriOf(RangeSelectorUri), lines(0, 1), opts(SourceFormat.Compilable))
      .getOrElse(fail("no rendering"))
    assertEquals(rr.view.format, "compilable")
    assertEquals(rr.view.source, PackageLine)

  test("a range past the end of the file is clamped to the file"):
    val uri = uriOf(RangeSelectorUri)
    val total = Files.readString(root.resolve(RangeSelectorUri)).nn.split("\n", -1).length
    def plain(end: Int) = RangeRendering
      .render(az, root, uri, lines(0, end), opts(SourceFormat.Plain))
      .getOrElse(fail("no rendering"))
    val past = plain(100000)
    assertEquals(past.endLine, total)
    assertEquals(past.view, plain(total).view)

  test("a missing file renders nothing"):
    assertEquals(
      RangeRendering
        .render(az, root, uriOf("no/such/File.scala"), lines(0, 1), opts(SourceFormat.Plain)),
      None
    )

  test("enriched rendering splices notes into the gutter-numbered lines"):
    val rr = RangeRendering
      .renderEnriched(
        az,
        root,
        uriOf(RangeSelectorUri),
        lines(0, 2),
        opts(SourceFormat.Annotated, SourceDetail.Full)
      )
      .getOrElse(fail("no rendering"))
    assertEquals(rr.view.format, "enriched")
    assertEquals(rr.pcFallback, false)
    assert(rr.view.source.startsWith(s"    1  $PackageLine"), rr.view.source)
    assert(rr.view.legend.contains("spliced"), rr.view.legend)

  private val WidgetUri = "Widget.scala"
  private val WidgetSource =
    """package demo
      |
      |class Widget:
      |  def area(w: Int): Int = w * 2
      |  val sizes = List(1, 2).map(_ * 2)
      |""".stripMargin

  test("unindexed file renders via PC with pcFallback = true"):
    val tmp = Files.createTempDirectory("ss-range-pc-fallback").nn
    val _ = Files.writeString(tmp.resolve(WidgetUri), WidgetSource)
    PresentationCompilerBackend.useCurrentJvm(workspace = Some(tmp)) { backend =>
      val pcAz = Analyzer(AnalysisContext(SemanticIndex(Vector.empty), Some(backend)))
      val rr = RangeRendering
        .render(pcAz, tmp, uriOf(WidgetUri), lines(0, 5), opts(SourceFormat.Compilable))
        .getOrElse(fail("no rendering"))
      assertEquals(rr.pcFallback, true)
      assert(rr.view.source.contains("def area(w: Int): Int"), rr.view.source)
      // the PC really annotated the file: `sizes` carries an inferred type and type args
      assert(rr.view.annotationCount > 0, rr.view.source)
      val enriched = RangeRendering
        .renderEnriched(pcAz, tmp, uriOf(WidgetUri), lines(0, 5), opts(SourceFormat.Annotated))
        .getOrElse(fail("no enriched rendering"))
      assertEquals(enriched.pcFallback, true)
    }

  test("an unindexed file without a PC backend renders nothing"):
    val tmp = Files.createTempDirectory("ss-range-no-pc").nn
    val _ = Files.writeString(tmp.resolve(WidgetUri), WidgetSource)
    val bare = Analyzer(AnalysisContext(SemanticIndex(Vector.empty)))
    assertEquals(
      RangeRendering.render(bare, tmp, uriOf(WidgetUri), lines(0, 5), opts(SourceFormat.Plain)),
      None
    )

  test("Digests: sha256 is lowercase hex, md5 is SemanticDB's uppercase hex"):
    val empty = Array.emptyByteArray
    assertEquals(
      Digests.sha256Hex(empty),
      "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    )
    assertEquals(Digests.md5Hex(empty), "D41D8CD98F00B204E9800998ECF8427E")

  test("SourceContext.offsetOf clamps a column past the line end"):
    assertEquals(SourceContext.offsetOf("ab\ncd", 1, 1), 4)
    assertEquals(SourceContext.offsetOf("ab\ncd", 0, 99), 2)

  test("SourceContext.linesAround clamps to the file"):
    assertEquals(SourceContext.linesAround(Vector("a", "b", "c"), 0, 1), List("a", "b"))
