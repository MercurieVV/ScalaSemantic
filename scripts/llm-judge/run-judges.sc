#!/usr/bin/env scala-cli
//> using scala 3.8.4
//> using dep com.lihaoyi::os-lib:0.11.10
//> using dep com.lihaoyi::upickle:4.4.3

// LLM-judge harness (J1-J6 from docs/superpowers/specs/2026-11-27-modularity-typelevel-refactor-design.md).
//   scala-cli run scripts/llm-judge/run-judges.sc -- --label baseline [--judges claude,gemini] [--runs 3]
//     [--files N] [--modules N] [--questions N] [--parallel N] [--skip-nav]
// Run from the repo root. Writes reports/llm-judge/<label>.json:
//   {<judge>: {<J1..J5>: {<item>: {median, runs, discarded, errors}}}, navigation: {<judge>: [{id, correct, toolCalls, tokens}]}}
// Judges: claude = "claude -p" (claude-sonnet-5-5); gemini = "agy -p" (Gemini only).
// An unavailable judge is skipped gracefully (recorded under _meta.skipped).

import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.util.Try

val ClaudeModel = "claude-sonnet-5-5"
val GeminiModel = "gemini-3.8-flash-medium"
val CallTimeoutMs = 900000

final case class Cfg(
    label: String,
    judges: List[String],
    runs: Int,
    files: Option[Int],
    modules: Option[Int],
    questions: Option[Int],
    parallel: Int,
    skipNav: Boolean,
    only: Option[Set[String]]
)

def parseArgs(args: List[String], c: Cfg): Cfg = args match
  case "--label" :: v :: t  => parseArgs(t, c.copy(label = v))
  case "--judges" :: v :: t =>
    parseArgs(t, c.copy(judges = v.split(',').toList.map(_.trim).filter(_.nonEmpty)))
  case "--runs" :: v :: t      => parseArgs(t, c.copy(runs = v.toInt))
  case "--files" :: v :: t     => parseArgs(t, c.copy(files = Some(v.toInt)))
  case "--modules" :: v :: t   => parseArgs(t, c.copy(modules = Some(v.toInt)))
  case "--questions" :: v :: t => parseArgs(t, c.copy(questions = Some(v.toInt)))
  case "--parallel" :: v :: t  => parseArgs(t, c.copy(parallel = v.toInt))
  case "--skip-nav" :: t       => parseArgs(t, c.copy(skipNav = true))
  case "--only" :: v :: t      =>
    parseArgs(
      t,
      c.copy(only = Some(v.split(',').toSet))
    ) // e.g. J4,J5,J6: rerun just those, merged into <label>.json
  case Nil        => c
  case other :: _ =>
    System.err.println(s"unknown or incomplete argument: $other")
    sys.exit(2)

val cfg = parseArgs(
  args.toList,
  Cfg("baseline", List("claude", "gemini"), 3, None, None, None, 6, false, None)
)

val root = os.pwd
val dir = root / "scripts" / "llm-judge"
val scratch = os.temp.dir(prefix = "llm-judge-")

// ---------------------------------------------------------------- judges

final case class Reply(text: String, tokens: Int, toolCalls: Int)

final case class Judge(
    name: String,
    ask: String => Either[String, Reply],
    nav: String => Either[String, Reply]
)

def numOf(o: ujson.Value, k: String): Int =
  o.objOpt.flatMap(_.get(k)).flatMap(_.numOpt).map(_.toInt).getOrElse(0)

def claudeTokens(u: ujson.Value): Int =
  List("input_tokens", "output_tokens", "cache_creation_input_tokens", "cache_read_input_tokens")
    .map(numOf(u, _))
    .sum

def runProc(cmd: Seq[String], cwd: os.Path, stdin: String): Either[String, String] =
  Try(
    os.proc(cmd)
      .call(cwd = cwd, stdin = stdin, check = false, stderr = os.Pipe, timeout = CallTimeoutMs)
  ).toEither.left
    .map(e => s"exec failed: ${e.getMessage}")
    .flatMap(r =>
      Either.cond(r.exitCode == 0, r.out.text(), s"exit ${r.exitCode}: ${r.err.text().take(300)}")
    )

def isType(e: ujson.Value, t: String): Boolean =
  e.objOpt.flatMap(_.get("type")).exists(_.strOpt.contains(t))

def claudeAsk(prompt: String): Either[String, Reply] =
  for
    out <- runProc(
      Seq(
        "claude",
        "-p",
        "--output-format",
        "json",
        "--model",
        ClaudeModel,
        "--tools",
        "",
        "--strict-mcp-config",
        "--no-session-persistence",
        "--disable-slash-commands"
      ),
      scratch,
      prompt
    )
    j <- Try(ujson.read(out)).toEither.left.map(e => s"bad envelope: ${e.getMessage}")
    _ <- Either.cond(
      !j.obj.get("is_error").exists(_.boolOpt.contains(true)),
      (),
      s"claude is_error: ${out.take(200)}"
    )
    text <- j.obj.get("result").flatMap(_.strOpt).toRight("no result field")
  yield Reply(text, claudeTokens(j.obj.getOrElse("usage", ujson.Obj())), 0)

val mcpConfig: os.Path =
  val p = scratch / "mcp.json"
  os.write(
    p,
    ujson.write(
      ujson.Obj(
        "mcpServers" -> ujson.Obj(
          "scala-semantic" -> ujson.Obj(
            "command" -> (sys.env.getOrElse("HOME", "") + "/.local/bin/scalasemantic-mcp.sh"),
            "args" -> ujson.Arr(root.toString)
          )
        )
      )
    )
  )
  p

def claudeNav(prompt: String): Either[String, Reply] =
  for
    out <- runProc(
      Seq(
        "claude",
        "-p",
        "--output-format",
        "stream-json",
        "--verbose",
        "--model",
        ClaudeModel,
        "--tools",
        "",
        "--mcp-config",
        mcpConfig.toString,
        "--strict-mcp-config",
        "--allowedTools",
        "mcp__scala-semantic",
        "--permission-mode",
        "bypassPermissions",
        "--no-session-persistence",
        "--disable-slash-commands",
        "--max-budget-usd",
        "2"
      ),
      root,
      prompt
    )
    events = out.linesIterator.flatMap(l => Try(ujson.read(l)).toOption).toVector
    calls = events
      .filter(isType(_, "assistant"))
      .flatMap(e => Try(e("message")("content").arr.toVector).getOrElse(Vector.empty))
      .count(isType(_, "tool_use"))
    fin <- events.reverseIterator.find(isType(_, "result")).toRight("no result event")
    text <- fin.obj.get("result").flatMap(_.strOpt).toRight("no result text")
  yield Reply(text, claudeTokens(fin.obj.getOrElse("usage", ujson.Obj())), calls)

def statusOf(r: ujson.Value): String = r.obj.get("status").flatMap(_.strOpt).getOrElse("?")

def agyRun(prompt: String, cwd: os.Path): Either[String, Reply] =
  for
    out <- runProc(
      Seq(
        "agy",
        "-p",
        prompt,
        "--output-format",
        "stream-json",
        "--model",
        GeminiModel,
        "--dangerously-skip-permissions"
      ),
      cwd,
      ""
    )
    events = out.linesIterator.flatMap(l => Try(ujson.read(l)).toOption).toVector
    calls = events.count { e =>
      e.obj
        .get("step_update")
        .exists(u =>
          u.obj.get("state").exists(_.strOpt.contains("DONE")) &&
            !u.obj.get("step_type").flatMap(_.strOpt).exists(Set("user_input", "agent_response"))
        )
    }
    fin <- events.reverseIterator
      .find(_.obj.get("event").exists(_.strOpt.contains("result")))
      .toRight("no result event")
    r = fin.obj("result")
    _ <- Either.cond(
      r.obj.get("status").exists(_.strOpt.contains("SUCCESS")),
      (),
      s"agy status: ${statusOf(r)}"
    )
    text <- r.obj.get("response").flatMap(_.strOpt).toRight("no response")
  yield Reply(text, numOf(r.obj.getOrElse("usage", ujson.Obj()), "total_tokens"), calls)

def available(bin: String): Boolean =
  Try(os.proc("which", bin).call(check = false).exitCode == 0).getOrElse(false)

// agy auth probe: a trivial prompt must succeed, else the judge is skipped.
def agyUsable: Boolean =
  available("agy") && agyRun("Reply with the single word ok.", scratch).isRight

val allJudges: Map[String, () => Option[Judge]] = Map(
  "claude" -> (() => Option.when(available("claude"))(Judge("claude", claudeAsk, claudeNav))),
  "gemini" -> (() =>
    Option.when(agyUsable)(Judge("gemini", p => agyRun(p, scratch), p => agyRun(p, root)))
  )
)

// ---------------------------------------------------------------- prompts + validation

final case class FileItem(path: String, module: String)
final case class ModuleItem(name: String, deps: List[String])

val sampleJson = ujson.read(os.read(dir / "sample.json"))
val files = sampleJson("files").arr.toList
  .map(f => FileItem(f("path").str, f("module").str))
  .take(cfg.files.getOrElse(Int.MaxValue))
val modules = sampleJson("modules").arr.toList
  .map(m => ModuleItem(m("name").str, m("deps").arr.toList.map(_.str)))
  .take(cfg.modules.getOrElse(Int.MaxValue))

def prompt(id: String): String =
  os.read(
    dir / "prompts" / os.list(dir / "prompts").map(_.last).filter(_.startsWith(id + "-")).head
  )

def numbered(p: String): String =
  os.read.lines(root / os.RelPath(p)).zipWithIndex.map((l, i) => s"${i + 1}| $l").mkString("\n")

val lineNote =
  "\n(Source lines are prefixed with 'N| ' - cite those N values as line numbers. Answer from the text below only; do not use tools. Reply with the JSON object only.)\n"

def contextOf(j1: String): String = j1.take(j1.indexOf("Score 1-5"))

def filePrompt(id: String, f: FileItem): String =
  val j1 = prompt("J1")
  val ctx = contextOf(j1)
    .replace("<path>", f.path)
    .replace("<module>", f.module)
    .replace("<source>", numbered(f.path))
  id match
    case "J1"        => ctx + j1.drop(j1.indexOf("Score 1-5")) + lineNote
    case "J2" | "J3" => ctx + prompt(id) + lineNote
    case _           =>
      prompt(id) + "\nFile: " + f.path + "  Module: " + f.module + "\n" + numbered(
        f.path
      ) + lineNote

val declRe =
  """^\s*(?:(?:final|sealed|abstract|case|opaque|inline|implicit|transparent|open)\s+)*(?:def|class|object|trait|enum|type|given|val)\s.*""".r

def mainSources(module: String): List[os.Path] =
  Try(os.walk(root / os.RelPath(module) / "src" / "main").filter(_.ext == "scala").sorted.toList)
    .getOrElse(Nil)

def depNames(m: ModuleItem): String = m.deps.mkString(",")

def modulePrompt(m: ModuleItem): String =
  val body = mainSources(m.name)
    .map(p => s"// ===== ${p.relativeTo(root)} =====\n" + numbered(p.relativeTo(root).toString))
    .mkString("\n\n")
  val sigs = m.deps
    .flatMap(d =>
      mainSources(d).flatMap(p =>
        os.read.lines(p).zipWithIndex.collect {
          case (l, i) if declRe.matches(l) && !l.contains("private ") =>
            s"${p.relativeTo(root)}:${i + 1}: ${l.trim}"
        }
      )
    )
    .mkString("\n")
  prompt("J4").replace("<module>", m.name) + lineNote +
    s"\n## Main sources of module ${m.name}\n$body\n\n## Public signatures of dependencies (${depNames(m)})\n$sigs\n"

def extractJson(t: String): Option[ujson.Obj] =
  val s = t.indexOf('{')
  val e = t.lastIndexOf('}')
  if s < 0 || e < s then None
  else Try(ujson.read(t.substring(s, e + 1))).toOption.collect { case o: ujson.Obj => o }

def nonBlank(v: ujson.Value): Boolean =
  v.strOpt.exists(_.trim.nonEmpty) || v.numOpt.isDefined || v.arrOpt.exists(_.nonEmpty)

def cites(o: ujson.Obj, arrKey: String, keys: String*): Boolean =
  o.obj
    .get(arrKey)
    .flatMap(_.arrOpt)
    .exists(a =>
      a.nonEmpty && a.forall(x => keys.exists(k => x.objOpt.exists(_.get(k).exists(nonBlank))))
    )

// Discard a run whose JSON lacks its evidence / lines fields.
def valid(id: String, o: ujson.Obj): Boolean =
  val score = o.obj.get("score").flatMap(_.numOpt)
  val inRange = score.exists(s => s >= 1 && s <= 5)
  val top = score.contains(5.0)
  inRange && (id match
    case "J1" => o.obj.get("evidence").exists(nonBlank)
    case "J2" =>
      o.obj.get("evidence").exists(nonBlank) && (top || cites(o, "mixedFunctions", "lines"))
    case "J3" => top || cites(o, "findings", "lines")
    case "J4" => top || cites(o, "duplicates", "sites")
    case "J5" =>
      o.obj.get("oneLineSummary").exists(nonBlank) && (top || cites(o, "unclear", "line"))
    case _ => false)

def median(xs: Vector[Double]): Option[Double] =
  val s = xs.sorted
  if s.isEmpty then None
  else Some(if s.size % 2 == 1 then s(s.size / 2) else (s(s.size / 2 - 1) + s(s.size / 2)) / 2)

// ---------------------------------------------------------------- execution

given ec: ExecutionContext =
  ExecutionContext.fromExecutor(Executors.newFixedThreadPool(cfg.parallel))
val done = new AtomicInteger(0)

def tick(): Unit =
  val n = done.incrementAndGet()
  if n % 10 == 0 then System.err.println(s"[llm-judge] $n calls done")

final case class Task(judge: Judge, id: String, item: String, build: () => String)
final case class Outcome(judge: String, id: String, item: String, result: Either[String, ujson.Obj])

def runTask(t: Task): Future[Outcome] = Future {
  val r = t.judge
    .ask(t.build())
    .flatMap(rep =>
      extractJson(rep.text)
        .toRight(s"no JSON in reply: ${rep.text.take(120)}")
        .flatMap(o =>
          Either
            .cond(valid(t.id, o), o, s"discarded (missing evidence/lines): ${rep.text.take(120)}")
        )
    )
  tick()
  Outcome(t.judge.name, t.id, t.item, r)
}

def scoreJson(os: Vector[Outcome]): ujson.Obj =
  val good = os.collect { case Outcome(_, _, _, Right(o)) => o }
  val errs = os.collect { case Outcome(_, _, _, Left(e)) => e }
  ujson.Obj(
    "median" -> median(good.flatMap(_.obj.get("score").flatMap(_.numOpt)))
      .map(ujson.Num(_))
      .getOrElse(ujson.Null),
    "runs" -> ujson.Arr.from(good),
    "discarded" -> errs.size,
    "errors" -> ujson.Arr.from(errs.take(3).map(ujson.Str(_)))
  )

// J6
final case class Question(
    id: String,
    question: String,
    expectedFiles: List[String],
    expectedSymbols: List[String]
)
val questions = ujson
  .read(os.read(dir / "navigation-questions.json"))
  .arr
  .toList
  .map(q =>
    Question(
      q("id").str,
      q("question").str,
      q("expectedFiles").arr.toList.map(_.str),
      q("expectedSymbols").arr.toList.map(_.str)
    )
  )
  .take(cfg.questions.getOrElse(Int.MaxValue))

def pathPart(s: String): String = s.replaceAll(":\\d+(?::\\d+)?$", "")

def navPrompt(q: Question): String =
  prompt("J6").replace("<q>", q.question) +
    "\nRead-only: do not modify any file. Do not read anything under scripts/llm-judge, reports/, docs/superpowers or .superpowers.\n"

// Correct = every expected file path is cited AND every expected symbol appears in the answer.
def correct(q: Question, text: String): Boolean =
  val answerFiles = extractJson(text)
    .flatMap(_.obj.get("files"))
    .flatMap(_.arrOpt)
    .toList
    .flatten
    .flatMap(_.strOpt)
    .map(pathPart)
  val filesOk = q.expectedFiles
    .map(pathPart)
    .forall(e => answerFiles.exists(a => a == e || a.endsWith(e) || e.endsWith(a)))
  // every expectedSymbols entry ("a|b" = any of) must appear in the answer text or cited locations
  val symbolsOk = q.expectedSymbols.forall(s => s.split('|').exists(text.contains))
  filesOk && symbolsOk

def navTask(j: Judge, q: Question): Future[ujson.Obj] = Future {
  val r = j.nav(navPrompt(q))
  tick()
  r match
    case Right(rep) =>
      ujson.Obj(
        "id" -> q.id,
        "correct" -> correct(q, rep.text),
        "toolCalls" -> rep.toolCalls,
        "tokens" -> rep.tokens,
        "answer" -> rep.text.take(1500)
      )
    case Left(e) =>
      ujson.Obj(
        "id" -> q.id,
        "correct" -> false,
        "toolCalls" -> 0,
        "tokens" -> 0,
        "error" -> e.take(200)
      )
}

def await[A](f: Future[A]): A = Await.result(f, 3.hours)

val (usable, skipped) =
  cfg.judges.foldLeft((List.empty[Judge], List.empty[String])) { case ((ok, bad), n) =>
    allJudges.get(n).flatMap(_()) match
      case Some(j) => (ok :+ j, bad)
      case None    => (ok, bad :+ n)
  }
System.err.println(
  s"[llm-judge] judges: ${usable.map(_.name).mkString(";")} skipped: ${skipped.mkString(";")}"
)

def want(id: String): Boolean = cfg.only.forall(_.contains(id))
val fileIds = List("J1", "J2", "J3", "J5").filter(want)
val tasks = usable.flatMap { j =>
  val perFile = for id <- fileIds; f <- files; _ <- 1 to cfg.runs
  yield Task(j, id, f.path, () => filePrompt(id, f))
  val perModule = for m <- modules if want("J4"); _ <- 1 to cfg.runs
  yield Task(j, "J4", m.name, () => modulePrompt(m))
  perFile ++ perModule
}
val outcomes = await(Future.sequence(tasks.map(runTask))).toVector

val judgeJson = usable.map { j =>
  j.name -> ujson.Obj.from(
    (if want("J4") then fileIds :+ "J4" else fileIds).map { id =>
      id -> ujson.Obj.from(
        outcomes
          .filter(o => o.judge == j.name && o.id == id)
          .groupBy(_.item)
          .toList
          .sortBy(_._1)
          .map((item, os) => item -> scoreJson(os))
      )
    }
  )
}

val navigation =
  if cfg.skipNav || !want("J6") then Nil
  else
    usable.map(j => j.name -> ujson.Arr.from(await(Future.sequence(questions.map(navTask(j, _))))))

val report = ujson.Obj.from(
  judgeJson ++ List("navigation" -> ujson.Obj.from(navigation)) ++ List(
    "_meta" -> ujson.Obj(
      "label" -> cfg.label,
      "runs" -> cfg.runs,
      "claudeModel" -> ClaudeModel,
      "geminiModel" -> GeminiModel,
      "files" -> files.size,
      "modules" -> modules.size,
      "questions" -> questions.size,
      "skipped" -> ujson.Arr.from(skipped.map(ujson.Str(_))),
      "note" -> "temperature not settable via claude -p / agy -p; median over runs used instead"
    )
  )
)
val reportPath = root / "reports" / "llm-judge" / s"${cfg.label}.json"
// --only merges into an existing report: replaced judges/prompts/navigation entries win, the rest is kept.
def merged: ujson.Obj =
  val old = Try(ujson.read(os.read(reportPath))).toOption
    .collect { case o: ujson.Obj => o }
    .filter(_ => cfg.only.isDefined)
  old.fold(report) { o =>
    report.obj.foreach { (k, v) =>
      (o.obj.get(k), v) match
        case (Some(prev: ujson.Obj), nv: ujson.Obj) if k != "_meta" =>
          nv.obj.foreach((k2, v2) => prev.obj.update(k2, v2))
        case _ => o.obj.update(k, v)
    }
    o
  }
os.makeDir.all(reportPath / os.up)
os.write.over(reportPath, ujson.write(merged, indent = 2) + "\n")
System.err.println(s"[llm-judge] wrote reports/llm-judge/${cfg.label}.json")
// non-zero when every judge call of this run errored (e.g. quota / 429): the report would hold no scores
val navFailed = navigation.nonEmpty && navigation.forall((_, a) =>
  a.arr.nonEmpty && a.arr.forall(_.obj.contains("error"))
)
val allFailed = (outcomes.nonEmpty && outcomes.forall(_.result.isLeft)) || navFailed
sys.exit(if allFailed then 1 else 0)
