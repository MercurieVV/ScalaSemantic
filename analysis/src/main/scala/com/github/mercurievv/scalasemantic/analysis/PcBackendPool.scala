package com.github.mercurievv.scalasemantic.analysis

import com.github.mercurievv.scalasemantic.pc.PresentationCompilerBackend

import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import scala.jdk.CollectionConverters.*

/** One build module as the presentation compiler sees it: its id and its compile classpath. */
final case class PcModule(id: String, classpath: Seq[Path])

/** The presentation-compiler backends of a multi-module build, one per module: a backend is opened
  * on the first document of its module (each holds a compiler instance, so modules that are never
  * queried cost nothing) and all of them are closed together. `backendFor` is the `pcSelector` an
  * [[AnalysisContext]] routes documents through.
  *
  * @param moduleFor
  *   the module a document uri belongs to, if any
  * @param workspace
  *   the project root the backends resolve sources against
  */
@SuppressWarnings(Array("org.wartremover.warts.MutableDataStructures"))
final class PcBackendPool(
    moduleFor: String => Option[PcModule],
    workspace: Path,
    log: String => Unit = _ => ()
) extends AutoCloseable:

  private val backends = ConcurrentHashMap[String, PresentationCompilerBackend]()

  /** The backend of `docUri`'s module, opened on first use; `None` outside every module. */
  def backendFor(docUri: String): Option[PresentationCompilerBackend] =
    moduleFor(docUri).map { module =>
      backends.computeIfAbsent(
        module.id,
        _ =>
          log(
            s"PC backend opened for module '${module.id}' (${module.classpath.size} classpath entries)"
          )
          new PresentationCompilerBackend(
            module.classpath,
            workspace = Some(workspace),
            buildTargetId = PcBackendPool.buildTargetId(module.id)
          )
      )
    }

  /** Closes every opened backend, even when one of them fails to close (each failure is logged),
    * then forgets them all.
    */
  def close(): Unit =
    PcBackendPool
      .closeAll(backends.values().asScala.toList)
      .foreach(t => log(s"PC backend failed to close for $workspace: $t"))
    backends.clear()

object PcBackendPool:
  /** Closes each of `resources` independently; returns the failures, in order. */
  def closeAll(resources: List[AutoCloseable]): List[Throwable] =
    resources.flatMap(r => scala.util.Try(r.close()).failed.toOption)

  /** A build-target id that is safe for the presentation compiler (no path or URI characters). */
  def buildTargetId(moduleId: String): String =
    s"scala-semantic-pc-${moduleId.replaceAll("[^A-Za-z0-9_.-]", "_")}"
