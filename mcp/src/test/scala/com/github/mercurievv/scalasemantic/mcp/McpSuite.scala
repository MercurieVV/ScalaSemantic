package com.github.mercurievv.scalasemantic.mcp

import com.github.mercurievv.scalasemantic.analysis.AnalysisContext
import com.github.mercurievv.scalasemantic.analysis.Analyzer
import com.github.mercurievv.scalasemantic.mcp.TestJsonOps.*
import com.github.mercurievv.scalasemantic.mcp.protocol.McpServer
import com.github.mercurievv.scalasemantic.pc.classpath.ClasspathResolver
import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex
import io.circe.Json

/** Phase 4: MCP protocol + tool wiring, driven through the pure `McpServer.handle` against the
  * fixtures index. Also pins the token-discipline contract: lean by default, structured under
  * `detailed`.
  */
class McpSuite extends munit.FunSuite:

  // Default munit per-test timeout (30s) is too tight for smart_code_duplications (whole-project
  // scan) when CPU is contended (stryker4s runners, another coding agent, prePush building the
  // corpus index alongside). 300s keeps it a hang guard, not a load-sensitive flake.
  override val munitTimeout: scala.concurrent.duration.Duration =
    scala.concurrent.duration.Duration("300s")

  private val tools = McpServer.toolsFor(
    Analyzer(AnalysisContext(SemanticIndex.fromProject("."))),
    java.nio.file.Paths.get(".").toAbsolutePath.nn
  )

  private val Animal = "com/github/mercurievv/scalasemantic/fixtures/Animal#"
  private val Robot = "com/github/mercurievv/scalasemantic/fixtures/Robot#"
  private val Render = "com/github/mercurievv/scalasemantic/fixtures/Sample.render()."
  private val Show = "com/github/mercurievv/scalasemantic/fixtures/Show#"

  private def req(
      method: String,
      params: Json,
      id: Json = TestJson.num(1)
  ): Json =
    TestJson.obj("jsonrpc" -> "2.0", "id" -> id, "method" -> method, "params" -> params)

  /** Invoke a tool and parse the JSON carried in its text content block. */
  private def call(name: String, args: Json): Json =
    val resp = callResponse(name, args)
    val text = resp.getOrElse(fail("no response"))("result")("content")(0)("text").str
    TestJson.read(text)

  private def callResponse(name: String, args: Json): Option[Json] =
    McpServer.handle(req("tools/call", TestJson.obj("name" -> name, "arguments" -> args)), tools)

  @SuppressWarnings(Array("org.wartremover.warts.MutableDataStructures"))
  private def jsonArray(value: Json): Vector[Json] =
    value.arr.toVector

  test("initialize echoes the protocol version, advertises the server, and ships instructions") {
    val r =
      McpServer
        .handle(req("initialize", TestJson.obj("protocolVersion" -> "2025-06-18")), tools)
        .get
    assertEquals(r("result")("protocolVersion").str, "2025-06-18")
    assertEquals(r("result")("serverInfo")("name").str, McpServer.ServerName)
    // instructions must steer the model to prefer these tools over grep
    val instr = r("result")("instructions").str
    assert(instr.toLowerCase.contains("grep"), instr)
    assert(instr.contains("find_symbol"), instr)
  }

  test("initialize instructions describe the annotation-aware edit path") {
    val r =
      McpServer
        .handle(req("initialize", TestJson.obj("protocolVersion" -> "2025-06-18")), tools)
        .get
    val instr = r("result")("instructions").str
    // Reading annotated is already covered above; editing is the part agents never find.
    assert(instr.contains("sentinel"), instr)
    // sentinel alone keeps the line-number gutter, which write mode does not strip — the writable
    // buffer is the compilable+sentinel pair, so the prompt must say so.
    assert(instr.contains("compilable"), instr)
    assert(instr.contains("write"), instr)
    assert(instr.contains("baseHash"), instr)
  }

  test("literal_tokens answers from `source` without a presentation compiler") {
    val src = "package p\nobject O:\n  val table = Map(\"C4\" -> 60)\n"
    val r = call(
      "literal_tokens",
      TestJson.obj("files" -> TestJson.arr(TestJson.obj("uri" -> "A.scala", "source" -> src)))
    )
    val file = r("files")(0)
    assertEquals(file("uri").str, "A.scala")
    assertEquals(file("omitted").num.toInt, 0)
    val rows = file("literals").arr.map(l => l("kind").str -> l("value").str).toList
    assertEquals(rows, List("string" -> "C4", "int" -> "60"))
    assertEquals(file("literals")(0)("enclosing")("name").str, "table")
  }

  test("literal_tokens honours ranges") {
    val src = "package p\nobject O:\n  val a = 11\n  val b = 22\n"
    val r = call(
      "literal_tokens",
      TestJson.obj(
        "files" -> TestJson.arr(
          TestJson.obj(
            "uri" -> "A.scala",
            "source" -> src,
            "ranges" -> TestJson.arr(TestJson.arr(3, 4))
          )
        )
      )
    )
    assertEquals(r("files")(0)("literals").arr.map(_("value").str).toList, List("22"))
  }

  test("an explicit empty ranges list means the whole file") {
    val src = "package p\nobject O:\n  val a = 11\n  val b = 22\n"
    val r = call(
      "literal_tokens",
      TestJson.obj(
        "files" -> TestJson.arr(
          TestJson.obj("uri" -> "A.scala", "source" -> src, "ranges" -> TestJson.arr())
        )
      )
    )
    assertEquals(r("files")(0)("literals").arr.map(_("value").str).toList, List("11", "22"))
  }

  test("a missing file is a per-file error, the others still answer") {
    val r = call(
      "literal_tokens",
      TestJson.obj(
        "files" -> TestJson.arr(
          TestJson.obj("uri" -> "does/not/Exist.scala"),
          TestJson.obj("uri" -> "B.scala", "source" -> "package p\nobject B:\n  val x = 7\n")
        )
      )
    )
    val missing = r("files")(0)
    assertEquals(missing("literals").arr.size, 0)
    assert(missing("error").str.contains("no source"), missing.toString)
    assertEquals(r("files")(1)("literals")(0)("value").str, "7")
  }

  test("a file that does not parse is a per-file error") {
    val r = call(
      "literal_tokens",
      TestJson.obj(
        "files" -> TestJson.arr(TestJson.obj("uri" -> "A.scala", "source" -> "object O { val = }"))
      )
    )
    assert(r("files")(0)("error").str.contains("does not parse"), r.toString)
  }

  test("literal_tokens with an empty files list is an error") {
    val text = callResponse("literal_tokens", TestJson.obj("files" -> TestJson.arr()))
      .getOrElse(fail("no response"))("result")("content")(0)("text")
      .str
    assert(text.contains("`files` must hold at least one"), text)
  }

  test("contract_clauses answers from `source` without a presentation compiler") {
    val src =
      "package p\nobject K:\n  def f(x: Int): Int = { require(x > 0); x } ensuring (r => r > 0)\n"
    val r = call(
      "contract_clauses",
      TestJson.obj("files" -> TestJson.arr(TestJson.obj("uri" -> "K.scala", "source" -> src)))
    )
    val file = r("files")(0)
    assertEquals(file("uri").str, "K.scala")
    assert(!file.obj.contains("error"), file.toString)
    val d = file("defs")(0)
    assertEquals(d("key").str, "K.f")
    assertEquals(d("requires")(0)("text").str, "require(x > 0)")
    assertEquals(d("ensuring")("text").str, "r => r > 0")
    assert(!d.obj.contains("decreases"), d.toString)
  }

  test("contract_clauses: a missing file is a per-file error, the others still answer") {
    val r = call(
      "contract_clauses",
      TestJson.obj(
        "files" -> TestJson.arr(
          TestJson.obj("uri" -> "does/not/Exist.scala"),
          TestJson.obj(
            "uri" -> "B.scala",
            "source" -> "package p\nobject B:\n  def g(x: Int): Int = { require(x > 1); x }\n"
          )
        )
      )
    )
    assertEquals(r("files")(0)("defs").arr.size, 0)
    assert(r("files")(0)("error").str.contains("no source"), r.toString)
    assertEquals(r("files")(1)("defs")(0)("key").str, "B.g")
  }

  test("contract_clauses: a file that does not parse is a per-file error") {
    val r = call(
      "contract_clauses",
      TestJson.obj(
        "files" -> TestJson.arr(TestJson.obj("uri" -> "A.scala", "source" -> "object O { def = }"))
      )
    )
    assert(r("files")(0)("error").str.contains("does not parse"), r.toString)
  }

  test("contract_clauses with an empty files list is an error") {
    val text = callResponse("contract_clauses", TestJson.obj("files" -> TestJson.arr()))
      .getOrElse(fail("no response"))("result")("content")(0)("text")
      .str
    assert(text.contains("`files` must hold at least one"), text)
  }

  test("tools/list exposes all tools with schemas") {
    val r = McpServer.handle(req("tools/list", TestJson.obj()), tools).get
    val names = r("result")("tools").arr.map(_("name").str).toSet
    assertEquals(names.size, 33)
    assert(names.contains("value_flow"), names.toString)
    assert(names.contains("find_symbol"), names.toString)
    assert(names.contains("find_usages"), names.toString)
    assert(names.contains("call_path"), names.toString)
    assert(names.contains("literal_tokens"), names.toString)
    assert(names.contains("contract_clauses"), names.toString)
    assert(names.contains("method_call_hierarchy"), names.toString)
    assert(names.contains("structure"), names.toString)
    assert(names.contains("document_outline"), names.toString)
    assert(names.contains("annotated_source"), names.toString)
    assert(names.contains("symbol_source"), names.toString)
    assert(names.contains("source_around_position"), names.toString)
    assert(names.contains("rename_plan"), names.toString)
    assert(names.contains("batch_rename_plan"), names.toString)
    assert(names.contains("move_plan"), names.toString)
    assert(names.contains("extract_method_plan"), names.toString)
    assert(names.contains("smart_code_duplications"), names.toString)
    assert(names.contains("search_text"), names.toString)
    // every tool carries an object input schema
    assert(r("result")("tools").arr.forall(_("inputSchema")("type").str == "object"))
  }

  test("tools/list order") {
    // Analysis tools grouped by service (Symbol, Implicit, Source, CallGraph, Plan, Structure — the
    // ToolRegistry.all concatenation order), then the server tools. Pinned so a reshuffle is a
    // reviewed change, not an accident.
    val r = McpServer.handle(req("tools/list", TestJson.obj()), tools).get
    val names = r("result")("tools").arr.map(_("name").str).toList
    val expected = List(
      "find_symbol",
      "find_usages",
      "method_signature",
      "class_hierarchy",
      "find_overloads",
      "members",
      "type_at_position",
      "resolve_references",
      "resolve_implicits",
      "trace_implicit_chain",
      "document_outline",
      "annotated_source",
      "symbol_source",
      "source_around_position",
      "search_text",
      "source_ranges",
      "hole_context",
      "call_path",
      "method_call_hierarchy",
      "value_flow",
      "rename_plan",
      "batch_rename_plan",
      "move_plan",
      "extract_method_plan",
      "literal_tokens",
      "contract_clauses",
      "structure",
      "smart_code_duplications",
      "set_workspace_root",
      "get_workspace_root",
      "refresh_workspace",
      "output_schema",
      "batch"
    )
    assertEquals(names, expected)
  }

  test("setup-generated client args use cwd root instead of setup-time absolute project path") {
    val root = java.nio.file.Files.createTempDirectory("ss-setup-config").nn
    com.github.mercurievv.scalasemantic.Launcher.run(
      Seq("setup", "--project", root.toString, "--client", "claude", "--skip-semanticdb-config")
    )(
      _ => fail("setup must not start the MCP server"),
      _ => fail("setup must not run a one-shot tool call")
    )
    val config = java.nio.file.Files.readString(root.resolve(".mcp.json"))
    assert(!config.contains(root.toString), "JSON config must not bake project root")
    assert(
      config.contains("\"args\": [\"serve\", \".\"]"),
      "JSON config should use cwd root and implicit classpath discovery"
    )
  }

  test("smart_code_duplications exposes code clones across the project") {
    val r = call("smart_code_duplications", TestJson.obj("minSize" -> 15))
    assert(r.obj.contains("groupsCount"))
    assert(r.obj.contains("groups"))
  }

  test("find_overloads reports inherited overloads separately from same-owner overloads") {
    val r = call(
      "find_overloads",
      TestJson.obj(
        "symbol" -> "com/github/mercurievv/scalasemantic/fixtures/OverloadChild#foo()."
      )
    )
    assertEquals(r("name").str, "foo")
    val overloads = jsonArray(r("overloads")).map(_.str).toSet
    assertEquals(overloads, Set("def foo(x: Int): Int", "def foo(x: String): String"))
    val inherited = jsonArray(r("inheritedOverloads")).map(_.str)
    assertEquals(inherited, Vector("def foo(x: Long): Long  (from OverloadParent)"))
  }

  test("find_overloads omits inheritedOverloads when the owner has no ancestor overloads") {
    val r = call(
      "find_overloads",
      TestJson.obj("symbol" -> "com/github/mercurievv/scalasemantic/fixtures/Sample.over().")
    )
    assert(!r.obj.contains("inheritedOverloads"), r.noSpaces)
  }

  test("find_symbol resolves a plain name to ranked SemanticDB symbols") {
    val r = call("find_symbol", TestJson.obj("query" -> "Animal"))
    assert(r("count").num > 0)
    val syms = jsonArray(r("symbols")).map(_("symbol").str)
    assert(syms.contains(Animal), syms.toString)
    // exact match ranks first
    assertEquals(r("symbols")(0)("name").str, "Animal")
  }

  test("find_symbol narrows by kind, exact, and pathFilter") {
    val byKind = call("find_symbol", TestJson.obj("query" -> "Animal", "kind" -> "TRAIT"))
    val kinds = byKind("symbols").arr.map(_("kind").str).toSet
    assertEquals(kinds, Set("TRAIT"))

    val exact = call("find_symbol", TestJson.obj("query" -> "Animal", "exact" -> true))
    assert(exact("symbols").arr.forall(_("name").str == "Animal"), exact.noSpaces)

    // `VirtualBase` (compat-fixtures' CallGraph.scala) is identically defined in both compat-fixtures
    // version trees.
    val scoped =
      call(
        "find_symbol",
        TestJson.obj("query" -> "VirtualBase", "kind" -> "TRAIT", "pathFilter" -> "*compat*")
      )
    val syms = jsonArray(scoped("symbols")).map(_("symbol").str)
    assertEquals(syms.toList, List("com/github/mercurievv/scalasemantic/compat/VirtualBase#"))
  }

  test("structure ranks types by coupling and rolls up modules (dogfood)") {
    val r = call("structure", TestJson.obj("limit" -> 5))
    val mods = r("modules").arr.map(_("module").str).toSet
    assert(Set("core", "analysis", "mcp").subsetOf(mods), mods.toString)
    // default sort is afferent (fan-in) descending
    val cas = jsonArray(r("symbols")).map(_("ca").num)
    assertEquals(cas.toList, cas.toList.sortBy(-_), "symbols must be ranked by Ca desc")
    // every symbol carries the core metrics, including the Phase-2 layer
    assert(r("symbols").arr.forall(s => s.obj.contains("instability") && s.obj.contains("layer")))
    assert(r("modules").arr.forall(_.obj.contains("layer")), "modules carry a layer")
    // sorting by layer is accepted and ranks descending
    val byLayer = call("structure", TestJson.obj("sort" -> "layer", "limit" -> 5))
    val layers = jsonArray(byLayer("symbols")).map(_("layer").num)
    assertEquals(layers.toList, layers.toList.sortBy(-_), "symbols ranked by layer desc")

    // Phase 3: centrality on every symbol, the module coupling surface, and sort=centrality.
    assert(r("symbols").arr.forall(_.obj.contains("centrality")), "symbols carry centrality")
    assert(r.obj.contains("moduleEdges") && r("moduleEdges").arr.nonEmpty, r.noSpaces)
    val byCent = call("structure", TestJson.obj("sort" -> "centrality", "limit" -> 5))
    val cents = jsonArray(byCent("symbols")).map(_("centrality").num)
    assertEquals(cents.toList, cents.toList.sortBy(-_), "symbols ranked by centrality desc")

    // detailed adds the per-dimension breakdown with all dimensions
    val d = call("structure", TestJson.obj("limit" -> 1, "detailed" -> true))
    val dims = d("symbols")(0)("perDimension").obj.keys.toSet
    assertEquals(dims, Set("extends", "typeRef", "memberType", "call", "implicit"), dims.toString)

    // graph is off by default — no mermaid field, output otherwise unchanged
    assert(!r.obj.contains("mermaid"), "mermaid must be absent when graph is omitted")

    // graph=true adds a mermaid graph TD diagram, one line per moduleEdge
    val withGraph = call("structure", TestJson.obj("limit" -> 5, "graph" -> true))
    val mermaid = withGraph("mermaid").str
    assert(mermaid.startsWith("graph TD"), mermaid)
    val edgeCount = withGraph("moduleEdges").arr.size
    val edgeLines = mermaid.linesIterator.toList.tail
    assertEquals(edgeLines.size, edgeCount, mermaid)
    assert(edgeLines.forall(_.contains("-->")), mermaid)
  }

  test("metrics badge: find_symbol and class_hierarchy carry structural metrics on request") {
    // off by default — no badge fields
    val plain = call("find_symbol", TestJson.obj("query" -> "Animal", "kind" -> "TRAIT"))
    assert(plain("symbols").arr.forall(!_.obj.contains("layer")), "no badge without metrics")

    // on → each in-project type result gains layer + centrality
    val badged =
      call("find_symbol", TestJson.obj("query" -> "Animal", "kind" -> "TRAIT", "metrics" -> true))
    val anyBadged =
      badged("symbols").arr.exists(s => s.obj.contains("layer") && s.obj.contains("centrality"))
    assert(anyBadged, badged.noSpaces)

    // class_hierarchy badges the queried type
    val h = call("class_hierarchy", TestJson.obj("symbol" -> Animal, "metrics" -> true))
    assert(h.obj.contains("layer") && h.obj.contains("centrality"), h.noSpaces)
  }

  test("document_outline maps a file's declarations with clarified signatures") {
    // Derive the fixture file's uri from a definition location (uri:line:col), robust to the path.
    val defLoc = call("find_usages", TestJson.obj("symbol" -> Animal))("definitions").arr.head.str
    val uri = defLoc.split(":").dropRight(2).mkString(":")
    val o = call("document_outline", TestJson.obj("uri" -> uri))

    def flatten(arr: Json): Seq[Json] =
      arr.arr.toSeq.flatMap(e => e +: e.obj.get("children").map(flatten).getOrElse(Nil))
    val entries = flatten(o("outline"))
    assert(entries.exists(_("name").str == "Animal"), o.noSpaces)
    // a method/value entry renders a resolved signature (the clarified view)
    assert(entries.exists(_.obj.get("signature").exists(_.str.contains(":"))), o.noSpaces)
  }

  test("annotated_source surfaces compiler insertions invisible in the source text") {
    // Resolve the fixtures file uri from a definition location, robust to the on-disk path.
    val defLoc = call("find_usages", TestJson.obj("symbol" -> Show))("definitions").arr.head.str
    val uri = defLoc.split(":").dropRight(2).mkString(":")
    val r = call("annotated_source", TestJson.obj("uri" -> uri))
    assert(r("annotationCount").num > 0, r.noSpaces)
    val src = r("source").str
    // numbered lines + the annotation marker for the compiler's invisible work
    assert(src.linesIterator.exists(_.contains("⟹")), src)
    // Sample.scala's `listShow` body inserts an inferred type arg and a synthesised using-arg.
    assert(src.contains("[") && src.contains("using"), src)

    // annotationsOnly trims to just the carrying lines (each one keeps the marker).
    val only = call("annotated_source", TestJson.obj("uri" -> uri, "annotationsOnly" -> true))
    assert(only("source").str.linesIterator.forall(_.contains("⟹")), only("source").str)

    // The build compiles before it tests, so this fixture's SemanticDB was produced from exactly
    // the bytes now on disk — the digest comparison behind `staleIndex` must agree.
    assertEquals(r("staleIndex").bool, false)
  }

  test("annotated_source format: plain strips notes, compilable comments them out") {
    val defLoc = call("find_usages", TestJson.obj("symbol" -> Show))("definitions").arr.head.str
    val uri = defLoc.split(":").dropRight(2).mkString(":")

    // plain: the raw file, no annotation markers at all
    val plain = call("annotated_source", TestJson.obj("uri" -> uri, "format" -> "plain"))
    assertEquals(plain("format").str, "plain")
    assert(!plain("source").str.contains("⟹"), "plain must carry no notes")

    // compilable: notes become trailing `// ⟹` comments and the gutter is dropped
    val comp = call("annotated_source", TestJson.obj("uri" -> uri, "format" -> "compilable"))
    val src = comp("source").str
    assert(src.contains("// ⟹"), src)
    // no line-number gutter → the first source line starts at column 0, not padded digits
    assert(!src.linesIterator.next().matches("""\s+\d+\s+\S.*"""), src.linesIterator.next())
  }

  test("annotated_source reports found:false for an unknown uri") {
    val r = call("annotated_source", TestJson.obj("uri" -> "does/not/exist.scala"))
    assertEquals(r("found").bool, false)
  }

  test("rename_plan returns precise, resolved edits (no grep over-match)") {
    val rp = call("rename_plan", TestJson.obj("symbol" -> Animal, "newName" -> "Creature"))
    assertEquals(rp("rename").str, "Animal -> Creature")
    assert(rp("editCount").num > 0, "expected occurrences to rename")
    // edits are uri:line:col-col ranges (definition + references), not whole lines
    assert(rp("edits").arr.forall(_.str.matches(""".+:\d+:\d+-\d+""")), rp.noSpaces)
  }

  test("move_plan relocates a symbol and lists references + the FQN change") {
    val mp = call(
      "move_plan",
      TestJson.obj("symbol" -> Animal, "newOwner" -> "com/github/mercurievv/scalasemantic/moved/")
    )
    assertEquals(
      mp("move").str,
      "com.github.mercurievv.scalasemantic.fixtures.Animal -> " +
        "com.github.mercurievv.scalasemantic.moved.Animal"
    )
    assert(mp.obj.contains("definition"), mp.noSpaces)
    assert(mp("referenceCount").num > 0, "the move must surface calls/usages")
  }

  test("tools/call invokes the debug-logging hook with the tool name and args") {
    val captured =
      new java.util.concurrent.atomic.AtomicReference[List[(String, Json)]](Nil)
    val rq = req(
      "tools/call",
      TestJson.obj("name" -> "find_symbol", "arguments" -> TestJson.obj("query" -> "Animal"))
    )
    val _ = McpServer.handle(rq, tools, (n, a) => { val _ = captured.updateAndGet(_ :+ (n -> a)) })
    val c = captured.get
    assertEquals(c.map(_._1), List("find_symbol"))
    assertEquals(c.head._2("query").str, "Animal")
  }

  test("fileLogger writes timestamped tool-call lines to <root>/scala-semantic-mcp.log") {
    val dir = java.nio.file.Files.createTempDirectory("ss-log").nn
    val log = Logging.fileLogger(dir, McpServer.ServerName)
    log("serving from '.'")
    Logging.logToolCall(log)("find_symbol", TestJson.obj("query" -> "Animal"))
    val file = dir.resolve(s"${McpServer.ServerName}.log")
    val lines = java.nio.file.Files.readAllLines(file).nn
    assertEquals(lines.size, 2)
    assert(lines.get(0).nn.endsWith("serving from '.'"), lines.get(0))
    assert(lines.get(1).nn.contains("""call find_symbol {"query":"Animal"}"""), lines.get(1))
    assert(lines.get(1).nn.startsWith(s"[${McpServer.ServerName}] "), lines.get(1))
  }

  test("resolveClasspathSpec preserves flat classpath file compatibility") {
    val root = java.nio.file.Files.createTempDirectory("ss-flat-cp").nn
    val cpFile = root.resolve("classpath.txt").nn
    java.nio.file.Files.writeString(cpFile, "lib/a.jar\nlib/b.jar")

    val resolved = ClasspathResolver.resolveClasspathSpec(cpFile.toString, root)
    assertEquals(resolved.modules.map(_.id).toList, List("flat"))
    assertEquals(
      resolved.merged.toList,
      List(root.resolve("lib/a.jar").normalize().nn, root.resolve("lib/b.jar").normalize().nn)
    )
  }

  test("resolveClasspathSpec parses module-aware JSON and selects the longest baseDir match") {
    val root = java.nio.file.Files.createTempDirectory("ss-json-cp").nn
    val dir = root.resolve(".scala-semantic").nn
    java.nio.file.Files.createDirectories(dir)
    val cpFile = dir.resolve("classpath-sbt.json").nn
    val json = TestJson.obj(
      "schemaVersion" -> 1,
      "buildTool" -> "sbt",
      "modules" -> TestJson.arr(
        TestJson.obj(
          "id" -> "app",
          "baseDir" -> "app",
          "scalaVersion" -> "3.8.4",
          "configuration" -> "Compile",
          "classpath" -> TestJson.arr("app/target/classes", "shared.jar")
        ),
        TestJson.obj(
          "id" -> "app.jvm",
          "baseDir" -> "app/jvm",
          "scalaVersion" -> "3.8.4",
          "configuration" -> "Compile",
          "classpath" -> TestJson.arr("app/jvm/target/classes", "shared.jar")
        )
      )
    )
    java.nio.file.Files.writeString(cpFile, TestJson.write(json))

    val resolved =
      ClasspathResolver.resolveClasspathSpec(".scala-semantic/classpath-sbt.json", root)
    assertEquals(resolved.modules.map(_.id).toList, List("app", "app.jvm"))
    assertEquals(
      resolved.moduleFor("app/jvm/src/main/scala/Main.scala", root).map(_.id),
      Some("app.jvm")
    )
    assertEquals(
      resolved.classpathFor("app/jvm/src/main/scala/Main.scala", root).toList,
      List(
        root.resolve("app/jvm/target/classes").normalize().nn,
        root.resolve("shared.jar").normalize().nn
      )
    )
    assertEquals(
      resolved.classpathFor("other/src/main/scala/Main.scala", root).toList,
      List(
        root.resolve("app/target/classes").normalize().nn,
        root.resolve("shared.jar").normalize().nn,
        root.resolve("app/jvm/target/classes").normalize().nn
      )
    )
    assertEquals(
      resolved.moduleFor("other/src/main/scala/Main.scala", root).map(_.id),
      Some("merged")
    )
  }

  test("resolveClasspath discovers root metadata when no classpath argument is supplied") {
    val root = java.nio.file.Files.createTempDirectory("ss-discover-root-cp").nn
    val dir = root.resolve(".scala-semantic").nn
    java.nio.file.Files.createDirectories(dir)
    val cpFile = dir.resolve("classpath-sbt.json").nn
    java.nio.file.Files.writeString(
      cpFile,
      TestJson.write(
        TestJson.obj(
          "schemaVersion" -> 1,
          "buildTool" -> "sbt",
          "modules" -> TestJson.arr(
            TestJson.obj(
              "id" -> "root",
              "baseDir" -> ".",
              "scalaVersion" -> "3.8.4",
              "configuration" -> "Compile",
              "classpath" -> TestJson.arr("target/classes")
            )
          )
        )
      )
    )

    val files = ClasspathResolver.discoverClasspathMetadata(root)
    assertEquals(files.toList, List(cpFile))
    val resolved =
      ClasspathResolver.resolveClasspath(None, root).getOrElse(fail("classpath not discovered"))
    assertEquals(resolved.modules.map(_.id).toList, List("root"))
    assertEquals(resolved.merged.toList, List(root.resolve("target/classes").normalize().nn))
  }

  test("resolveClasspath follows module metadata from root to child source directory") {
    val root = java.nio.file.Files.createTempDirectory("ss-discover-module-src-cp").nn
    val rootMetadata = root.resolve(".scala-semantic").nn
    val child = root.resolve("modules").resolve("app").nn
    java.nio.file.Files.createDirectories(rootMetadata)
    java.nio.file.Files.createDirectories(child.resolve(".scala-semantic"))
    val rootCp = rootMetadata.resolve("classpath-sbt.json").nn
    val childCp = child.resolve(".scala-semantic").resolve("classpath-mill.json").nn
    java.nio.file.Files.writeString(
      rootMetadata.resolve("modules-mill.json"),
      TestJson.write(
        TestJson.obj(
          "schemaVersion" -> 1,
          "buildTool" -> "mill",
          "modules" -> TestJson.arr(
            TestJson.obj(
              "name" -> "app",
              "path_from_root" -> "modules/app",
              "path_to_out_dir" -> "out/app"
            )
          )
        )
      )
    )
    java.nio.file.Files.writeString(
      rootCp,
      TestJson.write(
        TestJson.obj(
          "schemaVersion" -> 1,
          "buildTool" -> "sbt",
          "modules" -> TestJson.arr(
            TestJson.obj(
              "id" -> "root",
              "baseDir" -> ".",
              "scalaVersion" -> "3.8.4",
              "configuration" -> "Compile",
              "classpath" -> TestJson.arr("target/classes")
            )
          )
        )
      )
    )
    java.nio.file.Files.writeString(
      childCp,
      TestJson.write(
        TestJson.obj(
          "schemaVersion" -> 1,
          "buildTool" -> "mill",
          "modules" -> TestJson.arr(
            TestJson.obj(
              "id" -> "app",
              "baseDir" -> "modules/app",
              "scalaVersion" -> "3.8.4",
              "configuration" -> "Compile",
              "classpath" -> TestJson.arr("out/app/classes")
            )
          )
        )
      )
    )

    val files = ClasspathResolver.discoverClasspathMetadata(root)
    assertEquals(files.toList, List(rootCp, childCp))
    val resolved =
      ClasspathResolver.resolveClasspath(None, root).getOrElse(fail("classpath not discovered"))
    assertEquals(resolved.modules.map(_.id).toList, List("root", "app"))
    assertEquals(
      resolved.classpathFor("modules/app/src/main/scala/Main.scala", root).toList,
      List(root.resolve("out/app/classes").normalize().nn)
    )
  }

  test("resolveClasspath follows module metadata to output directories") {
    val root = java.nio.file.Files.createTempDirectory("ss-discover-module-out-cp").nn
    val rootMetadata = root.resolve(".scala-semantic").nn
    val out = root.resolve("out").resolve("modules").resolve("app").nn
    java.nio.file.Files.createDirectories(rootMetadata)
    java.nio.file.Files.createDirectories(out.resolve(".scala-semantic"))
    val cpFile = out.resolve(".scala-semantic").resolve("classpath.json").nn
    java.nio.file.Files.writeString(
      rootMetadata.resolve("modules-mill.json"),
      TestJson.write(
        TestJson.obj(
          "schemaVersion" -> 1,
          "buildTool" -> "mill",
          "modules" -> TestJson.arr(
            TestJson.obj(
              "name" -> "app",
              "path_from_root" -> "modules/app",
              "path_to_out_dir" -> "out/modules/app"
            )
          )
        )
      )
    )
    java.nio.file.Files.writeString(
      cpFile,
      TestJson.write(
        TestJson.obj(
          "schemaVersion" -> 1,
          "buildTool" -> "custom",
          "modules" -> TestJson.arr(
            TestJson.obj(
              "id" -> "app",
              "baseDir" -> "modules/app",
              "scalaVersion" -> "3.8.4",
              "configuration" -> "Compile",
              "classpath" -> TestJson.arr("out/modules/app/classes")
            )
          )
        )
      )
    )

    val files = ClasspathResolver.discoverClasspathMetadata(root)
    assertEquals(files.toList, List(cpFile))
    val resolved =
      ClasspathResolver.resolveClasspath(None, root).getOrElse(fail("classpath not discovered"))
    assertEquals(resolved.modules.map(_.id).toList, List("app"))
  }

  test("resolveClasspath merges per-tool module metadata lists") {
    val root = java.nio.file.Files.createTempDirectory("ss-discover-module-tools-cp").nn
    val rootMetadata = root.resolve(".scala-semantic").nn
    val app = root.resolve("modules").resolve("app").nn
    val lib = root.resolve("modules").resolve("lib").nn
    java.nio.file.Files.createDirectories(rootMetadata)
    java.nio.file.Files.createDirectories(app.resolve(".scala-semantic"))
    java.nio.file.Files.createDirectories(lib.resolve(".scala-semantic"))
    val appCp = app.resolve(".scala-semantic").resolve("classpath-mill.json").nn
    val libCp = lib.resolve(".scala-semantic").resolve("classpath-sbt.json").nn
    java.nio.file.Files.writeString(
      rootMetadata.resolve("modules-mill.json"),
      TestJson.write(
        TestJson.obj(
          "schemaVersion" -> 1,
          "buildTool" -> "mill",
          "modules" -> TestJson.arr(
            TestJson.obj(
              "name" -> "app",
              "path_from_root" -> "modules/app",
              "path_to_out_dir" -> "out/app"
            )
          )
        )
      )
    )
    java.nio.file.Files.writeString(
      rootMetadata.resolve("modules-sbt.json"),
      TestJson.write(
        TestJson.obj(
          "schemaVersion" -> 1,
          "buildTool" -> "sbt",
          "modules" -> TestJson.arr(
            TestJson.obj(
              "name" -> "lib",
              "path_from_root" -> "modules/lib",
              "path_to_out_dir" -> "target/lib"
            )
          )
        )
      )
    )
    java.nio.file.Files.writeString(
      appCp,
      TestJson.write(
        TestJson.obj(
          "schemaVersion" -> 1,
          "buildTool" -> "mill",
          "modules" -> TestJson.arr(
            TestJson.obj(
              "id" -> "app",
              "baseDir" -> "modules/app",
              "classpath" -> TestJson.arr("a")
            )
          )
        )
      )
    )
    java.nio.file.Files.writeString(
      libCp,
      TestJson.write(
        TestJson.obj(
          "schemaVersion" -> 1,
          "buildTool" -> "sbt",
          "modules" -> TestJson.arr(
            TestJson.obj(
              "id" -> "lib",
              "baseDir" -> "modules/lib",
              "classpath" -> TestJson.arr("b")
            )
          )
        )
      )
    )

    val files = ClasspathResolver.discoverClasspathMetadata(root)
    assertEquals(files.toSet, Set(appCp, libCp))
    val resolved =
      ClasspathResolver.resolveClasspath(None, root).getOrElse(fail("classpath not discovered"))
    assertEquals(resolved.modules.map(_.id).toSet, Set("app", "lib"))
  }

  test("resolveClasspath allows module metadata paths outside the root") {
    val root = java.nio.file.Files.createTempDirectory("ss-discover-external-root-cp").nn
    val parent = root.getParent.nn
    val external =
      java.nio.file.Files.createTempDirectory(parent, "ss-discover-external-module-cp").nn
    val rootMetadata = root.resolve(".scala-semantic").nn
    java.nio.file.Files.createDirectories(rootMetadata)
    java.nio.file.Files.createDirectories(external.resolve(".scala-semantic"))
    val relativeExternal = root.relativize(external).toString
    val cpFile = external.resolve(".scala-semantic").resolve("classpath.json").nn
    java.nio.file.Files.writeString(
      rootMetadata.resolve("modules.json"),
      TestJson.write(
        TestJson.obj(
          "schemaVersion" -> 1,
          "modules" -> TestJson.arr(
            TestJson.obj(
              "name" -> "external",
              "path_from_root" -> relativeExternal,
              "path_to_out_dir" -> "missing-out"
            )
          )
        )
      )
    )
    java.nio.file.Files.writeString(
      cpFile,
      TestJson.write(
        TestJson.obj(
          "schemaVersion" -> 1,
          "modules" -> TestJson.arr(
            TestJson.obj(
              "id" -> "external",
              "baseDir" -> relativeExternal,
              "classpath" -> TestJson.arr(s"$relativeExternal/classes")
            )
          )
        )
      )
    )

    val files = ClasspathResolver.discoverClasspathMetadata(root)
    assertEquals(files.toList, List(cpFile))
    val resolved =
      ClasspathResolver.resolveClasspath(None, root).getOrElse(fail("classpath not discovered"))
    assertEquals(resolved.modules.map(_.id).toList, List("external"))
  }

  test("resolveClasspath terminates module metadata cycles and deduplicates classpath files") {
    val root = java.nio.file.Files.createTempDirectory("ss-discover-module-cycle-cp").nn
    val rootMetadata = root.resolve(".scala-semantic").nn
    val child = root.resolve("modules").resolve("app").nn
    java.nio.file.Files.createDirectories(rootMetadata)
    java.nio.file.Files.createDirectories(child.resolve(".scala-semantic"))
    val cpFile = child.resolve(".scala-semantic").resolve("classpath.json").nn
    java.nio.file.Files.writeString(
      rootMetadata.resolve("modules.json"),
      TestJson.write(
        TestJson.obj(
          "schemaVersion" -> 1,
          "modules" -> TestJson.arr(
            TestJson.obj(
              "name" -> "app-a",
              "path_from_root" -> "modules/app",
              "path_to_out_dir" -> "modules/app"
            ),
            TestJson.obj(
              "name" -> "app-b",
              "pathFromRoot" -> "modules/app",
              "pathToOutDir" -> "modules/app"
            )
          )
        )
      )
    )
    java.nio.file.Files.writeString(
      child.resolve(".scala-semantic").resolve("modules.json"),
      TestJson.write(
        TestJson.obj(
          "schemaVersion" -> 1,
          "modules" -> TestJson.arr(
            TestJson.obj("name" -> "root", "path_from_root" -> ".", "path_to_out_dir" -> ".")
          )
        )
      )
    )
    java.nio.file.Files.writeString(
      cpFile,
      TestJson.write(
        TestJson.obj(
          "schemaVersion" -> 1,
          "modules" -> TestJson.arr(
            TestJson.obj(
              "id" -> "app",
              "baseDir" -> "modules/app",
              "classpath" -> TestJson.arr("a")
            )
          )
        )
      )
    )

    val files = ClasspathResolver.discoverClasspathMetadata(root)
    assertEquals(files.toList, List(cpFile))
  }

  test("resolveClasspath discovers submodule metadata without entering hidden directories") {
    val root = java.nio.file.Files.createTempDirectory("ss-discover-sub-cp").nn
    val sub = root.resolve("modules").resolve("app").nn
    val hidden = root.resolve(".hidden").resolve("app").nn
    java.nio.file.Files.createDirectories(sub.resolve(".scala-semantic"))
    java.nio.file.Files.createDirectories(hidden.resolve(".scala-semantic"))
    val cpFile = sub.resolve(".scala-semantic").resolve("classpath-mill.json").nn
    val hiddenFile = hidden.resolve(".scala-semantic").resolve("classpath-sbt.json").nn
    java.nio.file.Files.writeString(
      cpFile,
      TestJson.write(
        TestJson.obj(
          "schemaVersion" -> 1,
          "buildTool" -> "mill",
          "modules" -> TestJson.arr(
            TestJson.obj(
              "id" -> "app",
              "baseDir" -> "modules/app",
              "scalaVersion" -> "3.8.4",
              "configuration" -> "Compile",
              "classpath" -> TestJson.arr("modules/app/out/classes")
            )
          )
        )
      )
    )
    java.nio.file.Files.writeString(
      hiddenFile,
      TestJson.write(
        TestJson.obj(
          "schemaVersion" -> 1,
          "buildTool" -> "sbt",
          "modules" -> TestJson.arr(
            TestJson.obj(
              "id" -> "hidden",
              "baseDir" -> ".hidden/app",
              "scalaVersion" -> "3.8.4",
              "configuration" -> "Compile",
              "classpath" -> TestJson.arr(".hidden/app/target/classes")
            )
          )
        )
      )
    )

    val files = ClasspathResolver.discoverClasspathMetadata(root)
    assertEquals(files.toList, List(cpFile))
    val resolved =
      ClasspathResolver.resolveClasspath(None, root).getOrElse(fail("classpath not discovered"))
    assertEquals(resolved.modules.map(_.id).toList, List("app"))
    assertEquals(
      resolved.classpathFor("modules/app/src/main/scala/Main.scala", root).toList,
      List(root.resolve("modules/app/out/classes").normalize().nn)
    )
  }

  test("resolveClasspath discovers metadata inside submodule output directories") {
    val root = java.nio.file.Files.createTempDirectory("ss-discover-out-cp").nn
    val out = root.resolve("out").resolve("app").resolve("compile.dest").nn
    java.nio.file.Files.createDirectories(out.resolve(".scala-semantic"))
    val cpFile = out.resolve(".scala-semantic").resolve("classpath.json").nn
    java.nio.file.Files.writeString(
      cpFile,
      TestJson.write(
        TestJson.obj(
          "schemaVersion" -> 1,
          "buildTool" -> "custom",
          "modules" -> TestJson.arr(
            TestJson.obj(
              "id" -> "app",
              "baseDir" -> "modules/app",
              "scalaVersion" -> "3.8.4",
              "configuration" -> "Compile",
              "classpath" -> TestJson.arr("out/app/compile.dest/classes")
            )
          )
        )
      )
    )

    val files = ClasspathResolver.discoverClasspathMetadata(root)
    assertEquals(files.toList, List(cpFile))
    val resolved =
      ClasspathResolver.resolveClasspath(None, root).getOrElse(fail("classpath not discovered"))
    assertEquals(resolved.modules.map(_.id).toList, List("app"))
    assertEquals(
      resolved.classpathFor("modules/app/src/main/scala/Main.scala", root).toList,
      List(root.resolve("out/app/compile.dest/classes").normalize().nn)
    )
  }

  test("resolveClasspath ignores missing or invalid metadata files") {
    val root = java.nio.file.Files.createTempDirectory("ss-bad-cp").nn
    assertEquals(
      ClasspathResolver.resolveClasspath(Some(root.resolve("missing.txt").toString), root),
      None
    )

    val invalid = root.resolve("classpath-sbt.json").nn
    java.nio.file.Files.writeString(invalid, "{not-json")
    assertEquals(ClasspathResolver.resolveClasspath(Some(invalid.toString), root), None)
  }

  test("notifications get no response") {
    val n = TestJson.obj("jsonrpc" -> "2.0", "method" -> "notifications/initialized")
    assertEquals(McpServer.handle(n, tools), None)
  }

  test("unknown tool yields a JSON-RPC error") {
    val r = McpServer
      .handle(
        req("tools/call", TestJson.obj("name" -> "nope", "arguments" -> TestJson.obj())),
        tools
      )
      .get
    assert(r.obj.contains("error"), r.noSpaces)
  }

  test("invalid tool inputs are rejected at the MCP boundary") {
    val badSymbol = callResponse("find_usages", TestJson.obj("symbol" -> "not a symbol"))
      .getOrElse(fail("no response"))
    assertEquals(badSymbol("result")("isError").bool, true)
    assert(badSymbol("result")("content")(0)("text").str.contains("invalid SemanticDB symbol"))

    val badLimit =
      callResponse("find_symbol", TestJson.obj("query" -> "Animal", "limit" -> 0))
        .getOrElse(fail("no response"))
    assertEquals(badLimit("result")("isError").bool, true)
    assert(badLimit("result")("content")(0)("text").str.contains("limit must be > 0"))

    val badRename =
      callResponse("rename_plan", TestJson.obj("symbol" -> Animal, "newName" -> "class"))
        .getOrElse(fail("no response"))
    assertEquals(badRename("result")("isError").bool, true)
    assert(badRename("result")("content")(0)("text").str.contains("invalid Scala identifier"))

    val badRange = callResponse(
      "extract_method_plan",
      TestJson.obj(
        "uri" -> "Sample.scala",
        "startLine" -> 5,
        "startCharacter" -> 0,
        "endLine" -> 4,
        "endCharacter" -> 0
      )
    ).getOrElse(fail("no response"))
    assertEquals(badRange("result")("isError").bool, true)
    assert(badRange("result")("content")(0)("text").str.contains("range end"))
  }

  test("find_usages returns a count and paged references") {
    val r = call("find_usages", TestJson.obj("symbol" -> Animal, "limit" -> 1))
    assert(r("referenceCount").num > 0)
    assert(r("references").arr.nonEmpty)
    // compact location form uri:line:col
    assert(r("references")(0).str.count(_ == ':') >= 2, r("references")(0).str)
  }

  test("find_usages include selects sections; referenceCount always stays") {
    val full = call("find_usages", TestJson.obj("symbol" -> Animal))
    assert(full.obj.contains("definitions") && full.obj.contains("references"), full.noSpaces)

    val countOnly =
      call("find_usages", TestJson.obj("symbol" -> Animal, "include" -> TestJson.arr()))
    assert(!countOnly.obj.contains("definitions"), countOnly.noSpaces)
    assert(!countOnly.obj.contains("references"), countOnly.noSpaces)
    assert(countOnly("referenceCount").num > 0, "count must survive any include")

    val refsOnly =
      call("find_usages", TestJson.obj("symbol" -> Animal, "include" -> TestJson.arr("references")))
    assert(!refsOnly.obj.contains("definitions"), refsOnly.noSpaces)
    assert(refsOnly("references").arr.nonEmpty, refsOnly.noSpaces)
  }

  test("find_usages pathFilter scopes references by document-uri glob") {
    val compat = "com/github/mercurievv/scalasemantic/compat/VirtualBase#"
    val all = call("find_usages", TestJson.obj("symbol" -> compat))
    val scoped = call("find_usages", TestJson.obj("symbol" -> compat, "pathFilter" -> "*scala-3*"))
    assert(scoped("referenceCount").num < all("referenceCount").num, "filter must drop refs")
    assert(scoped("references").arr.forall(_.str.contains("scala-3")), scoped.noSpaces)
  }

  test("find_usages contextLines omitted keeps *WithContext fields empty (back-compat)") {
    val r = call("find_usages", TestJson.obj("symbol" -> Animal))
    assert(!r.obj.contains("definitionsWithContext"), r.noSpaces)
    assert(!r.obj.contains("referencesWithContext"), r.noSpaces)
  }

  test("find_usages contextLines returns surrounding source lines per hit") {
    val r = call("find_usages", TestJson.obj("symbol" -> Animal, "contextLines" -> 2))
    assert(r("referencesWithContext").arr.nonEmpty, r.noSpaces)
    val hit = r("referencesWithContext").arr.head
    assert(hit.obj.contains("location"), hit.noSpaces)
    assert(hit("context").arr.size > 1, hit.noSpaces)
  }

  test("document_outline without filters is unchanged and carries no new keys (back-compat)") {
    val fixture =
      "analysis/src/test/scala/com/github/mercurievv/scalasemantic/fixtures/Sample.scala"
    val r = call("document_outline", TestJson.obj("uri" -> fixture))
    assert(!r.obj.contains("filtered"), r.noSpaces)
    assert(!r.obj.contains("liveSource"), r.noSpaces)
    assert(jsonArray(r("outline")).exists(_("name").str == "Animal"), r.noSpaces)
  }

  test("document_outline query narrows to the match and its enclosing scope") {
    val fixture =
      "analysis/src/test/scala/com/github/mercurievv/scalasemantic/fixtures/Sample.scala"
    val r = call("document_outline", TestJson.obj("uri" -> fixture, "query" -> "swim"))
    assertEquals(r("filtered").bool, true)
    val names = jsonArray(r("outline")).map(_("name").str)
    assert(names.nonEmpty && names.size < 5, s"expected a narrow result, got $names")
    assert(!names.contains("Animal"), s"unrelated types must be dropped, got $names")
  }

  test("document_outline maxDepth alone bounds nesting without dropping top-level types") {
    val fixture =
      "analysis/src/test/scala/com/github/mercurievv/scalasemantic/fixtures/Sample.scala"
    val r = call("document_outline", TestJson.obj("uri" -> fixture, "maxDepth" -> 1))
    val entries = jsonArray(r("outline"))
    assert(entries.exists(_("name").str == "Animal"), r.noSpaces)
    assert(entries.forall(!_.obj.contains("children")), "no nesting survives maxDepth=1")
  }

  test("find_usages omits the related section for a type that is not case-like (back-compat)") {
    val r = call("find_usages", TestJson.obj("symbol" -> Animal))
    assert(!r.obj.contains("related"), r.noSpaces)
  }

  test("find_usages returns labelled related groups for a case class") {
    val order = "com/github/mercurievv/scalasemantic/fixtures/Order#"
    val r = call("find_usages", TestJson.obj("symbol" -> order))
    val groups = jsonArray(r("related"))
    assert(groups.exists(_("kind").str == "companion"), r.noSpaces)
    val companion = groups.find(_("kind").str == "companion").get
    assert(companion("locations").arr.nonEmpty, companion.noSpaces)
    assert(companion("symbol").str.endsWith("/Order."), companion.noSpaces)
  }

  test("find_usages related narrows to the requested kinds, and [] drops the section") {
    val order = "com/github/mercurievv/scalasemantic/fixtures/Order#"
    val only =
      call("find_usages", TestJson.obj("symbol" -> order, "related" -> TestJson.arr("copy")))
    assert(jsonArray(only("related")).forall(_("kind").str == "copy"), only.noSpaces)
    val none = call("find_usages", TestJson.obj("symbol" -> order, "related" -> TestJson.arr()))
    assert(!none.obj.contains("related"), none.noSpaces)
  }

  test("search_text finds a known literal string in this repo's own sources") {
    val r = call("search_text", TestJson.obj("query" -> "Phase 4: MCP protocol"))
    assert(r("count").num > 0, r.noSpaces)
    val hits = jsonArray(r("hits"))
    assert(hits.exists(h => h("uri").str.endsWith("McpSuite.scala")), r.noSpaces)
    assert(
      hits.forall(h => h.obj.contains("uri") && h.obj.contains("line") && h.obj.contains("text"))
    )
  }

  test("search_text respects limit, pathFilter, and rejects an invalid regex") {
    val limited = call("search_text", TestJson.obj("query" -> "def ", "limit" -> 3))
    assert(limited("hits").arr.size <= 3, limited.noSpaces)

    val scoped =
      call("search_text", TestJson.obj("query" -> "McpSuite", "pathFilter" -> "*McpSuite*"))
    assert(scoped("hits").arr.forall(_("uri").str.contains("McpSuite")), scoped.noSpaces)

    val badRegex =
      callResponse("search_text", TestJson.obj("query" -> "(unclosed", "regex" -> true))
        .getOrElse(fail("no response"))
    assertEquals(badRegex("result")("isError").bool, true)
  }

  test("batch_rename_plan combines edits from unrelated symbols with no conflicts") {
    val a = "com/github/mercurievv/scalasemantic/fixtures/Show#"
    val b = "com/github/mercurievv/scalasemantic/fixtures/Robot#"
    val singleA = call("rename_plan", TestJson.obj("symbol" -> a, "newName" -> "Displayable"))
    val singleB = call("rename_plan", TestJson.obj("symbol" -> b, "newName" -> "Automaton"))
    val batch = call(
      "batch_rename_plan",
      TestJson.obj(
        "renames" -> TestJson.arr(
          TestJson.obj("symbol" -> a, "newName" -> "Displayable"),
          TestJson.obj("symbol" -> b, "newName" -> "Automaton")
        )
      )
    )
    assertEquals(
      batch("combinedEditCount").num,
      singleA("editCount").num + singleB("editCount").num
    )
    assertEquals(batch("conflictCount").num, 0.0)
    assert(!batch.obj.contains("conflicts"), batch.noSpaces)
  }

  test(
    "batch_rename_plan reports conflicts for overlapping edits and excludes them from combinedEdits"
  ) {
    val batch = call(
      "batch_rename_plan",
      TestJson.obj(
        "renames" -> TestJson.arr(
          TestJson.obj("symbol" -> Animal, "newName" -> "Creature"),
          TestJson.obj("symbol" -> Animal, "newName" -> "Beast")
        )
      )
    )
    assert(batch("conflictCount").num > 0, batch.noSpaces)
    assert(batch("conflicts").arr.nonEmpty, batch.noSpaces)
    val single = call("rename_plan", TestJson.obj("symbol" -> Animal, "newName" -> "Creature"))
    val singleEdits = single("edits").arr.map(_.str).toSet
    val combinedEdits = batch("combinedEdits").arr.map(_.str).toSet
    assert(
      singleEdits.intersect(combinedEdits).isEmpty,
      "edits involved in a conflict must not appear in combinedEdits"
    )
  }

  test("method_signature is lean by default and structured only when detailed") {
    val lean = call("method_signature", TestJson.obj("symbol" -> Render))
    assertEquals(lean("signature").str, "def render[A](a: A)(implicit sh: Show[A]): String")
    assert(!lean.obj.contains("parameterLists"), "lean result must not expand parameter lists")

    val full = call("method_signature", TestJson.obj("symbol" -> Render, "detailed" -> true))
    assert(full.obj.contains("parameterLists"), full.noSpaces)
    assertEquals(full("parameterLists").arr.last("implicit").bool, true)
  }

  test("method_signature renders a val's signature from its term symbol (no def needed)") {
    // A caller pointing at an identifier with its SemanticDB symbol does not know (or care) whether
    // it was declared `def` or `val` — the tool must answer either (regression: the val symbol used
    // to be misdiagnosed as a file path and rejected with "file not indexed").
    val first = "com/github/mercurievv/scalasemantic/fixtures/OrderUses.first."
    val lean = call("method_signature", TestJson.obj("symbol" -> first))
    assertEquals(lean("signature").str, "val first: Order")
    assert(!lean.obj.contains("parameterLists"), "lean result must not expand parameter lists")

    val full = call("method_signature", TestJson.obj("symbol" -> first, "detailed" -> true))
    assertEquals(full("returnType").str, "Order")
    assert(!full.obj.contains("parameterLists"), full.noSpaces)
    assert(!full.obj.contains("typeParameters"), full.noSpaces)
  }

  test("an unresolved symbol argument is a tool error whose text is the plain message") {
    def errorText(args: Json): String =
      val resp = callResponse("method_signature", args).getOrElse(fail("no response"))
      assertEquals(resp("result")("isError").bool, true)
      resp("result")("content")(0)("text").str
    val missing = "com/github/mercurievv/scalasemantic/fixtures/NoSuchThing#"
    assertEquals(
      errorText(TestJson.obj("symbol" -> missing)),
      s"error: symbol not found in index: $missing"
    )
    assertEquals(
      errorText(TestJson.obj("symbol" -> Animal)),
      s"error: symbol is a type, not a method or value: $Animal"
    )
  }

  test("method_signature reports a type symbol as a type, not a method or value") {
    val resp = callResponse("method_signature", TestJson.obj("symbol" -> Animal))
      .getOrElse(fail("no response"))
    assertEquals(resp("result")("isError").bool, true)
    val text = resp("result")("content")(0)("text").str
    assert(text.contains("symbol is a type, not a method or value"), text)
    assert(!text.contains("file not indexed"), text)
  }

  test("method_signature reports a missing symbol as not found in the index, not as a file") {
    val missing = "com/github/mercurievv/scalasemantic/fixtures/NoSuchThing#"
    val resp = callResponse("method_signature", TestJson.obj("symbol" -> missing))
      .getOrElse(fail("no response"))
    assertEquals(resp("result")("isError").bool, true)
    val text = resp("result")("content")(0)("text").str
    assert(text.contains("symbol not found in index"), text)
    assert(!text.contains("file not indexed"), text)
  }

  test("find_overloads reports a val symbol as a term, not a method") {
    val first = "com/github/mercurievv/scalasemantic/fixtures/OrderUses.first."
    val resp = callResponse("find_overloads", TestJson.obj("symbol" -> first))
      .getOrElse(fail("no response"))
    assertEquals(resp("result")("isError").bool, true)
    val text = resp("result")("content")(0)("text").str
    assert(text.contains("symbol is a term"), text)
  }

  test("class_hierarchy reports a method symbol as a method, not a type") {
    val resp = callResponse("class_hierarchy", TestJson.obj("symbol" -> Render))
      .getOrElse(fail("no response"))
    assertEquals(resp("result")("isError").bool, true)
    val text = resp("result")("content")(0)("text").str
    assert(text.contains("symbol is a method, not a type"), text)
  }

  test("class_hierarchy reports known subtypes as display names by default") {
    val r = call("class_hierarchy", TestJson.obj("symbol" -> Animal))
    assertEquals(r("knownSubtypes").arr.map(_.str).toList, List("Dog", "Fish"))
  }

  test("class_hierarchy include selects sections and pathFilter scopes subtypes") {
    val full = call("class_hierarchy", TestJson.obj("symbol" -> Animal))
    assert(full.obj.contains("knownSubtypes"), full.noSpaces)

    val only =
      call(
        "class_hierarchy",
        TestJson.obj("symbol" -> Animal, "include" -> TestJson.arr("knownSubtypes"))
      )
    assert(!only.obj.contains("parents") && !only.obj.contains("linearization"), only.noSpaces)
    assertEquals(only("knownSubtypes").arr.map(_.str).toList, List("Dog", "Fish"))

    // Dog/Fish live under fixtures → a compat glob empties the list, dropping the section.
    val scoped =
      call("class_hierarchy", TestJson.obj("symbol" -> Animal, "pathFilter" -> "*compat*"))
    assert(!scoped.obj.contains("knownSubtypes"), scoped.noSpaces)
  }

  test("members include selects sections and pathFilter scopes members") {
    val full = call("members", TestJson.obj("symbol" -> Robot))
    assert(full.obj.contains("inherited"), full.noSpaces)

    val declOnly =
      call("members", TestJson.obj("symbol" -> Robot, "include" -> TestJson.arr("declared")))
    assert(!declOnly.obj.contains("inherited"), declOnly.noSpaces)

    val scoped = call("members", TestJson.obj("symbol" -> Robot, "pathFilter" -> "*compat*"))
    assert(!scoped.obj.contains("declared") && !scoped.obj.contains("inherited"), scoped.noSpaces)
  }

  // --- Task M: class-accepting tools also accept a file path -----------------

  private val SemanticIndexFile =
    "core/src/main/scala/com/github/mercurievv/scalasemantic/semanticdb/SemanticIndex.scala"
  private val SemanticIndexClass =
    "com/github/mercurievv/scalasemantic/semanticdb/SemanticIndex#"
  private val SampleFile =
    "analysis/src/test/scala/com/github/mercurievv/scalasemantic/fixtures/Sample.scala"

  test("members accepts a file path: a single-type file resolves to that type's members") {
    val bySymbol = call("members", TestJson.obj("symbol" -> SemanticIndexClass))
    val byFile = call("members", TestJson.obj("symbol" -> SemanticIndexFile))
    assertEquals(byFile("symbol").str, bySymbol("symbol").str)
    assertEquals(byFile("name").str, bySymbol("name").str)
    assertEquals(byFile("declared").arr.map(_.str).toSet, bySymbol("declared").arr.map(_.str).toSet)
  }

  test(
    "class_hierarchy accepts a file path: a single-type file resolves to that type's hierarchy"
  ) {
    val bySymbol = call("class_hierarchy", TestJson.obj("symbol" -> SemanticIndexClass))
    val byFile = call("class_hierarchy", TestJson.obj("symbol" -> SemanticIndexFile))
    assertEquals(byFile("symbol").str, bySymbol("symbol").str)
    assertEquals(byFile("name").str, bySymbol("name").str)
  }

  test("members/class_hierarchy on a multi-type file path return disambiguation candidates") {
    val members = call("members", TestJson.obj("symbol" -> SampleFile))
    assert(members.obj.contains("candidates"), members.noSpaces)
    assert(members("candidates").arr.map(_.str).contains(Animal), members.noSpaces)
    assert(members.obj.contains("note"), members.noSpaces)

    val hierarchy = call("class_hierarchy", TestJson.obj("symbol" -> SampleFile))
    assert(hierarchy.obj.contains("candidates"), hierarchy.noSpaces)
    assert(hierarchy("candidates").arr.map(_.str).contains(Animal), hierarchy.noSpaces)
  }

  test(
    "method_signature/find_overloads accept a file path; a multi-method file returns candidates"
  ) {
    val sig = call("method_signature", TestJson.obj("symbol" -> SampleFile))
    assert(sig.obj.contains("candidates"), sig.noSpaces)

    val overloads = call("find_overloads", TestJson.obj("symbol" -> SampleFile))
    assert(overloads.obj.contains("candidates"), overloads.noSpaces)
  }

  test("class_hierarchy/members error clearly on a value that is neither a symbol nor a file") {
    intercept[Exception](call("members", TestJson.obj("symbol" -> "not/a/real/path.scala")))
    intercept[Exception](call("class_hierarchy", TestJson.obj("symbol" -> "totally bogus input")))
  }

  test("resolve_implicits lists candidate givens for a type") {
    val r = call("resolve_implicits", TestJson.obj("type" -> Show))
    val types = r("candidates").arr.map(_("type").str).toSet
    assertEquals(types, Set("Show[Int]", "Show[List[A]]"))
  }

  test("call_path reports reachability and the method chain") {
    val a = "com/github/mercurievv/scalasemantic/fixtures/Calls.a()."
    val c = "com/github/mercurievv/scalasemantic/fixtures/Calls.c()."
    val r = call("call_path", TestJson.obj("from" -> a, "to" -> c))
    assertEquals(r("reachable").bool, true)
    assertEquals(r("path").arr.map(_.str).toList, List("a", "b", "c"))
  }

  test("process maps a request stream to responses, skipping blanks and notifications") {
    val in = Iterator(
      """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""",
      "",
      """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
      """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}"""
    )
    val out = McpServer.process(in, tools).toList
    // 4 lines in (one blank, one notification) → 2 responses out, with matching ids
    assertEquals(out.size, 2)
    assertEquals(TestJson.read(out(0))("id").num, 1.0)
    assertEquals(TestJson.read(out(1))("result")("tools").arr.size, 33)
  }

  // Since Task 8 a request is decoded into the typed `RpcRequest` envelope first, so a malformed
  // request that still carries an id is answered with -32600 instead of being dispatched.
  test("a request whose method is not a string is an invalid request (-32600), answered by id") {
    val r = McpServer
      .handle(TestJson.obj("jsonrpc" -> "2.0", "id" -> 9, "method" -> 5), tools)
      .getOrElse(fail("no response"))
    assertEquals(r("id").num, 9.0)
    assertEquals(r("error")("code").num.toInt, -32600)
  }

  test("a request without \"jsonrpc\" is an invalid request (-32600)") {
    val r = McpServer
      .handle(TestJson.obj("id" -> 3, "method" -> "tools/list"), tools)
      .getOrElse(fail("no response"))
    assertEquals(r("id").num, 3.0)
    assertEquals(r("error")("code").num.toInt, -32600)
  }

  test("a non-string tool name or resource uri is -32602 naming the parameter") {
    val badName = callResponseRaw("tools/call", TestJson.obj("name" -> 5))
    assertEquals(badName("error")("code").num.toInt, -32602)
    assertEquals(badName("error")("message").str, "name must be a string")
    val badUri = callResponseRaw("resources/read", TestJson.obj("uri" -> TestJson.arr()))
    assertEquals(badUri("error")("code").num.toInt, -32602)
    assertEquals(badUri("error")("message").str, "uri must be a string")
  }

  private def callResponseRaw(method: String, params: Json): Json =
    McpServer.handle(req(method, params), tools).getOrElse(fail("no response"))
