package com.github.mercurievv.scalasemantic.architecture

import java.nio.file.Paths

/** Dogfood ratchet: no architecture metric may get worse than
  * `reports/refactor-metrics/ratchet.json`. A change that improves a metric regenerates the ratchet
  * (see `RefactorMetrics.main`).
  */
class ArchitectureSuite extends munit.FunSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(240, "s")

  private lazy val current = RefactorMetrics.snapshot(Paths.get("."))
  private lazy val ratchet =
    MetricsSnapshot.read(Paths.get("reports/refactor-metrics/ratchet.json"))

  test("no metric worse than ratchet"):
    assertEquals(RefactorMetrics.ratchetViolations(current, ratchet), Nil)

  test("ratchetViolations flags only worsening"):
    val b = ratchet
    assertEquals(RefactorMetrics.ratchetViolations(b, b), Nil)
    assertEquals(
      RefactorMetrics.ratchetViolations(b.copy(maxFileLines = b.maxFileLines - 1), b),
      Nil
    )
    assertEquals(
      RefactorMetrics.ratchetViolations(b.copy(maxFileLines = b.maxFileLines + 1), b).size,
      1
    )
    val worseCohesion = b.copy(cohesion = b.cohesion.view.mapValues(_ - 0.1).toMap)
    assertEquals(RefactorMetrics.ratchetViolations(worseCohesion, b).size, b.cohesion.size)
