package com.github.mercurievv.scalasemantic.analysis

import java.util.concurrent.atomic.AtomicInteger

class PcBackendPoolSuite extends munit.FunSuite:

  @SuppressWarnings(Array("org.wartremover.warts.Throw"))
  private final class Probe(closed: AtomicInteger, failure: Option[RuntimeException])
      extends AutoCloseable:
    def close(): Unit =
      val _ = closed.incrementAndGet()
      failure.foreach(e => throw e) // scalafix:ok DisableSyntax.throw

  test("closeAll closes every resource even when one fails, and returns the failures in order") {
    val closed = AtomicInteger(0)
    val first = RuntimeException("first")
    val second = RuntimeException("second")
    val failures = PcBackendPool.closeAll(
      List(
        Probe(closed, None),
        Probe(closed, Some(first)),
        Probe(closed, None),
        Probe(closed, Some(second))
      )
    )
    assertEquals(closed.get(), 4)
    assertEquals(failures, List(first, second))
  }

  test("closing a pool that never opened a backend is a no-op") {
    val pool = PcBackendPool(_ => None, java.nio.file.Paths.get(".").nn)
    pool.close()
    assertEquals(pool.backendFor("any.scala"), None)
  }
