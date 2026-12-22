# Check a program before it can call a service

An Action can ask a model to write a program against the services the application
has selected. What should happen if the program passes a string to a method
that expects an integer? What if it returns a valid report containing a
customer's private contact details?

The language adapter can identify a bad literal before the program runs.
The application decides what the report may contain. The host still checks
every service call, including values the program calculates at runtime.

[Language SPI](../services/main/spi/ServiceLanguage.kt) ·
[Scoped API](../services/main/api/LanguageServices.kt) ·
[Client rules](../services/main/api/CodeModePipeline.kt) ·
[Kotlin examples](../services/examples/languages/CodeModePipelineTest.kt) ·
[Java examples](../services/examples/java/JavaServiceTest.java) ·
[Measurements](#what-it-cost)

## One language contract

The [Action](../services/examples/scenarios/FollowUp.kt) keeps its registered
service scope and calls `context.codeMode().createObject<FollowUpReport>(request.content)`.
Choose a language and execution provider at registration.

```kotlin
val environment = ProgrammingEnvironment(
    sandbox = ServiceSandbox(GraalProvider()),
    language = ParsedJavaScript,
    checks = DraftChecks(maxRepairs = 1),
    pipeline = rules,
) { catalog }
```

For the in-JVM example use `ServiceSandbox(TypedLisp)` and `LispLanguage`.
The language sees selected signatures and input and output shapes. It receives
no Spring beans, grants or execution port.

| Part | Responsibility |
| --- | --- |
| [ServiceLanguage](../services/main/spi/ServiceLanguage.kt) | Validate the schema, describe calls, check the draft and link accepted source to the runtime. |
| [LanguageServices](../services/main/api/LanguageServices.kt) | Inspect the selected schema, instructions, signatures, prefix matches and a draft check. A checker can return a diagnostic with one-based positions. |
| [ServicePrograms](../services/main/api/ServicePrograms.kt) | Author, check and optionally request a replacement draft. Recheck authoring permission before another disclosure. |
| [ServiceSandbox](../services/main/api/ServiceSandbox.kt) | Admit and execute the program. Enforce host permissions, argument checks, call limits and release policy. |

The earlier prototype required a separate `LanguageServer` and a second
preparation result. Both native adapters execute the source they check.
One `SourceCheck` now describes the result. The optional compiler fixture
can still return emitted text. No editor messages appear in the public SPI.

The [LSP example](../services/examples/languages/LanguageServerSession.kt)
is a test adapter for a single virtual document. It handles initialization,
full-text version changes, completion, pull diagnostics and shutdown using
in-process JSON-RPC messages. It has no workspace access, listener or stdio
transport. Code Mode works without starting an editor server.

## What JavaScript can catch

```javascript
salesReports.sql(query, "west", "invalid")
```

The [JavaScript checker](../services/examples/languages/JavaScriptArguments.kt)
walks the Rhino syntax tree and uses the selected service signature. The
diagnostic for this call is `salesReports.sql: argument 3 (minimum) expects integer, got string`.
It can also detect a missing method on a known service, incorrect arity, a
fraction or an out-of-range integer. It skips locally shadowed receivers.

```javascript
salesReports.sql(query, "west", input)
```

Here the host must check the actual value. The [execution controls](../providers/typed-lisp/examples/LanguageSpendTest.kt)
exercise both cases. The bad literal stops before execution. The dynamic
string produces a denied callback receipt with zero SQL bean attempts.
Aliases, computed properties, expression types and nested object fields
are outside the static pass. `CallsChecked` describes its limited reach.
The [typed Lisp adapter](../providers/typed-lisp/main/TypedLisp.kt) checks
the expression and service types and runs in the host JVM for read-only
programs. Neither checker verifies SQL semantics or business correctness.

The JavaScript adapter and the [Lisp authoring guide](../providers/typed-lisp/examples/LispLanguage.kt)
are review fixtures. The default JavaScript binding has no parser. Explicitly
select the checked adapter and `DraftChecks` to require validation.
If the adapter cannot check a draft, required checks stop execution. The normal starter is unchanged.

## Two client APIs

**I’d keep the fluent pipeline.**
One team can register a telemetry sink. Another can add an input rule and a
typed sanitizer without implementing a framework interface. Reusable
predicates and ordinary application methods work in Java and Kotlin.

The Kotlin examples use a stock report with `units` and `contact` fields.
The [comparison test](../services/examples/languages/CodeModePipelineTest.kt)
runs the same two drafts through both designs.

### A. Compose small rules

```kotlin
val rules = CodeModePipeline()
    .preprocess { it.replace("customer-12345", "[customer]").trim() }
    .requireTask("Invalid task") { it.isNotEmpty() }
    .requireDraft("Return a report using a service") { "checkedStock.available" in it }
    .mapDiagnostic { it.replace("internalCode", "product code") }
    .sanitize<Report> { it.copy(contact = "[redacted]") }
    .validate<Report>("Invalid report") { it.units >= 0 && it.contact == "[redacted]" }
    .observe { metrics.record(it) }
```

The string predicate illustrates feedback for the author. A comment could
satisfy it. Use host receipts and `run` with a domain assessment to require
that an operation actually occurred. A literal replacement only removes
the example identifier. Supply a real application redactor for sensitive inputs.

The [Java example](../services/examples/java/JavaServiceTest.java) keeps a
single match in a different result type.

```java
var rules = new CodeModePipeline()
        .preprocess(String::strip)
        .requireTask("Empty request", task -> !task.isBlank())
        .sanitize(Selection.class, JavaServiceTest::limitToOne)
        .validate(Selection.class, "No matches", result -> !result.places().isEmpty());
```

### B. Name a policy for the report

```kotlin
val rules = object : ReportPolicy<Report>(Report::class.java) {
    override fun prepare(task: String) = task.replace("customer-12345", "[customer]").trim()
    override fun acceptsTask(task: String) = task.isNotEmpty()
    override fun acceptsDraft(source: String) = "checkedStock.available" in source
    override fun sanitize(value: Report) = value.copy(contact = "[redacted]")
    override fun valid(value: Report) = value.units >= 0 && value.contact == "[redacted]"
    override fun completed(report: CodeModeReport) { metrics.record(report) }
}.asPipeline()
```

This is convenient when one team owns every decision for a particular
report. The [test-only policy](../services/examples/languages/CodeModePipelineTest.kt)
adapts to the same execution path. It requires overriding methods and
supplies even the unused hooks. That makes merging independent policies
awkward. A named factory returning a pipeline gives most of the same
benefits without a second public abstraction.

## Order and failure behavior

The pipeline is immutable. Hooks are trusted host code and must handle
concurrent invocations. Stage order is fixed. Rules within a stage follow
registration order. Result rules match the declared class exactly, including
equivalent boxed primitive types.

1. Select operations and check admission. Refuse a matching response
   sanitizer on a write-capable invocation before authoring.
2. Preprocess the task once, then enforce task predicates. A failed task
   predicate stops before the model. Preprocessing only changes task text.
   The application still controls the service descriptions.
3. Check each generated draft against the language, then run draft rules.
   A custom draft rule requires a working checker. No repairs are implicit.
   A configured budget allows up to three replacements. Only a rejected
   draft is eligible. The author can see the prior draft and one bounded
   diagnostic, so use disclosure-safe messages. `mapDiagnostic` changes
   the message in the repair prompt and the final exception. It cannot
   approve a draft, change its location or redact the draft itself.
   A service failure never triggers this loop.
4. Run the approved program once. Decode the candidate and retain the
   application's assessment and evidence. A rejected answer stays rejected.
   Sanitize a supported read result, then check its wire shape and size.
   Each validator receives a fresh copy. Changing that copy cannot alter
   what another rule or the caller receives. A partial answer keeps its
   gaps. A null verdict from Java fails the invocation.
5. Report one metadata-only event after the invocation returns or fails.
   It includes language, drafts, receipt count, elapsed time, status and
   possible writes. A missing outcome has no terminal status or effect
   verdict. An observer exception does not cause a retry. Observers run
   synchronously and should hand off slow work.

The [Spring tests](../services/examples/environment/PipelineTransactionTest.kt)
check that preprocessing and draft correction run outside the transaction.
A result validator sees the uncommitted JDBC write and can cause rollback.
A throwing metrics listener cannot undo a completed commit. An outer
transaction still has final say. An invocation report is not a durable
commit notification. Unenlisted effects require application recovery.

Result sanitization governs the returned DTO. It cannot remove data already
shared with a worker, model or log. The raw program and receipts have
separate retention requirements. These hooks cover registered invocations
and `ServicePrograms.using`. Direct standalone execution and supplied
programs retain their own policy and assessment boundaries.

## What it cost

**JavaScript used the fewest tokens per task. Tools used the fewest tokens
on the correction turn alone.** The difference is what the model still
has to do after correcting the call.

We asked for a report on customers with at least 600 cents in net spend.
The model had to write the SQL, look up incidents for customers at or
above 900 cents and use those results to choose support or offer routes.
The [fixture](../services/examples/scenarios/FollowUpActionTest.kt)
requires the exact three ordered rows and the right calls to the Spring
services. On this data that means one SQL read, two incident checks
and three routing calls.

The [live test](../providers/typed-lisp/examples/LanguageSpendTest.kt)
rotated the order of the three routes over three rounds per condition.
The two Code Mode routes required a fresh program in a registered Embabel
Action and allowed one replacement. JavaScript ran in a separate local
Graal worker. Lisp ran in the JVM. [Conventional Embabel tools](../services/examples/scenarios/LanguageServiceTools.kt)
used the native loop with up to six iterations, structured output, service
return descriptions and a prompt to batch independent calls. All three
had the same task, data, service budgets and grader. The model was
`gpt-6-luna` with reasoning effort `none` and a limit of 1,024 completion
tokens per turn. Authoring instructions and message formats differ by route.

| Condition | Route | Correct | Model turns total | Mean tokens per task | Mean estimated USD | Median elapsed |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Unmodified | JavaScript | 3/3 | 3 | 896 | $0.000239 | 6.44 s |
| Unmodified | Lisp | 3/3 | 5 | 2,456 | $0.000518 | 6.36 s |
| Unmodified | Tools | 1/3 | 13 | 3,785 | $0.000517 | 6.78 s |
| Bad minimum | JavaScript | 3/3 | 6 | 2,181 | $0.000516 | 8.37 s |
| Bad minimum | Lisp | 3/3 | 6 | 2,991 | $0.000626 | 6.30 s |
| Bad minimum | Tools | 0/3 | 15 | 5,273 | $0.000586 | 7.69 s |

[All 18 trials](../services/flows/languages/js-lisp.jsonl) include failures,
replacements and cached tokens. The provider reported usage for all 48
turns. Across both conditions JavaScript used 9,231 tokens over nine turns,
Lisp used 16,342 over eleven and tools used 27,174 over 28. The equal mix
of clean and injected runs is artificial. Cost uses the [pilot assumptions](../tools/summarize-pilot.py)
per million tokens of $0.10 input, $0.01 cache read, $0.125 cache write
and $0.50 output. These are estimates. For example, the tool loop
averaged 2,185 cached input tokens on the fault trials. Token counts
alone would overstate the cost difference. Two unmodified Lisp drafts
needed correction. All three unmodified JavaScript drafts passed first time.

### Did they fix the argument?

We replaced the first recognizable bound minimum of `600` with the string
`"invalid"` after generation. The SQL text stayed intact. We gave
[both tool conditions](../services/examples/scenarios/LanguageServiceToolsTest.kt)
a guard that returns a useful error before consuming the one SQL dispatch.
This gives conventional tools the same chance to fix the call. The stock
fixture otherwise spends that dispatch before argument validation.

* JavaScript rejected the bad literal before execution in all three cases.
  Every replacement passed and completed the task.
* Lisp completed all three after one replacement. Only one original
  program passed before injection. Two already had an unclosed form.
  Those two trials cannot isolate the cost of correcting a type error.
* Tools retried SQL on turn two all three times and passed the argument
  guard. Each trial ended with five reads, one short. Both unmodified
  tool failures also had five reads. The retained counts cannot identify
  which call was missing or establish that the fault caused the omission.

For a narrower comparison, count only turn two after a confirmed
minimum-type rejection of an otherwise passing draft or a native tool
retry on that turn. Mean tokens were **1,013 for tools** (three trials),
**1,287 for JavaScript** (three) and **1,689 for Lisp** (one).
A tool can resend a call. The program author sends a replacement program.
The program then handles the remaining decisions in the worker without
another model turn.

The [earlier syntax-only panel](https://github.com/embabel/embabel-agent/blob/0669847fe76762e39436b3a03ef1cd2a0cdc8570/code-mode-prototypes/docs/language-services.md)
is a separate experiment. These are three repetitions of one synthetic
task on a busy machine. They tell us little about the frequency of natural
errors, other prompts or other models. They do not establish a general
latency or cost advantage.

### How much does checking add?

The [fixed programs](../providers/typed-lisp/examples/LanguagePerformanceTest.kt)
make one inventory call. We measured the first use and the median of six
subsequent samples in one JVM, alternating route order. The rejected
programs made no calls. Each valid execution returned 42 after one read.

| Route | First check | Subsequent check | Reject bad argument | Execute valid program |
| --- | ---: | ---: | ---: | ---: |
| JavaScript | 39.020 ms | 0.160 ms | 0.146 ms | 729.923 ms |
| Lisp | 63.958 ms | 0.659 ms | 0.368 ms | 2.681 ms |

[Execution timings](../services/flows/languages/js-lisp-timings.jsonl)
include linking and worker startup where applicable. These are different
isolation choices. There is no model call in this measurement.

## Reproduce

From `code-mode-prototypes`, check the captured data without making any
provider calls.

```sh
python3 -B tools/summarize-language-services.py services/flows/languages/js-lisp.jsonl \
    --profile js-lisp --rounds 3 --timings services/flows/languages/js-lisp-timings.jsonl
python3 -B -m unittest discover -s tools -p 'test*.py'
```

Follow the [framework build order](review-guide.md#build-order), install
the [optional Lisp dependency](typed-lisp-pilot.md#how-to-check-the-evidence)
and set `CODE_MODE_GRAAL_HOME` to the [JDK 25 worker installation](../providers/javascript-isolate/README.md#service-worker).
Use JDK 21 for the host. Leave model and timing output variables unset
for the deterministic tests. Use a fresh output path for each capture.

```sh
mvn -Ptyped-lisp -Dtest=DraftChecksTest,JavaScriptArgumentsTest,CodeModePipelineTest,PipelineTransactionTest,LanguageServerSessionTest,LispDraftChecksTest,JavaServiceTest,LanguageServiceToolsTest,LanguageSpendTest,LanguagePerformanceTest test
python3 -B tools/check-qualification.py languages --reports target/typed-lisp/surefire-reports
CODE_MODE_TIMING_OUTPUT=target/js-lisp-timings.jsonl \
    mvn -Ptyped-lisp -Dtest=LanguagePerformanceTest surefire:test
```

The following opt-in run spends provider tokens. Supply `OPENAI_API_KEY`
through the environment. The default is three rounds. Preserve incomplete
runs separately.

```sh
CODE_MODE_SPEND_OUTPUT=target/js-lisp.jsonl \
    mvn -Ptyped-lisp -Dtest=LanguageSpendTest#compareFreshDraftsAndNativeCalls surefire:test
python3 -B tools/summarize-language-services.py target/js-lisp.jsonl \
    --profile js-lisp --rounds 3 --timings target/js-lisp-timings.jsonl
```
