package com.github.mercurievv.scalasemantic.mcp

import com.github.mercurievv.scalasemantic.mcp.protocol.McpServer
import com.github.mercurievv.scalasemantic.analysis.AnalysisContext
import com.github.mercurievv.scalasemantic.analysis.Analyzer
import com.github.mercurievv.scalasemantic.mcp.TestJsonOps.*
import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex
import io.circe.Json

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import scala.meta.internal.semanticdb as s

/** Three ways the server used to answer without being able to say its answer was unreliable:
  *
  *   - a recompile left every tool serving the previous index, indefinitely and silently, because
  *     the staleness check ran only inside `set_workspace_root` (#290);
  *   - a source file the build never compiled produced `count: 0`, identical to "does not exist"
  *     (#291);
  *   - a fatal throwable from one tool call unwound the stdio loop and killed the process, so the
  *     client saw only a closed transport (#292).
  */
// Throw: two tests deliberately raise a fatal error from a tool — that is the condition under test.
@SuppressWarnings(Array("org.wartremover.warts.Throw"))
class McpFreshnessSuite extends munit.FunSuite:

  // The structure graph over the whole repo takes 30-40s on a CI runner (munit default: 30s).
  override val munitTimeout: scala.concurrent.duration.Duration =
    scala.concurrent.duration.Duration(180, "s")

  private def doc(uri: String, name: String, symbol: String): s.TextDocument =
    s.TextDocument(
      uri = uri,
      symbols = Seq(
        s.SymbolInformation(
          symbol = symbol,
          kind = s.SymbolInformation.Kind.CLASS,
          displayName = name
        )
      )
    )

  private def writeSemanticdb(root: Path, name: String, docs: s.TextDocument*): Unit =
    val dir = root.resolve("META-INF").nn.resolve("semanticdb").nn
    Files.createDirectories(dir)
    val _ = Files.write(
      dir.resolve(s"$name.semanticdb").nn,
      s.TextDocuments(documents = docs.toSeq).toByteArray
    )

  private def writeSource(root: Path, rel: String): Unit =
    val p = root.resolve(rel).nn
    Option(p.getParent).foreach(Files.createDirectories(_))
    val _ = Files.write(p, "class X\n".getBytes("UTF-8"))

  /** Run `body` with the server's global state isolated and restored afterwards. */
  private def withServerState[A](root: Path)(body: AtomicInteger => A): A =
    val savedState = ServerState.state.get()
    val savedFactory = McpServer.stateFactory.get()
    val builds = AtomicInteger(0)
    try
      ServerState.stateCache.remove(root)
      McpServer.stateFactory.set { r =>
        val _ = builds.incrementAndGet()
        savedFactory(r)
      }
      val initial = McpServer.stateFactory.get()(root)
      ServerState.activateState(initial)
      val _ = ServerState.stateCache.put(root, initial)
      body(builds)
    finally
      ServerState.stateCache.remove(root)
      McpServer.stateFactory.set(savedFactory)
      ServerState.state.set(savedState)

  /** A tool that fails the way `scala.util.Try` never caught: fatally. */
  private val boom = Tool(
    "boom",
    "throws a fatal error",
    TestJson.obj("type" -> "object", "properties" -> TestJson.obj()),
    _ => throw new StackOverflowError("simulated deep recursion") // scalafix:ok DisableSyntax.throw
  )

  private def call(name: String, args: Json): Json =
    val req = TestJson.obj(
      "jsonrpc" -> "2.0",
      "id" -> 1,
      "method" -> "tools/call",
      "params" -> TestJson.obj("name" -> name, "arguments" -> args)
    )
    val resp = McpServer.handle(req, Nil).getOrElse(fail("no response"))
    TestJson.read(resp("result")("content")(0)("text").str)

  test("a recompile is picked up without any set_workspace_root or refresh_workspace call") {
    val root = Files.createTempDirectory("mcp-stale").nn
    writeSemanticdb(root, "Alpha.scala", doc("Alpha.scala", "Alpha", "demo/Alpha#"))

    withServerState(root) { builds =>
      assertEquals(call("find_symbol", TestJson.obj("query" -> "Beta"))("count").num, 0.0)

      // The "recompile": a new semanticdb file appears under the same root.
      writeSemanticdb(root, "Beta.scala", doc("Beta.scala", "Beta", "demo/Beta#"))

      val after = call("find_symbol", TestJson.obj("query" -> "Beta"))
      assertEquals(after("count").num, 1.0, "the freshly compiled symbol must be visible")
      assertEquals(after("symbols")(0)("symbol").str, "demo/Beta#")
      assertEquals(builds.get(), 2, "exactly one rebuild, triggered by the changed fingerprint")
    }
  }

  // Every service group is derived from the one AnalysisContext of the rebuilt analyzer, so none of
  // them may keep answering from the index captured before. Checked here: symbols (find_symbol,
  // find_usages), source (document_outline), implicits (resolve_implicits), callGraph (call_path),
  // plans (rename_plan) and structure (structure).
  test("every service group sees a symbol added after rebuild") {
    val root = Files.createTempDirectory("mcp-stale-groups").nn
    writeSemanticdb(root, "Alpha.scala", doc("Alpha.scala", "Alpha", "demo/Alpha#"))

    withServerState(root) { builds =>
      assertEquals(call("find_symbol", TestJson.obj("query" -> "Beta"))("count").num, 0.0)
      val runToHelper = TestJson.obj("from" -> "demo/Beta#run().", "to" -> "demo/Beta#helper().")
      assertEquals(call("call_path", runToHelper)("reachable").bool, false)
      val renameBeta = TestJson.obj("symbol" -> "demo/Beta#", "newName" -> "Gamma")
      val implicitsOfBeta = TestJson.obj("type" -> "demo/Beta#")
      assert(!call("resolve_implicits", implicitsOfBeta).toString.contains("demo/provided()."))
      assert(!call("structure", TestJson.obj()).toString.contains("demo/Beta#"))
      assertEquals(call("rename_plan", renameBeta)("editCount").num, 0.0)

      // Beta is a class (a structure node) and `provided` a given of it (an implicit producer).
      val betaClass = s.SymbolInformation(
        symbol = "demo/Beta#",
        kind = s.SymbolInformation.Kind.CLASS,
        displayName = "Beta",
        signature = s.ClassSignature()
      )
      val provided = s.SymbolInformation(
        symbol = "demo/provided().",
        kind = s.SymbolInformation.Kind.METHOD,
        properties = s.SymbolInformation.Property.IMPLICIT.value,
        displayName = "provided",
        signature = s.MethodSignature(returnType = s.TypeRef(s.Type.Empty, "demo/Beta#", Nil))
      )
      val beta = doc("Beta.scala", "Beta", "demo/Beta#").copy(
        symbols = Seq(betaClass, provided),
        occurrences = Seq(
          s.SymbolOccurrence(
            Some(s.Range(0, 6, 0, 10)),
            "demo/Beta#",
            s.SymbolOccurrence.Role.DEFINITION
          ),
          // Beta#run calls Beta#helper: a call-graph edge only the rebuilt index has.
          s.SymbolOccurrence(
            Some(s.Range(1, 6, 1, 9)),
            "demo/Beta#run().",
            s.SymbolOccurrence.Role.DEFINITION
          ),
          s.SymbolOccurrence(
            Some(s.Range(1, 12, 1, 18)),
            "demo/Beta#helper().",
            s.SymbolOccurrence.Role.REFERENCE
          ),
          s.SymbolOccurrence(
            Some(s.Range(2, 6, 2, 12)),
            "demo/Beta#helper().",
            s.SymbolOccurrence.Role.DEFINITION
          )
        )
      )
      writeSemanticdb(root, "Beta.scala", beta)

      val found = call("find_symbol", TestJson.obj("query" -> "Beta"))
      assertEquals(found("count").num, 1.0, "symbols: find_symbol")
      val usages = call("find_usages", TestJson.obj("symbol" -> "demo/Beta#"))
      assertEquals(usages("definitions").arr.size, 1, "symbols: find_usages")
      val outline = call("document_outline", TestJson.obj("uri" -> "Beta.scala"))
      assertEquals(outline("outline")(0)("name").str, "Beta", "source: document_outline")
      assertEquals(call("call_path", runToHelper)("reachable").bool, true, "callGraph: call_path")
      assert(
        call("resolve_implicits", implicitsOfBeta).toString.contains("demo/provided()."),
        "implicits: resolve_implicits"
      )
      assertEquals(call("rename_plan", renameBeta)("editCount").num, 1.0, "plans: rename_plan")
      assert(
        call("structure", TestJson.obj()).toString.contains("demo/Beta#"),
        "structure: structure"
      )
      assertEquals(builds.get(), 2, "one rebuild serves every group")
    }
  }

  test("an unchanged semanticdb tree is never rebuilt") {
    val root = Files.createTempDirectory("mcp-fresh").nn
    writeSemanticdb(root, "Alpha.scala", doc("Alpha.scala", "Alpha", "demo/Alpha#"))

    withServerState(root) { builds =>
      (1 to 3).foreach { _ =>
        val _ = call("find_symbol", TestJson.obj("query" -> "Alpha"))
      }
      assertEquals(builds.get(), 1, "the initial build only")
    }
  }

  test("an empty result over a partially indexed project says so") {
    val root = Files.createTempDirectory("mcp-coverage").nn
    writeSemanticdb(root, "Alpha.scala", doc("Alpha.scala", "Alpha", "demo/Alpha#"))
    writeSource(root, "Alpha.scala")
    writeSource(root, "Alpha.test.scala")

    withServerState(root) { _ =>
      val res = call("find_symbol", TestJson.obj("query" -> "Nothingness"))
      assertEquals(res("count").num, 0.0)
      val hint = res.obj.get("coverageHint").map(_.str).getOrElse("")
      assert(hint.contains("1 of 2"), hint)
      assert(hint.contains("--test"), hint)

      // A non-empty answer carries no hint — the point is to flag ambiguous zeros, not to nag.
      val found = call("find_symbol", TestJson.obj("query" -> "Alpha"))
      assertEquals(found("count").num, 1.0)
      assert(found.obj.get("coverageHint").isEmpty, found.noSpaces)

      val cov = call("get_workspace_root", TestJson.obj())("coverage")
      assertEquals(cov("sources").num, 2.0)
      assertEquals(cov("indexed").num, 1.0)
      assertEquals(cov("unindexed")(0).str, "Alpha.test.scala")
    }
  }

  test("a fully indexed project attaches no coverage hint to an empty result") {
    val root = Files.createTempDirectory("mcp-coverage-full").nn
    writeSemanticdb(root, "Alpha.scala", doc("Alpha.scala", "Alpha", "demo/Alpha#"))
    writeSource(root, "Alpha.scala")

    withServerState(root) { _ =>
      val res = call("find_symbol", TestJson.obj("query" -> "Nothingness"))
      assertEquals(res("count").num, 0.0)
      assert(res.obj.get("coverageHint").isEmpty, res.noSpaces)
    }
  }

  // StackOverflowError is fatal, so `scala.util.Try` never caught it: a deep graph walk killed the
  // whole server rather than the request.
  test("a fatal throwable from a tool becomes an isError response, not a dead server") {
    val savedState = ServerState.state.get()
    try
      ServerState.state.set(None)
      val req = TestJson.obj(
        "jsonrpc" -> "2.0",
        "id" -> 7,
        "method" -> "tools/call",
        "params" -> TestJson.obj("name" -> "boom", "arguments" -> TestJson.obj())
      )
      val resp = McpServer.handle(req, List(boom)).getOrElse(fail("no response"))
      assertEquals(resp("result")("isError").bool, true)
      assert(
        resp("result")("content")(0)("text").str.contains("simulated deep recursion"),
        resp.noSpaces
      )
    finally ServerState.state.set(savedState)
  }

  test("a request stream survives a fatal tool failure and keeps answering") {
    val savedState = ServerState.state.get()
    try
      ServerState.state.set(None)
      val in = Iterator(
        """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"boom","arguments":{}}}""",
        """{"jsonrpc":"2.0","id":2,"method":"ping","params":{}}"""
      )
      val out = McpServer.process(in, List(boom)).toList
      assertEquals(out.size, 2, "the loop must keep running after the fatal call")
      assertEquals(TestJson.read(out(1))("id").num, 2.0)
    finally ServerState.state.set(savedState)
  }

  // A surviving loop is not enough: a request that carries an `id` and gets no reply leaves the
  // client blocked forever, which it reports as a closed or dead transport — the symptom of #292
  // finding 3. The failure has to come back as an answer.
  test("a request whose dispatch throws is still answered, with its own id") {
    val savedState = ServerState.state.get()
    val savedFactory = McpServer.stateFactory.get()
    val root = Files.createTempDirectory("mcp-dispatch-boom").nn
    try
      writeSemanticdb(root, "Alpha.scala", doc("Alpha.scala", "Alpha", "demo/Alpha#"))
      val initial = savedFactory(root)
      ServerState.activateState(initial)
      val _ = ServerState.stateCache.put(root, initial)
      // Move the fingerprint so the next request rebuilds, then make that rebuild fail fatally.
      // This is the OOM-on-a-large-index path: it happens inside `ensureFresh`, before any tool
      // runs, so `runToolGuarded` never sees it.
      writeSemanticdb(root, "Beta.scala", doc("Beta.scala", "Beta", "demo/Beta#"))
      McpServer.stateFactory.set(_ =>
        throw new OutOfMemoryError("simulated index rebuild") // scalafix:ok DisableSyntax.throw
      )
      val in = Iterator(
        """{"jsonrpc":"2.0","id":11,"method":"tools/list","params":{}}""",
        """{"jsonrpc":"2.0","method":"notifications/initialized","params":{}}""",
        """not json at all"""
      )
      val out = McpServer.process(in, Nil).toList.map(TestJson.read(_))
      assertEquals(out.size, 1, "only the request with an id is answerable")
      assertEquals(out.head("id").num, 11.0)
      assertEquals(out.head("error")("code").num, -32603.0)
      assert(out.head("error")("message").str.contains("OutOfMemoryError"), out.head.noSpaces)
    finally
      ServerState.stateCache.remove(root)
      McpServer.stateFactory.set(savedFactory)
      ServerState.state.set(savedState)
  }

  test("requestId echoes a usable id and refuses one that is absent or null") {
    assertEquals(McpServer.requestId(TestJson.obj("id" -> 4)).map(_.num), Some(4.0))
    assertEquals(McpServer.requestId(TestJson.obj("id" -> "abc")).map(_.str), Some("abc"))
    assertEquals(
      McpServer.requestId(TestJson.obj("method" -> "ping")),
      None,
      "a notification has no id"
    )
    assertEquals(McpServer.requestId(TestJson.obj("id" -> Json.Null)), None, "null is not an id")
    assertEquals(
      McpServer.requestId(TestJson.str("not an object")),
      None,
      "never throws on a non-object"
    )
  }

  test(
    "server state loads, fingerprints and measures the index through analysis, never core's SemanticIndex"
  ):
    val st = Analyzer(AnalysisContext(SemanticIndex.fromProject("."))).structure.structure()
    val viaCore = st.dependencies.filter(d =>
      Set(
        "com/github/mercurievv/scalasemantic/mcp/ServerState.",
        "com/github/mercurievv/scalasemantic/mcp/protocol/McpServer."
      )(d.from) &&
        d.to == "com/github/mercurievv/scalasemantic/semanticdb/SemanticIndex."
    )
    assertEquals(viaCore.map(_.weight), Nil)
