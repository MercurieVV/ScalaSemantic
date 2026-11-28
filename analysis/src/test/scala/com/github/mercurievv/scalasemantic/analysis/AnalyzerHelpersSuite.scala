package com.github.mercurievv.scalasemantic.analysis

import com.github.mercurievv.scalasemantic.analysis.implicits.ImplicitQueries
import com.github.mercurievv.scalasemantic.analysis.render.TypeRenderer
import com.github.mercurievv.scalasemantic.analysis.source.SourceText
import com.github.mercurievv.scalasemantic.analysis.source.SyntheticAnnotations
import com.github.mercurievv.scalasemantic.analysis.symbols.SymbolQueries
import com.github.mercurievv.scalasemantic.model.*
import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex

import scala.meta.internal.semanticdb as s

/** Unit tests for the stateless rendering/lookup/annotation helpers ([[implicits.ImplicitQueries]],
  * [[symbols.SymbolQueries]], [[source.SyntheticAnnotations]], [[source.SourceText]]). Most are
  * pure functions of hand-built SemanticDB protobufs (no on-disk index needed); `displayName` falls
  * back to a global symbol's last descriptor name, so fabricated symbols like `scala/Int#` render
  * as `Int`. A small in-memory index covers the few helpers that read symbol info. Registered in
  * stryker4s.conf so the printer/range/glob mutants are killed.
  */
class AnalyzerHelpersSuite extends munit.FunSuite:

  private val emptyIndex = SemanticIndex.fromRoots(Nil)
  private val h = ImplicitQueries(emptyIndex)
  private val sa = SyntheticAnnotations(emptyIndex)
  private val q = SymbolQueries(emptyIndex)
  private val tr = TypeRenderer(emptyIndex)

  private def ref(symbol: String, args: s.Type*): s.Type =
    s.TypeRef(s.Type.Empty, symbol, args.toList)
  private val IntT = ref("scala/Int#")

  // renderType (every constructor shape, arbitrary nesting), renderConstant (every constant
  // kind, arbitrary values), and renderMethod (type params/implicit lists/separators, arbitrary
  // names and arities) are now covered as properties in AnalyzerHelpersPropertySuite — the fixed
  // examples that used to live here enumerated exactly the constructor shapes those properties
  // now generate generatively.

  test("rangeContains is inclusive at start, exclusive at end"):
    val r = s.Range(1, 2, 3, 4)
    assert(q.rangeContains(r, 1, 2), "start boundary is contained")
    assert(q.rangeContains(r, 2, 9), "an interior line is contained")
    assert(q.rangeContains(r, 3, 3), "just before the end is contained")
    assert(!q.rangeContains(r, 1, 1), "before the start char is excluded")
    assert(!q.rangeContains(r, 0, 9), "an earlier line is excluded")
    assert(!q.rangeContains(r, 3, 4), "the end position itself is excluded")
    assert(!q.rangeContains(r, 4, 0), "a later line is excluded")

  // rangeSpan's line-dominant formula and non-negativity are now covered as properties in
  // AnalyzerHelpersPropertySuite over any well-formed range.

  // Kept as concrete examples (rather than folded into the general alreadyAscribed property in
  // AnalyzerHelpersPropertySuite): these exercise realistic Scala syntax shapes (a param list, a
  // type-param list) that a synthetic bracket/colon/equals generator wouldn't reliably produce.
  test("alreadyAscribed finds a top-level colon before the body's ="):
    assert(SourceText.alreadyAscribed("val x: Int = 1", 4), "explicit ascription")
    assert(!SourceText.alreadyAscribed("val x = 1", 4), "no ascription")
    assert(!SourceText.alreadyAscribed("def f(a: Int) = a", 4), "colon nested in () does not count")
    assert(SourceText.alreadyAscribed("def f[T]: T = x", 4), "colon after [] group counts")
    assert(!SourceText.alreadyAscribed("val x = 1", -1), "negative start")
    assert(!SourceText.alreadyAscribed("val x = 1", 99), "start past end")

    test("packageDotted and joinFqn"):
      assertEquals(q.packageDotted("com/foo/bar/"), "com.foo.bar")
      assertEquals(q.packageDotted(""), "")
      assertEquals(
        q.typeSymbolFqn("scala/collection/immutable/List#"),
        "scala.collection.immutable.List"
      )
      assertEquals(q.joinFqn("", "X"), "X")
      assertEquals(q.joinFqn("com.foo", "X"), "com.foo.X")

    test("stripComments blanks line and block comments but preserves strings"):
      val stripped = SourceText.stripComments(
        IndexedSeq(
          "/** docs */",
          "val x = 1 // trailing",
          """val url = "http://example.test/a//b"""",
          "val y = 'x'",
          "/* block",
          " still block */ val z = 2"
        )
      )
      assertEquals(stripped(0), "           ")
      assertEquals(stripped(1), "val x = 1            ")
      assertEquals(stripped(2), """val url = "http://example.test/a//b"""")
      assertEquals(stripped(3), "val y = 'x'")
      assertEquals(stripped(4), "        ")
      assertEquals(stripped(5), "              val z = 2")

  test("globMatcher: None keeps all; literal is substring; * is wildcard"):
    assert(SymbolQueries.globMatcher(None)("anything"))
    val fooGlob = SymbolQueries.globMatcher(Some("Foo"))
    assert(fooGlob("xFooy"))
    assert(!fooGlob("bar"))
    val abGlob = SymbolQueries.globMatcher(Some("a*b"))
    assert(abGlob("axxb"))
    assert(abGlob("ab"))
    assert(!abGlob("ba"))

  test("parentSymbol and notObject"):
    assertEquals(q.parentSymbol(IntT), Some("scala/Int#"))
    assertEquals(q.parentSymbol(s.SingleType(s.Type.Empty, "a/B.")), Some("a/B."))
    assertEquals(q.parentSymbol(s.Type.Empty), None)
    assert(h.notObject(IntT), "Int is not Object")
    assert(!h.notObject(ref("java/lang/Object#")), "Object is Object")

  test("isImplicit reads the IMPLICIT property bit"):
    def info(props: Int) =
      s.SymbolInformation(symbol = "a/x.", properties = props)
    assert(tr.isImplicit(info(s.SymbolInformation.Property.IMPLICIT.value)))
    assert(!tr.isImplicit(info(0)))
    assert(
      tr.isImplicit(info(s.SymbolInformation.Property.IMPLICIT.value | 1)),
      "bit set among others"
    )

  test("directParents reads a ClassSignature's parents; non-class is empty"):
    val cls = s.SymbolInformation(
      symbol = "a/Dog#",
      kind = s.SymbolInformation.Kind.CLASS,
      signature =
        s.ClassSignature(None, List(ref("a/Animal#"), ref("java/lang/Object#")), s.Type.Empty, None)
    )
    assertEquals(q.directParents(cls), List("a/Animal#", "java/lang/Object#"))
    val notClass = s.SymbolInformation(symbol = "a/x.", signature = s.NoSignature)
    assertEquals(q.directParents(notClass), Nil)

  // --- helpers that read a small in-memory index ---------------------------

  private def sigInfo(
      symbol: String,
      kind: s.SymbolInformation.Kind,
      displayName: String,
      signature: s.Signature = s.NoSignature
  ): s.SymbolInformation =
    s.SymbolInformation(
      symbol = symbol,
      kind = kind,
      displayName = displayName,
      signature = signature
    )

  private val dogInfo = sigInfo(
    "a/Dog#",
    s.SymbolInformation.Kind.CLASS,
    "Dog",
    s.ClassSignature(None, List(ref("a/Animal#")), s.Type.Empty, None)
  )
  private val animalInfo = sigInfo("a/Animal#", s.SymbolInformation.Kind.CLASS, "Animal")
  private val initInfo = sigInfo("a/Dog#`<init>`().", s.SymbolInformation.Kind.METHOD, "<init>")
  private val fieldInfo = sigInfo("a/Dog#x.", s.SymbolInformation.Kind.FIELD, "x")
  private val hiddenInfo = sigInfo("a/Dog#h.", s.SymbolInformation.Kind.PARAMETER, "h")
  private val idx =
    new SemanticIndex(
      Vector(
        s.TextDocument(
          uri = "a.scala",
          symbols = Vector(dogInfo, animalInfo, initInfo, fieldInfo, hiddenInfo)
        )
      )
    )
  private val hi = SyntheticAnnotations(idx)
  private val qi = SymbolQueries(idx)

  test("includeInOutline keeps named class/field, drops <init> and non-outline kinds"):
    assert(hi.includeInOutline("a/Dog#"), "class")
    assert(hi.includeInOutline("a/Dog#x."), "field")
    assert(!hi.includeInOutline("a/Dog#`<init>`()."), "constructor excluded by name")
    assert(!hi.includeInOutline("a/Dog#h."), "parameter kind excluded")
    assert(!hi.includeInOutline("a/Missing#"), "unknown symbol excluded")

  test("kindName returns the kind or UNKNOWN"):
    assertEquals(qi.kindName("a/Dog#"), SymbolKind.Class)
    assertEquals(qi.kindName("a/Missing#"), SymbolKind.Unknown)

  test("linearize and knownSubtypes walk the parent relation"):
    assertEquals(qi.linearize("a/Dog#"), List("a/Animal#"))
    assertEquals(qi.knownSubtypes("a/Animal#"), List("a/Dog#"))
    assertEquals(qi.directParents(dogInfo), List("a/Animal#"))

  // --- more alreadyAscribed / rangeContains boundaries ----------------------

  test("alreadyAscribed: no-colon line, '=' before ':', and a zero start"):
    assert(
      !SourceText.alreadyAscribed("val x", 0),
      "scanned to end with no colon/equals -> not ascribed"
    )
    assert(
      !SourceText.alreadyAscribed("a = b: c", 0),
      "a top-level '=' stops the scan before the later ':'"
    )
    assert(
      SourceText.alreadyAscribed("x: Int", 0),
      "a colon at start position counts (nameStart == 0)"
    )

  test("rangeContains: a char past the start on the start line, before the end, is inside"):
    val r = s.Range(1, 2, 3, 4)
    assert(q.rangeContains(r, 1, 5), "same line as start, char beyond startCharacter -> contained")

  // --- localTypeText --------------------------------------------------------

  test("localTypeText renders the type, or '?' when SemanticDB recorded none"):
    val typed = sigInfo("local0", s.SymbolInformation.Kind.LOCAL, "a", s.ValueSignature(IntT))
    val untyped = sigInfo("local1", s.SymbolInformation.Kind.LOCAL, "b", s.NoSignature)
    val lh = TypeRenderer(
      new SemanticIndex(Vector(s.TextDocument(uri = "l.scala", symbols = Vector(typed, untyped)))),
      Map("local0" -> typed, "local1" -> untyped)
    )
    assertEquals(lh.localTypeText("local0"), "Int")
    assertEquals(lh.localTypeText("local1"), "?", "an unascribed local has no recorded type")

  test("a local resolves against its own document, never another file's same-numbered local"):
    // Local ids restart in every file: `local0` here is a String, in other.scala an Int. The
    // index-wide table keeps one of them; reading a note's type from it gave a wrong `: Int`.
    val mine = sigInfo(
      "local0",
      s.SymbolInformation.Kind.LOCAL,
      "name",
      s.ValueSignature(ref("scala/Predef.String#"))
    )
    val theirs = sigInfo("local0", s.SymbolInformation.Kind.LOCAL, "n", s.ValueSignature(IntT))
    val index = new SemanticIndex(
      Vector(
        s.TextDocument(uri = "mine.scala", symbols = Vector(mine)),
        s.TextDocument(uri = "other.scala", symbols = Vector(theirs))
      )
    )
    assertEquals(TypeRenderer(index, Map("local0" -> mine)).localTypeText("local0"), "String")
    assertEquals(
      TypeRenderer(index).localTypeText("local0"),
      "?",
      "without the document's locals, a local has no type rather than another file's"
    )

  // --- renderTree: an inserted `.apply` --------------------------------------

  private def insertedApply(end: Int): s.ApplyTree =
    s.ApplyTree(
      s.IdTree("scala/Function1#apply()."),
      Seq(s.OriginalTree(Some(s.Range(0, 0, 0, end))))
    )

  test("renderTree keeps the receiver of a compiler-inserted .apply"):
    // Scala 3 records `xs.lift(2)` as `apply(<xs.lift(2)>)`; rendering only the argument list
    // gave `apply(2)` and dropped `xs.lift`.
    val src = "xs.lift(2)"
    assertEquals(sa.renderTree(insertedApply(src.length), Vector(src)), "xs.lift.apply(2)")

  test("renderTree renders nothing for an inserted .apply whose original is not a plain call"):
    val src = """s"entry (it may not compile)""""
    assertEquals(sa.renderTree(insertedApply(src.length), Vector(src)), "")

  // --- linearize de-duplicates a diamond ------------------------------------

  test("linearize de-duplicates a diamond (a shared ancestor appears once)"):
    def cls(sym: String, display: String, parents: String*) =
      sigInfo(
        sym,
        s.SymbolInformation.Kind.CLASS,
        display,
        s.ClassSignature(None, parents.toList.map(ref(_)), s.Type.Empty, None)
      )
    // A extends B, C ; B extends D ; C extends D — D is reachable two ways.
    val dia = new SemanticIndex(
      Vector(
        s.TextDocument(
          uri = "d.scala",
          symbols = Vector(
            cls("d/A#", "A", "d/B#", "d/C#"),
            cls("d/B#", "B", "d/D#"),
            cls("d/C#", "C", "d/D#"),
            cls("d/D#", "D")
          )
        )
      )
    )
    val lin = SymbolQueries(dia).linearize("d/A#")
    assertEquals(lin.distinct, lin, s"no duplicate ancestors: $lin")
    assertEquals(lin.toSet, Set("d/B#", "d/C#", "d/D#"))

  // --- implicitsProducing ---------------------------------------------------
  //
  // isGivenDefinition's implicit-bit-AND-kind law is now covered as a property in
  // AnalyzerHelpersPropertySuite, over every SymbolInformation.Kind.

  test("implicitsProducing returns only givens whose produced type matches"):
    val IMPL = s.SymbolInformation.Property.IMPLICIT.value
    val inst = sigInfo(
      "g/inst.",
      s.SymbolInformation.Kind.OBJECT,
      "inst",
      s.ClassSignature(None, List(ref("g/T#"), ref("java/lang/Object#")), s.Type.Empty, None)
    ).copy(properties = IMPL)
    // a plain (non-implicit) class that also "extends" T — must NOT be reported as a producer.
    val plain = sigInfo(
      "g/Plain#",
      s.SymbolInformation.Kind.CLASS,
      "Plain",
      s.ClassSignature(None, List(ref("g/T#")), s.Type.Empty, None)
    )
    val tpe = sigInfo("g/T#", s.SymbolInformation.Kind.TRAIT, "T")
    val gh = ImplicitQueries(
      new SemanticIndex(
        Vector(s.TextDocument(uri = "g.scala", symbols = Vector(inst, plain, tpe)))
      )
    )
    assertEquals(gh.implicitsProducing("g/T#").map(_.symbol), List("g/inst."))

  test("producedType unwraps the synthetic self-class of a `given ... with`"):
    val IMPL = s.SymbolInformation.Property.IMPLICIT.value
    // given def `foo` whose result is the synthetic self-class `foo#`, which extends Show.
    val givenDef = sigInfo(
      "gw/foo().",
      s.SymbolInformation.Kind.METHOD,
      "foo",
      s.MethodSignature(None, Nil, ref("gw/foo#"))
    ).copy(properties = IMPL)
    val selfClass = sigInfo(
      "gw/foo#",
      s.SymbolInformation.Kind.CLASS,
      "foo", // same display name as the given -> recognised as the self-class
      s.ClassSignature(None, List(ref("gw/Show#"), ref("java/lang/Object#")), s.Type.Empty, None)
    )
    val show = sigInfo("gw/Show#", s.SymbolInformation.Kind.TRAIT, "Show")
    val wh = ImplicitQueries(
      new SemanticIndex(
        Vector(s.TextDocument(uri = "gw.scala", symbols = Vector(givenDef, selfClass, show)))
      )
    )
    // the produced type is the interface Show, not the synthetic self-class foo
    assertEquals(q.parentSymbol(wh.producedType(givenDef)), Some("gw/Show#"))
    assertEquals(wh.implicitsProducing("gw/Show#").map(_.symbol), List("gw/foo()."))

  // --- renderTypeSignature ---------------------------------------------------

  private def typeParam(name: String): s.SymbolInformation =
    sigInfo(s"tp/$name#", s.SymbolInformation.Kind.TYPE_PARAMETER, name)
  private def typeSig(
      lo: s.Type,
      hi: s.Type,
      tparams: List[s.SymbolInformation] = Nil
  ): s.TypeSignature =
    s.TypeSignature(
      typeParameters = if tparams.isEmpty then None else Some(s.Scope(hardlinks = tparams)),
      lowerBound = lo,
      upperBound = hi
    )
  private val NothingT = ref("scala/Nothing#")
  private val AnyT = ref("scala/Any#")

  test("renderTypeSignature: transparent alias renders as '= RHS'"):
    assertEquals(tr.renderTypeSignature(typeSig(lo = IntT, hi = IntT)), "= Int")

  test("renderTypeSignature: both bounds trivial (Nothing/Any) falls back to explicit form"):
    assertEquals(tr.renderTypeSignature(typeSig(lo = NothingT, hi = AnyT)), ">: Nothing <: Any")

  test("renderTypeSignature: non-trivial lower bound only renders '>: Lo'"):
    val loSym = ref("a/Lo#")
    assertEquals(tr.renderTypeSignature(typeSig(lo = loSym, hi = AnyT)), ">: Lo")

  test("renderTypeSignature: non-trivial upper bound only renders '<: Hi'"):
    val hiSym = ref("a/Hi#")
    assertEquals(tr.renderTypeSignature(typeSig(lo = NothingT, hi = hiSym)), "<: Hi")

  test("renderTypeSignature: distinct non-trivial bounds render both, space-separated"):
    val loSym = ref("a/Lo#")
    val hiSym = ref("a/Hi#")
    assertEquals(tr.renderTypeSignature(typeSig(lo = loSym, hi = hiSym)), ">: Lo <: Hi")

  test("renderTypeSignature: type parameters render as a bracketed prefix"):
    val rendered = tr.renderTypeSignature(
      typeSig(lo = NothingT, hi = AnyT, tparams = List(typeParam("T")))
    )
    assertEquals(rendered, "[T] >: Nothing <: Any")

  // --- originalText: splicing inferred type args back into the source slice --------------------

  private val TotalLine = """  val total = sizes(List("a", "bb", "ccc")).sum"""
  private val TotalLines = IndexedSeq(TotalLine)

  /** The whole `sizes(…).sum` expression: chars 14..47 of [[TotalLine]]. */
  private val TotalRange = Some(s.Range(0, 14, 0, 47))

  test("originalText splices one type application at the end of its range"):
    val typeApps = Map((0, 20, 24) -> ".apply[String]") // the `List` qualifier
    assertEquals(
      sa.originalText(TotalRange, TotalLines, typeApps),
      """sizes(List.apply[String]("a", "bb", "ccc")).sum"""
    )

  /** Two type applications where one range ENCLOSES the other: `sizes(…).sum[Int]` starts before
    * `List.apply[String]` but ends after it. Splicing is done at `end`, so ordering the fold by
    * start put the inner splice first and shifted the outer index 14 characters to the left —
    * landing `[Int]` inside a string literal (`"bb[Int]"`) and yielding text that is neither valid
    * Scala nor true. Ordering by end keeps every index valid.
    */
  test("originalText keeps both splices on their marks when one range encloses the other"):
    val typeApps = Map(
      (0, 14, 47) -> "[Int]", // the enclosing `sizes(…).sum`
      (0, 20, 24) -> ".apply[String]" // the nested `List`
    )
    assertEquals(
      sa.originalText(TotalRange, TotalLines, typeApps),
      """sizes(List.apply[String]("a", "bb", "ccc")).sum[Int]"""
    )

  test("originalText ignores a type application whose range escapes the slice"):
    val typeApps = Map((0, 20, 99) -> ".apply[String]")
    assertEquals(sa.originalText(TotalRange, TotalLines, typeApps), TotalLine.slice(14, 47))

  test("originalText is empty for a multi-line or absent range"):
    assertEquals(sa.originalText(Some(s.Range(0, 1, 1, 2)), TotalLines, Map.empty), "")
    assertEquals(sa.originalText(None, TotalLines, Map.empty), "")

  test("editDistanceWithin reports the distance, not just the verdict"):
    assertEquals(SymbolQueries.editDistanceWithin("trim", "trimm", 2), Some(1))
    assertEquals(SymbolQueries.editDistanceWithin("Symbol", "symbolz", 2), Some(2))
    assertEquals(SymbolQueries.editDistanceWithin("trim", "wholly", 2), None)
    // Equal names are distance 0; the length prefilter must not reject an exact match.
    assertEquals(SymbolQueries.editDistanceWithin("trim", "trim", 2), Some(0))
    // Distance 3 (three substitutions) is past the bound even at equal length.
    assertEquals(SymbolQueries.editDistanceWithin("abcdef", "abcxyz", 2), None)

  test("the charMask prefilter never rejects a real near-miss"):
    // It is a necessary condition only — it may admit something the DP then rejects, but it must
    // never reject a pair the DP would have accepted, or a suggestion would silently go missing.
    val words = List("trim", "trimm", "symbol", "symbolz", "Symbol", "label", "labell", "nope")
    for a <- words; b <- words if SymbolQueries.editDistanceWithin(a, b, 2).isDefined do
      assert(
        SymbolQueries.maskWithin(SymbolQueries.charMask(a), SymbolQueries.charMask(b), 2),
        s"$a / $b"
      )

  // --- #353: higher-kinded type arguments --------------------------------------------------------

  private def lambda(params: (String, String)*)(body: s.Type): s.Type =
    s.LambdaType(
      Some(
        s.Scope(hardlinks =
          params.map((sym, name) => s.SymbolInformation(symbol = sym, displayName = name))
        )
      ),
      body
    )

  test("renderType: a type lambda that only eta-expands a constructor renders as the constructor"):
    // `Console.make[IO]`: SemanticDB records the `IO` passed for `F[_]` as `[A] =>> IO[A]`.
    val io = lambda("[A]" -> "A")(ref("cats/effect/IO#", ref("[A]")))
    assertEquals(tr.renderType(io), "IO")
    assertEquals(tr.renderType(ref("cats/effect/std/Console#", io)), "Console[IO]")

  test("renderType: a partially applied constructor keeps its lambda, never an empty slot"):
    val resourceIO =
      lambda("[A]" -> "A")(ref("cats/effect/kernel/Resource#", ref("cats/effect/IO#"), ref("[A]")))
    assertEquals(tr.renderType(resourceIO), "[A] =>> Resource[IO, A]")
    assertEquals(
      tr.renderType(
        ref("cats/effect/kernel/Outcome#", resourceIO, ref("java/lang/Throwable#"), IntT)
      ),
      "Outcome[[A] =>> Resource[IO, A], Throwable, Int]"
    )

  test("renderType: a lambda whose arguments are not its parameters in order is not a constructor"):
    val flipped = lambda("[A]" -> "A", "[B]" -> "B")(ref("scala/Tuple2#", ref("[B]"), ref("[A]")))
    assertEquals(tr.renderType(flipped), "[A, B] =>> Tuple2[B, A]")

  // --- #354: ascriptions on a later line of the signature -----------------------------------------

  test("ascribedInSignature follows an open parameter list to the ascription on a later line"):
    val lines = IndexedSeq(
      "  def serve(",
      "      root: Path,",
      "      log: Logger",
      "  ): Unit =",
      "    run()"
    )
    assert(SourceText.ascribedInSignature(lines, 0, 6))

  test("ascribedInSignature: a multi-line signature without an ascription is not ascribed"):
    val lines = IndexedSeq("  def serve(", "      root: Path", "  ) =", "    run(root)")
    assert(!SourceText.ascribedInSignature(lines, 0, 6))

  test("ascribedInSignature: type parameters spanning lines, then the result type"):
    val lines = IndexedSeq("def f[", "    A: Show", "](a: A): String = a.show")
    assert(SourceText.ascribedInSignature(lines, 0, 4))

  test("ascribedInSignature ends the signature at a line that closes every group"):
    // The body's `:` on the next line is not the definition's ascription.
    val lines = IndexedSeq("val x =", "  y: Int")
    assert(!SourceText.ascribedInSignature(lines, 0, 4))
    assert(!SourceText.ascribedInSignature(IndexedSeq("def f(a: Int) // a: note"), 0, 4))

  test("ascribedInSignature agrees with alreadyAscribed on a one-line signature"):
    for line <- List("val x: Int = 1", "val x = 1", "def f(a: Int) = a", "def f[T]: T = x") do
      assertEquals(
        SourceText.ascribedInSignature(IndexedSeq(line), 0, 4),
        SourceText.alreadyAscribed(line, 4),
        line
      )
