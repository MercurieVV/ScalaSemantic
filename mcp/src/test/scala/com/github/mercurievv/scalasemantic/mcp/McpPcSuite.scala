package com.github.mercurievv.scalasemantic.mcp

import com.github.mercurievv.scalasemantic.mcp.tools.ToolRegistry
import com.github.mercurievv.scalasemantic.mcp.protocol.McpServer
import com.github.mercurievv.scalasemantic.analysis.AnalysisContext
import com.github.mercurievv.scalasemantic.analysis.Analyzer
import com.github.mercurievv.scalasemantic.mcp.TestJsonOps.*
import com.github.mercurievv.scalasemantic.pc.PresentationCompilerBackend
import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex
import io.circe.Json

/** Presentation-compiler-backed MCP tools, split out of `McpSuite`: each test here boots a real
  * Metals-style presentation compiler (`PresentationCompilerBackend.useCurrentJvm`), which is slow
  * enough that running it per-mutant under stryker4s (which reruns the whole filtered test class
  * against every mutant) hung/crashed the mutation run. `McpSuite` stays PC-free so
  * `--test-filter McpSuite` in scripts/run-stryker.sh only exercises cheap, fast tests.
  */
class McpPcSuite extends munit.FunSuite:

  override val munitTimeout: scala.concurrent.duration.Duration =
    scala.concurrent.duration.Duration("120s")

  private def req(
      method: String,
      params: Json,
      id: Json = TestJson.num(1)
  ): Json =
    TestJson.obj("jsonrpc" -> "2.0", "id" -> id, "method" -> method, "params" -> params)

  private def currentRuntimeClasspath: String =
    val fromProp = System
      .getProperty("java.class.path", "")
      .split(java.io.File.pathSeparator)
      .iterator
      .filter(_.nonEmpty)
    val fromLoaders = Iterator
      .unfold(Thread.currentThread.getContextClassLoader: ClassLoader)(loader =>
        Option(loader).map(current => current -> current.getParent)
      )
      .collect { case urls: java.net.URLClassLoader => urls.getURLs.toSeq }
      .flatten
      .flatMap(url => scala.util.Try(java.nio.file.Paths.get(url.toURI).toString).toOption)
    (fromProp ++ fromLoaders).toVector.distinct.mkString(java.io.File.pathSeparator)

  test("extract_method_plan renders the new signature and the replacing call") {
    // A buffer with a method body and locals; lives on disk so the PC can resolve its path.
    val root = java.nio.file.Files.createTempDirectory("mcp-extract").nn
    val file = root.resolve("Calc.scala").nn
    val source =
      """package demo
        |
        |object Calc:
        |  def run(n: Int): Int =
        |    val a: Int = n + 1
        |    val b: Int = a * 2
        |    val c: Int = b + a
        |    c
        |""".stripMargin
    java.nio.file.Files.writeString(file, source)

    PresentationCompilerBackend.useCurrentJvm(workspace = Some(root)) { backend =>
      val pcTools = ToolRegistry.all(
        Analyzer(AnalysisContext(new SemanticIndex(Vector.empty), Some(backend))),
        root
      )
      val resp = McpServer.handle(
        req(
          "tools/call",
          TestJson.obj(
            "name" -> "extract_method_plan",
            "arguments" -> TestJson.obj(
              "uri" -> "Calc.scala",
              "startLine" -> 5,
              "startCharacter" -> 0,
              "endLine" -> 7,
              "endCharacter" -> 0,
              "methodName" -> "compute",
              "source" -> source
            )
          )
        ),
        pcTools
      )
      val r = TestJson.read(resp.getOrElse(fail("no response"))("result")("content")(0)("text").str)
      assertEquals(r("signature").str, "def compute(a: Int): Int")
      assertEquals(r("call").str, "val c = compute(a)")
      assertEquals(r("enclosingMethod").str, "run")
    }
  }

  test("document_outline reads a never-compiled buffer and narrows it to one declaration") {
    val root = java.nio.file.Files.createTempDirectory("mcp-outline").nn
    val file = root.resolve("Shapes.scala").nn
    val source =
      """package demo
        |
        |class Circle:
        |  def area(r: Double): Double = r * r
        |  def name(): String = "circle"
        |
        |class Square:
        |  def area(s: Double): Double = s * s
        |""".stripMargin
    java.nio.file.Files.writeString(file, source)

    PresentationCompilerBackend.useCurrentJvm(workspace = Some(root)) { backend =>
      val pcTools = ToolRegistry.all(
        Analyzer(AnalysisContext(new SemanticIndex(Vector.empty), Some(backend))),
        root
      )
      def outline(args: Json): Json =
        val resp = McpServer.handle(
          req("tools/call", TestJson.obj("name" -> "document_outline", "arguments" -> args)),
          pcTools
        )
        TestJson.read(resp.getOrElse(fail("no response"))("result")("content")(0)("text").str)

      // Nothing is compiled and the disk index is empty, so without `source` the tool falls back
      // to the presentation compiler automatically (the file exists on disk) — it outlines, marked
      // pcFallback, instead of answering found:false.
      val fallback = outline(TestJson.obj("uri" -> "Shapes.scala"))
      assertEquals(fallback("pcFallback").bool, true, fallback.noSpaces)
      assertEquals(
        fallback("outline").arr.map(_("name").str).toList.sorted,
        List("Circle", "Square")
      )
      assert(!fallback.obj.contains("liveSource"), fallback.noSpaces)
      assert(!fallback.obj.contains("filtered"), fallback.noSpaces)

      val full = outline(TestJson.obj("uri" -> "Shapes.scala", "source" -> source))
      assertEquals(full("liveSource").bool, true)
      assert(!full.obj.contains("filtered"), full.noSpaces)
      assertEquals(
        full("outline").arr.map(_("name").str).toList.sorted,
        List("Circle", "Square")
      )

      val narrowed = outline(
        TestJson.obj("uri" -> "Shapes.scala", "source" -> source, "query" -> "name")
      )
      assertEquals(narrowed("filtered").bool, true)
      assertEquals(
        narrowed("outline").arr.map(_("name").str).toList,
        List("Circle"),
        "context, not the match"
      )
      assertEquals(
        narrowed("outline")(0)("children").arr.map(_("name").str).toList,
        List("name")
      )
    }
  }

  test("launcher smoke discovers module-aware classpath metadata for live buffers") {
    val root = java.nio.file.Files.createTempDirectory("mcp-launcher").nn
    val appDir = root.resolve("app").nn
    val srcDir = appDir.resolve("src/main/scala").nn
    val libSrcDir = root.resolve("lib-src/ext").nn
    val libClasses = root.resolve("lib-classes").nn
    val metaDir = root.resolve(".scala-semantic").nn
    java.nio.file.Files.createDirectories(srcDir)
    java.nio.file.Files.createDirectories(libSrcDir)
    java.nio.file.Files.createDirectories(libClasses)
    java.nio.file.Files.createDirectories(metaDir)

    val external = libSrcDir.resolve("External.java").nn
    java.nio.file.Files.writeString(
      external,
      """|package ext;
         |public final class External {
         |  public static String name() { return "ok"; }
         |}
         |""".stripMargin
    )
    @SuppressWarnings(Array("org.wartremover.warts.Null"))
    def compileExternal(): Unit =
      val javac = javax.tools.ToolProvider.getSystemJavaCompiler
      assert(
        javac != null,
        "launcher smoke requires a JDK with javac"
      ) // scalafix:ok DisableSyntax.null
      assertEquals(
        // in/out/err null means "use System.in/out/err" per javax.tools.JavaCompiler#run's contract.
        javac.run(
          null,
          null,
          null,
          "-d",
          libClasses.toString,
          external.toString
        ), // scalafix:ok DisableSyntax.null
        0
      )

    compileExternal()

    val uri = "app/src/main/scala/Widget.scala"
    val moduleClasspath =
      (libClasses.toString +: currentRuntimeClasspath
        .split(java.io.File.pathSeparator)
        .iterator
        .filter(_.nonEmpty)
        .toVector).distinct
    val source =
      """|package demo
         |
         |import ext.External
         |
         |class Widget:
         |  def value = External.name()
         |""".stripMargin
    java.nio.file.Files.writeString(root.resolve(uri), source)
    val cpFile = metaDir.resolve("classpath-sbt.json").nn
    java.nio.file.Files.writeString(
      cpFile,
      TestJson.write(
        TestJson.obj(
          "schemaVersion" -> 1,
          "buildTool" -> "sbt",
          "modules" -> TestJson.arr(
            TestJson.obj(
              "id" -> "app",
              "baseDir" -> "app",
              "configuration" -> "Compile",
              "classpath" -> TestJson.arrOf(moduleClasspath.map(TestJson.str(_)))
            )
          )
        )
      )
    )

    val fakeBin = root.resolve("fake-bin").nn
    java.nio.file.Files.createDirectories(fakeBin)
    val fakeJava = fakeBin.resolve("java").nn
    java.nio.file.Files.writeString(
      fakeJava,
      s"""|#!/usr/bin/env sh
            |set -eu
            |[ "$$1" = "-jar" ] && shift 2
            |exec "${sys.props(
           "java.home"
         )}/bin/java" -cp "$$SCALASEMANTIC_TEST_CP" com.github.mercurievv.scalasemantic.mcpServer "$$@"
            |""".stripMargin
    )
    val _ = fakeJava.toFile.setExecutable(true)
    val cache = root.resolve("cache").nn
    val jarCache = cache.resolve("scalasemantic-mcp").nn
    java.nio.file.Files.createDirectories(jarCache)
    java.nio.file.Files.writeString(jarCache.resolve("scalasemantic-mcp-local.jar"), "")

    val script = java.nio.file.Paths.get("scripts/scalasemantic-mcp.sh").toAbsolutePath.nn
    val logFile = root.resolve("mcp.log").nn
    val builder =
      ProcessBuilder("sh", script.toString, "serve", root.toString, "--log")
        .directory(java.io.File("."))
        .redirectError(ProcessBuilder.Redirect.PIPE)
        .redirectOutput(ProcessBuilder.Redirect.PIPE)
    val processEnv = builder.environment()
    processEnv.put(
      "PATH",
      fakeBin.toString + java.io.File.pathSeparator + processEnv.getOrDefault("PATH", "")
    )
    processEnv.put("SCALASEMANTIC_TEST_CP", currentRuntimeClasspath)
    processEnv.put("SCALASEMANTIC_LOG_FILE", logFile.toString)
    processEnv.put("SCALASEMANTIC_VERSION", "local")
    // ADR-0004 moved the jar from a cache directory to installed data under SCALASEMANTIC_HOME.
    processEnv.put("SCALASEMANTIC_HOME", jarCache.toString)
    val process = builder.start()

    val initializeReq = TestJson.obj(
      "jsonrpc" -> "2.0",
      "id" -> TestJson.num(1),
      "method" -> "initialize",
      "params" -> TestJson.obj("protocolVersion" -> "2025-06-18")
    )
    val initializedNotification = TestJson.obj(
      "jsonrpc" -> "2.0",
      "method" -> "notifications/initialized",
      "params" -> TestJson.obj()
    )
    val toolsCallReq = req(
      "tools/call",
      TestJson.obj(
        "name" -> "type_at_position",
        "arguments" -> TestJson.obj(
          "uri" -> uri,
          "line" -> 5,
          "character" -> 24,
          "source" -> source
        )
      ),
      id = TestJson.num(2)
    )

    val os = process.getOutputStream.nn
    os.write(
      (TestJson.write(initializeReq) + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8)
    )
    os.write(
      (TestJson.write(initializedNotification) + "\n")
        .getBytes(java.nio.charset.StandardCharsets.UTF_8)
    )
    os.write(
      (TestJson.write(toolsCallReq) + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8)
    )
    os.close()

    val finished = process.waitFor(90, java.util.concurrent.TimeUnit.SECONDS)
    if !finished then process.destroyForcibly()
    val stdout =
      String(process.getInputStream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
    val stderr =
      String(process.getErrorStream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
    val log =
      if java.nio.file.Files.exists(logFile) then java.nio.file.Files.readString(logFile) else ""
    assert(finished, stderr)
    assertEquals(process.exitValue(), 0, stderr)

    val lines = stdout.linesIterator.filter(_.nonEmpty).toList
    val initResp = TestJson.read(lines.headOption.getOrElse(""))
    assert(initResp.obj.contains("result"), s"Invalid init response: $initResp")

    val callResp = TestJson.read(lines.lift(1).getOrElse(""))
    val body = TestJson.read(callResp("result")("content")(0)("text").str)
    assert(
      body.obj.contains("type"),
      s"stdout=$stdout\nstderr=$stderr\nlog=$log\nbody=${body.noSpaces}"
    )
    assertEquals(body("name").str, "name")
    assert(body("symbol").str.startsWith("ext/External#name"), body.noSpaces)
  }

  test("launcher smoke switches workspace root statefully") {
    val temp = java.nio.file.Files.createTempDirectory("mcp-root-switch").nn
    val rootA = temp.resolve("root-a").nn
    val rootB = temp.resolve("root-b").nn
    java.nio.file.Files.createDirectories(rootA)
    java.nio.file.Files.createDirectories(rootB)

    def findSemanticdb(name: String, marker: String): java.nio.file.Path =
      scala.util.Using.resource(java.nio.file.Files.walk(java.nio.file.Paths.get("out"))) {
        stream =>
          stream
            .filter(p => java.nio.file.Files.isRegularFile(p))
            .filter(p => p.getFileName.toString == name)
            .filter(p => p.toString.contains(marker))
            .findFirst()
            .orElseThrow(() => AssertionError(s"missing semanticdb fixture: $marker/$name"))
            .nn
      }

    def copySemanticdb(from: java.nio.file.Path, root: java.nio.file.Path): Unit =
      val rel = from.subpath(from.getNameCount - 8, from.getNameCount).nn
      val dest = root.resolve("META-INF/semanticdb").resolve(rel).nn
      java.nio.file.Files.createDirectories(dest.getParent)
      val _ =
        java.nio.file.Files.copy(from, dest, java.nio.file.StandardCopyOption.REPLACE_EXISTING)

    copySemanticdb(
      findSemanticdb("DuplicationAnalyzer.scala.semanticdb", "analysis/compile"),
      rootA
    )
    copySemanticdb(findSemanticdb("ServerState.scala.semanticdb", "mcp/compile"), rootB)

    val fakeBin = temp.resolve("fake-bin").nn
    java.nio.file.Files.createDirectories(fakeBin)
    val fakeJava = fakeBin.resolve("java").nn
    java.nio.file.Files.writeString(
      fakeJava,
      s"""|#!/usr/bin/env sh
            |set -eu
            |[ "$$1" = "-jar" ] && shift 2
            |exec "${sys.props(
           "java.home"
         )}/bin/java" -cp "$$SCALASEMANTIC_TEST_CP" com.github.mercurievv.scalasemantic.mcpServer "$$@"
            |""".stripMargin
    )
    val _ = fakeJava.toFile.setExecutable(true)
    val cache = temp.resolve("cache").nn
    val jarCache = cache.resolve("scalasemantic-mcp").nn
    java.nio.file.Files.createDirectories(jarCache)
    java.nio.file.Files.writeString(jarCache.resolve("scalasemantic-mcp-local.jar"), "")

    val script = java.nio.file.Paths.get("scripts/scalasemantic-mcp.sh").toAbsolutePath.nn
    val builder =
      ProcessBuilder("sh", script.toString, "serve", rootA.toString)
        .directory(java.io.File("."))
        .redirectError(ProcessBuilder.Redirect.PIPE)
        .redirectOutput(ProcessBuilder.Redirect.PIPE)
    val processEnv = builder.environment()
    processEnv.put(
      "PATH",
      fakeBin.toString + java.io.File.pathSeparator + processEnv.getOrDefault("PATH", "")
    )
    processEnv.put("SCALASEMANTIC_TEST_CP", currentRuntimeClasspath)
    processEnv.put("SCALASEMANTIC_VERSION", "local")
    // ADR-0004 moved the jar from a cache directory to installed data under SCALASEMANTIC_HOME.
    processEnv.put("SCALASEMANTIC_HOME", jarCache.toString)
    val process = builder.start()

    val requests = List(
      TestJson.obj(
        "jsonrpc" -> "2.0",
        "id" -> TestJson.num(1),
        "method" -> "initialize",
        "params" -> TestJson.obj("protocolVersion" -> "2025-06-18")
      ),
      req(
        "tools/call",
        TestJson.obj(
          "name" -> "find_symbol",
          "arguments" -> TestJson.obj("query" -> "DuplicationAnalyzer", "exact" -> true)
        ),
        id = TestJson.num(2)
      ),
      req(
        "tools/call",
        TestJson.obj(
          "name" -> "set_workspace_root",
          "arguments" -> TestJson.obj("path" -> rootB.toString)
        ),
        id = TestJson.num(3)
      ),
      req(
        "tools/call",
        TestJson.obj(
          "name" -> "find_symbol",
          "arguments" -> TestJson.obj("query" -> "ServerState", "exact" -> true)
        ),
        id = TestJson.num(4)
      ),
      req(
        "tools/call",
        TestJson.obj(
          "name" -> "find_symbol",
          "arguments" -> TestJson.obj("query" -> "DuplicationAnalyzer", "exact" -> true)
        ),
        id = TestJson.num(5)
      ),
      req(
        "tools/call",
        TestJson.obj("name" -> "get_workspace_root", "arguments" -> TestJson.obj()),
        id = TestJson.num(6)
      )
    )

    val os = process.getOutputStream.nn
    requests.foreach(r =>
      os.write((TestJson.write(r) + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8))
    )
    os.close()

    val finished = process.waitFor(90, java.util.concurrent.TimeUnit.SECONDS)
    if !finished then process.destroyForcibly()
    val stdout =
      String(process.getInputStream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
    val stderr =
      String(process.getErrorStream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
    assert(finished, stderr)
    assertEquals(process.exitValue(), 0, stderr)

    val lines = stdout.linesIterator.filter(_.nonEmpty).map(TestJson.read(_)).toVector
    assertEquals(lines.size, requests.size, s"stdout=$stdout\nstderr=$stderr")
    def body(index: Int): Json =
      TestJson.read(lines(index)("result")("content")(0)("text").str)

    val rootAFind = body(1)
    assert(
      rootAFind("symbols").arr.exists(_("symbol").str.endsWith("/DuplicationAnalyzer.")),
      rootAFind.noSpaces
    )
    val setRoot = body(2)
    assertEquals(setRoot("root").str, rootB.toString)
    assertEquals(setRoot("cached").bool, false)
    val rootBFind = body(3)
    assert(
      rootBFind("symbols").arr.exists(_("symbol").str.endsWith("/ServerState.")),
      rootBFind.noSpaces
    )
    val staleFind = body(4)
    assertEquals(staleFind("count").num, 0.0)
    val currentRoot = body(5)
    assertEquals(currentRoot("root").str, rootB.toString)
  }

  test("launcher smoke with missing/empty classpath falls back to index-only (PC disabled)") {
    val root = java.nio.file.Files.createTempDirectory("mcp-launcher-empty").nn
    val appDir = root.resolve("app").nn
    val srcDir = appDir.resolve("src/main/scala").nn
    java.nio.file.Files.createDirectories(srcDir)

    val uri = "app/src/main/scala/Widget.scala"
    val source =
      """|package demo
         |
         |import ext.External
         |
         |class Widget:
         |  def value = External.name()
         |""".stripMargin
    java.nio.file.Files.writeString(root.resolve(uri), source)

    val cpFile = root.resolve("nonexistent-classpath.json").nn

    val fakeBin = root.resolve("fake-bin").nn
    java.nio.file.Files.createDirectories(fakeBin)
    val fakeJava = fakeBin.resolve("java").nn
    java.nio.file.Files.writeString(
      fakeJava,
      s"""|#!/usr/bin/env sh
            |set -eu
            |[ "$$1" = "-jar" ] && shift 2
            |exec "${sys.props(
           "java.home"
         )}/bin/java" -cp "$$SCALASEMANTIC_TEST_CP" com.github.mercurievv.scalasemantic.mcpServer "$$@"
            |""".stripMargin
    )
    val _ = fakeJava.toFile.setExecutable(true)
    val cache = root.resolve("cache").nn
    val jarCache = cache.resolve("scalasemantic-mcp").nn
    java.nio.file.Files.createDirectories(jarCache)
    java.nio.file.Files.writeString(jarCache.resolve("scalasemantic-mcp-local.jar"), "")

    val script = java.nio.file.Paths.get("scripts/scalasemantic-mcp.sh").toAbsolutePath.nn
    val logFile = root.resolve("mcp.log").nn
    val builder =
      ProcessBuilder("sh", script.toString, "serve", root.toString, cpFile.toString, "--log")
        .directory(java.io.File("."))
        .redirectError(ProcessBuilder.Redirect.PIPE)
        .redirectOutput(ProcessBuilder.Redirect.PIPE)
    val processEnv = builder.environment()
    processEnv.put(
      "PATH",
      fakeBin.toString + java.io.File.pathSeparator + processEnv.getOrDefault("PATH", "")
    )
    processEnv.put("SCALASEMANTIC_TEST_CP", currentRuntimeClasspath)
    processEnv.put("SCALASEMANTIC_LOG_FILE", logFile.toString)
    processEnv.put("SCALASEMANTIC_VERSION", "local")
    // ADR-0004 moved the jar from a cache directory to installed data under SCALASEMANTIC_HOME.
    processEnv.put("SCALASEMANTIC_HOME", jarCache.toString)
    val process = builder.start()

    val initializeReq = TestJson.obj(
      "jsonrpc" -> "2.0",
      "id" -> TestJson.num(1),
      "method" -> "initialize",
      "params" -> TestJson.obj("protocolVersion" -> "2025-06-18")
    )
    val initializedNotification = TestJson.obj(
      "jsonrpc" -> "2.0",
      "method" -> "notifications/initialized",
      "params" -> TestJson.obj()
    )
    val toolsCallReq = req(
      "tools/call",
      TestJson.obj(
        "name" -> "type_at_position",
        "arguments" -> TestJson.obj(
          "uri" -> uri,
          "line" -> 5,
          "character" -> 24,
          "source" -> source
        )
      ),
      id = TestJson.num(2)
    )

    val os = process.getOutputStream.nn
    os.write(
      (TestJson.write(initializeReq) + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8)
    )
    os.write(
      (TestJson.write(initializedNotification) + "\n")
        .getBytes(java.nio.charset.StandardCharsets.UTF_8)
    )
    os.write(
      (TestJson.write(toolsCallReq) + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8)
    )
    os.close()

    val finished = process.waitFor(90, java.util.concurrent.TimeUnit.SECONDS)
    if !finished then process.destroyForcibly()
    val stdout =
      String(process.getInputStream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
    val stderr =
      String(process.getErrorStream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
    assert(finished, stderr)
    assertEquals(process.exitValue(), 0, stderr)

    val lines = stdout.linesIterator.filter(_.nonEmpty).toList
    val initResp = TestJson.read(lines.headOption.getOrElse(""))
    assert(initResp.obj.contains("result"), s"Invalid init response: $initResp")

    val callResp = TestJson.read(lines.lift(1).getOrElse(""))
    val body = TestJson.read(callResp("result")("content")(0)("text").str)
    assertEquals(body("found").bool, false)
  }

  test(
    "PC-backed tools answer on an uncompiled buffer: type_at_position (PC-only) + method_signature (overlay)"
  ) {
    // A buffer NOT in the disk index, whose tail does not typecheck. Lives on disk under a root so
    // the PC can resolve its path; the tools key the buffer by the root-relative uri.
    val root = java.nio.file.Files.createTempDirectory("mcp-pc").nn
    val file = root.resolve("Widget.scala").nn
    val source =
      """package demo
        |
        |class Widget:
        |  def area(w: Int): Int = w * 2
        |
        |val broken: Int = "oops"
        |""".stripMargin
    java.nio.file.Files.writeString(file, source)

    PresentationCompilerBackend.useCurrentJvm(workspace = Some(root)) { backend =>
      val pcTools = ToolRegistry.all(
        Analyzer(AnalysisContext(new SemanticIndex(Vector.empty), Some(backend))),
        root
      )
      def pcCall(tool: String, args: Json): Json =
        val resp =
          McpServer.handle(
            req("tools/call", TestJson.obj("name" -> tool, "arguments" -> args)),
            pcTools
          )
        TestJson.read(resp.getOrElse(fail("no response"))("result")("content")(0)("text").str)

      // type_at_position without `source`: the empty disk index has nothing for this file, so the
      // tool falls back to the presentation compiler automatically (the file exists on disk). The
      // PC best-effort-typechecks even the broken tail, and the answer is marked pcFallback.
      val cold = pcCall(
        "type_at_position",
        TestJson.obj("uri" -> "Widget.scala", "line" -> 3, "character" -> 6)
      )
      assertEquals(cold("name").str, "area")
      assertEquals(cold("type").str, "Int")
      assertEquals(cold("pcFallback").bool, true)
      // With `source`, the PC regenerates SemanticDB and the position resolves — despite the error.
      val live = pcCall(
        "type_at_position",
        TestJson.obj("uri" -> "Widget.scala", "line" -> 3, "character" -> 6, "source" -> source)
      )
      assertEquals(live("name").str, "area")
      assertEquals(live("type").str, "Int")

      // method_signature (overlay): resolve the buffer's symbol, then read its signature live.
      val area = "demo/Widget#area()."
      assertEquals(
        pcCall("method_signature", TestJson.obj("symbol" -> area)).obj.get("found"),
        Some(TestJson.bool(false))
      )
      val sig =
        pcCall(
          "method_signature",
          TestJson.obj("symbol" -> area, "uri" -> "Widget.scala", "source" -> source)
        )
      assertEquals(sig("signature").str, "def area(w: Int): Int")
    }
  }

  test("hole_context: ??? as a def result answers expected type, bindings and producers") {
    val root = java.nio.file.Files.createTempDirectory("mcp-hole").nn
    val file = root.resolve("Holes.scala").nn
    val source =
      """package demo
        |object Holes:
        |  val label: String = "x"
        |  def render(a: Int, s: String): String = ???
        |""".stripMargin
    java.nio.file.Files.writeString(file, source)
    PresentationCompilerBackend.useCurrentJvm(workspace = Some(root)) { backend =>
      val tools = ToolRegistry.all(
        Analyzer(AnalysisContext(new SemanticIndex(Vector.empty), Some(backend))),
        root
      )
      val line = 3; val character = source.linesIterator.toList(3).indexOf("???")
      val resp = McpServer.handle(
        req(
          "tools/call",
          TestJson.obj(
            "name" -> "hole_context",
            "arguments" -> TestJson.obj(
              "uri" -> "Holes.scala",
              "line" -> line,
              "character" -> character,
              "source" -> source
            )
          )
        ),
        tools
      )
      val text = resp.getOrElse(fail("no response"))("result")("content")(0)("text").str
      val json = TestJson.read(text)
      assertEquals(json("expected")("type").str, "String")
      assertEquals(json("expected")("confidence").str, "exact")
      assert(json("bindings").arr.exists(_("name").str == "s"), text)
      assert(json("bindings").arr.exists(_("name").str == "label"), text)
      assert(json.obj.keySet.contains("omitted"))
    }
  }

  test("hole_context: without source reads the disk file and marks pcFallback") {
    val root = java.nio.file.Files.createTempDirectory("mcp-hole-disk").nn
    val file = root.resolve("Holes.scala").nn
    val source =
      """package demo
        |object Holes:
        |  val label: String = "x"
        |  def render(a: Int, s: String): String = ???
        |""".stripMargin
    java.nio.file.Files.writeString(file, source)
    PresentationCompilerBackend.useCurrentJvm(workspace = Some(root)) { backend =>
      val tools = ToolRegistry.all(
        Analyzer(AnalysisContext(new SemanticIndex(Vector.empty), Some(backend))),
        root
      )
      val line = 3; val character = source.linesIterator.toList(3).indexOf("???")
      val resp = McpServer.handle(
        req(
          "tools/call",
          TestJson.obj(
            "name" -> "hole_context",
            "arguments" -> TestJson
              .obj("uri" -> "Holes.scala", "line" -> line, "character" -> character)
          )
        ),
        tools
      )
      val text = resp.getOrElse(fail("no response"))("result")("content")(0)("text").str
      val json = TestJson.read(text)
      assertEquals(json("pcFallback").bool, true, text)
      assertEquals(json("expected")("type").str, "String")
    }
  }

  test("hole_context: an INDEXED document read from disk is not marked pcFallback") {
    val root = java.nio.file.Files.createTempDirectory("mcp-hole-indexed").nn
    val file = root.resolve("Holes.scala").nn
    val source =
      """package demo
        |object Holes:
        |  val label: String = "x"
        |  def render(a: Int, s: String): String = ???
        |""".stripMargin
    java.nio.file.Files.writeString(file, source)
    PresentationCompilerBackend.useCurrentJvm(workspace = Some(root)) { backend =>
      // the same file, compiled into the index: the "no compiled SemanticDB entry" hint is false
      val index =
        backend.overlay(new SemanticIndex(Vector.empty), file.toUri, source, "Holes.scala")
      val tools = ToolRegistry.all(Analyzer(AnalysisContext(index, Some(backend))), root)
      val line = 3; val character = source.linesIterator.toList(3).indexOf("???")
      val resp = McpServer.handle(
        req(
          "tools/call",
          TestJson.obj(
            "name" -> "hole_context",
            "arguments" -> TestJson
              .obj("uri" -> "Holes.scala", "line" -> line, "character" -> character)
          )
        ),
        tools
      )
      val text = resp.getOrElse(fail("no response"))("result")("content")(0)("text").str
      val json = TestJson.read(text)
      assert(!json.obj.keySet.contains("pcFallback"), text)
      assertEquals(json("expected")("type").str, "String")
    }
  }

  test("hole_context: a position in a comment is found=false with a why") {
    val root = java.nio.file.Files.createTempDirectory("mcp-hole-comment").nn
    val file = root.resolve("Holes.scala").nn
    val source =
      """package demo
        |object Holes:
        |  // just a comment, no hole here
        |  val label: String = "x"
        |""".stripMargin
    java.nio.file.Files.writeString(file, source)
    PresentationCompilerBackend.useCurrentJvm(workspace = Some(root)) { backend =>
      val tools = ToolRegistry.all(
        Analyzer(AnalysisContext(new SemanticIndex(Vector.empty), Some(backend))),
        root
      )
      val line = 2; val character = source.linesIterator.toList(2).indexOf("comment")
      val resp = McpServer.handle(
        req(
          "tools/call",
          TestJson.obj(
            "name" -> "hole_context",
            "arguments" -> TestJson.obj(
              "uri" -> "Holes.scala",
              "line" -> line,
              "character" -> character,
              "source" -> source
            )
          )
        ),
        tools
      )
      val text = resp.getOrElse(fail("no response"))("result")("content")(0)("text").str
      val json = TestJson.read(text)
      assertEquals(json("found").bool, false, text)
      assert(json("why").str.nonEmpty, text)
    }
  }

  test("hole_context: a position past the end of the file is found=false, not an exception") {
    val root = java.nio.file.Files.createTempDirectory("mcp-hole-oob").nn
    val file = root.resolve("Holes.scala").nn
    val source =
      """package demo
        |object Holes:
        |  val label: String = "x"
        |""".stripMargin
    java.nio.file.Files.writeString(file, source)
    PresentationCompilerBackend.useCurrentJvm(workspace = Some(root)) { backend =>
      val tools = ToolRegistry.all(
        Analyzer(AnalysisContext(new SemanticIndex(Vector.empty), Some(backend))),
        root
      )
      val resp = McpServer.handle(
        req(
          "tools/call",
          TestJson.obj(
            "name" -> "hole_context",
            "arguments" -> TestJson.obj(
              "uri" -> "Holes.scala",
              "line" -> 9999,
              "character" -> 0,
              "source" -> source
            )
          )
        ),
        tools
      )
      val text = resp.getOrElse(fail("no response"))("result")("content")(0)("text").str
      val json = TestJson.read(text)
      assertEquals(json("found").bool, false, text)
      assert(json("why").str.nonEmpty, text)
    }
  }

  test("hole_context: without a classpath the tool returns the no-classpath error") {
    val root = java.nio.file.Files.createTempDirectory("mcp-hole-nocp").nn
    val tools = ToolRegistry.all(Analyzer(AnalysisContext(new SemanticIndex(Vector.empty))), root)
    val resp = McpServer.handle(
      req(
        "tools/call",
        TestJson.obj(
          "name" -> "hole_context",
          "arguments" -> TestJson
            .obj("uri" -> "X.scala", "line" -> 0, "character" -> 0, "source" -> "object X")
        )
      ),
      tools
    )
    val text = resp.getOrElse(fail("no response"))("result")("content")(0)("text").str
    assert(text.toLowerCase.contains("classpath"), text)
  }

  test(
    "resolve_references: an unresolved name in range is reported, a resolved one carries origin"
  ) {
    val root = java.nio.file.Files.createTempDirectory("mcp-refs").nn
    val file = root.resolve("Refs.scala").nn
    val source =
      """package demo
        |object Refs:
        |  val label: String = "x"
        |  def bad: String = label.trimm
        |""".stripMargin
    java.nio.file.Files.writeString(file, source)
    PresentationCompilerBackend.useCurrentJvm(workspace = Some(root)) { backend =>
      val tools = ToolRegistry.all(
        Analyzer(AnalysisContext(new SemanticIndex(Vector.empty), Some(backend))),
        root
      )
      val resp = McpServer.handle(
        req(
          "tools/call",
          TestJson.obj(
            "name" -> "resolve_references",
            "arguments" -> TestJson.obj(
              "files" -> TestJson.arr(
                TestJson.obj(
                  "uri" -> "Refs.scala",
                  "ranges" -> TestJson.arr(TestJson.arr(TestJson.num(3), TestJson.num(4))),
                  "source" -> source
                )
              )
            )
          )
        ),
        tools
      )
      val json =
        TestJson.read(resp.getOrElse(fail("no response"))("result")("content")(0)("text").str)
      val refs = json("files")(0)("references").arr.toList
      assert(refs.exists(r => r("name").str == "trimm" && !r("resolved").bool), refs.toString)
      assert(refs.exists(r => r("name").str == "label" && r("resolved").bool), refs.toString)
      assert(
        !refs.exists(r => r("name").str == "String" && r("line").num == 2),
        "out-of-range row leaked"
      )
    }
  }

  test("resolve_references: the envelope carries `role` and a classpath `origin`") {
    // `role` and `origin` are the two fields the harness's policy matcher reads, and `classpath`
    // is the origin value no other test pins: `circe` is on the PC classpath and in neither the
    // scala/java namespaces nor this (empty) index.
    val root = java.nio.file.Files.createTempDirectory("mcp-refs-origin").nn
    val file = root.resolve("Origin.scala").nn
    val source =
      """package demo
        |object Origin:
        |  val v: io.circe.Json = io.circe.Json.Null
        |""".stripMargin
    java.nio.file.Files.writeString(file, source)
    PresentationCompilerBackend.useCurrentJvm(workspace = Some(root)) { backend =>
      val tools = ToolRegistry.all(
        Analyzer(AnalysisContext(new SemanticIndex(Vector.empty), Some(backend))),
        root
      )
      val resp = McpServer.handle(
        req(
          "tools/call",
          TestJson.obj(
            "name" -> "resolve_references",
            "arguments" -> TestJson.obj(
              "files" -> TestJson.arr(
                TestJson.obj(
                  "uri" -> "Origin.scala",
                  "ranges" -> TestJson.arr(TestJson.arr(TestJson.num(2), TestJson.num(3))),
                  "source" -> source
                )
              )
            )
          )
        ),
        tools
      )
      val json =
        TestJson.read(resp.getOrElse(fail("no response"))("result")("content")(0)("text").str)
      val refs = json("files")(0)("references").arr.toList
      val value = refs.find(_("name").str == "Json").getOrElse(fail(refs.toString))
      assertEquals(value("origin").str, "classpath", refs.toString)
      assertEquals(value("role").str, "use", refs.toString)
      val v = refs.find(r => r("name").str == "v").getOrElse(fail(refs.toString))
      assertEquals(v("role").str, "definition", refs.toString)
      assert(refs.forall(r => !r("resolved").bool || r("symbol").str.nonEmpty), refs.toString)
    }
  }

  test("resolve_references: several files in one call") {
    val root = java.nio.file.Files.createTempDirectory("mcp-refs-batch").nn
    val file1 = root.resolve("Refs1.scala").nn
    val file2 = root.resolve("Refs2.scala").nn
    val source1 =
      """package demo
        |object Refs1:
        |  val label: String = "x"
        |  def bad: String = label.trimm
        |""".stripMargin
    val source2 =
      """package demo
        |object Refs2:
        |  val other: String = "y"
        |  def ok: String = other.trim
        |""".stripMargin
    java.nio.file.Files.writeString(file1, source1)
    java.nio.file.Files.writeString(file2, source2)
    PresentationCompilerBackend.useCurrentJvm(workspace = Some(root)) { backend =>
      val tools = ToolRegistry.all(
        Analyzer(AnalysisContext(new SemanticIndex(Vector.empty), Some(backend))),
        root
      )
      val resp = McpServer.handle(
        req(
          "tools/call",
          TestJson.obj(
            "name" -> "resolve_references",
            "arguments" -> TestJson.obj(
              "files" -> TestJson.arr(
                TestJson.obj(
                  "uri" -> "Refs1.scala",
                  "ranges" -> TestJson.arr(TestJson.arr(TestJson.num(3), TestJson.num(4))),
                  "source" -> source1
                ),
                TestJson.obj(
                  "uri" -> "Refs2.scala",
                  "ranges" -> TestJson.arr(TestJson.arr(TestJson.num(3), TestJson.num(4))),
                  "source" -> source2
                )
              )
            )
          )
        ),
        tools
      )
      val json =
        TestJson.read(resp.getOrElse(fail("no response"))("result")("content")(0)("text").str)
      val files = json("files").arr.toList
      assertEquals(files.size, 2)
      val byUri = files.map(f => f("uri").str -> f).toMap
      val refs1 = byUri("Refs1.scala")("references").arr.toList
      val refs2 = byUri("Refs2.scala")("references").arr.toList
      assert(refs1.exists(r => r("name").str == "trimm" && !r("resolved").bool), refs1.toString)
      assert(refs2.exists(r => r("name").str == "trim" && r("resolved").bool), refs2.toString)
    }
  }

  test("resolve_references: without `source` the disk file is read and pcFallback is set") {
    val root = java.nio.file.Files.createTempDirectory("mcp-refs-disk").nn
    val file = root.resolve("Refs.scala").nn
    val source =
      """package demo
        |object Refs:
        |  val label: String = "x"
        |  def bad: String = label.trimm
        |""".stripMargin
    java.nio.file.Files.writeString(file, source)
    PresentationCompilerBackend.useCurrentJvm(workspace = Some(root)) { backend =>
      val tools = ToolRegistry.all(
        Analyzer(AnalysisContext(new SemanticIndex(Vector.empty), Some(backend))),
        root
      )
      val resp = McpServer.handle(
        req(
          "tools/call",
          TestJson.obj(
            "name" -> "resolve_references",
            "arguments" -> TestJson.obj(
              "files" -> TestJson.arr(
                TestJson.obj(
                  "uri" -> "Refs.scala",
                  "ranges" -> TestJson.arr(TestJson.arr(TestJson.num(3), TestJson.num(4)))
                )
              )
            )
          )
        ),
        tools
      )
      val json =
        TestJson.read(resp.getOrElse(fail("no response"))("result")("content")(0)("text").str)
      assert(json("files")(0)("pcFallback").bool, json.toString)
    }
  }

  test("resolve_references: without a classpath the tool returns the no-classpath error") {
    val root = java.nio.file.Files.createTempDirectory("mcp-refs-nocp").nn
    val tools = ToolRegistry.all(Analyzer(AnalysisContext(new SemanticIndex(Vector.empty))), root)
    val resp = McpServer.handle(
      req(
        "tools/call",
        TestJson.obj(
          "name" -> "resolve_references",
          "arguments" -> TestJson.obj(
            "files" -> TestJson.arr(
              TestJson.obj("uri" -> "X.scala", "ranges" -> TestJson.arr())
            )
          )
        )
      ),
      tools
    )
    val text = resp.getOrElse(fail("no response"))("result")("content")(0)("text").str
    assert(text.toLowerCase.contains("classpath"), text)
  }
