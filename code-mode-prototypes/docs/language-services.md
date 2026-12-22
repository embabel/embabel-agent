# Can the model fix a service call before it runs?

We asked for a report on customers with at least 600 cents in net spend.
The program had to aggregate lines and refunds in SQLite, then decide who
needed an incident check and which route to look up. The model picked the
query and the service calls. The application supplied four Spring proxies.

We changed the first SQL call's minimum from a number to a string.
TypeScript and typed Lisp caught it before the program ran. The model
corrected both drafts in both trials. JavaScript passed its syntax check
and failed at execution. The host never invoked the SQL method with the
bad argument.

The default Embabel tool loop also recovered the argument when we provided
a validation error before dispatch. **The first turn after the error cost
fewer tokens with tools. The complete task used fewer tokens with TypeScript.**
The corrected tool runs each made five of the six required reads. We scored
both as failures. This is one request and two repetitions per condition.

[API](../services/main/api/LanguageServices.kt) ·
[Provider SPI](../services/main/spi/LanguageServer.kt) ·
[LSP session](../services/examples/languages/LanguageServerSession.kt) ·
[Live comparison](../providers/typed-lisp/examples/LanguageSpendTest.kt) ·
[Per-turn measurements](../services/flows/languages/checks.jsonl)

## What changes for an application?

The [Action](../services/examples/scenarios/FollowUp.kt) stays the same.

```kotlin
@Action(actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
@AchievesGoal(description = "Return a customer follow-up report")
@CodeModeScope(SalesReports::class, IncidentDesk::class, SupportTeam::class, OfferDesk::class)
fun review(request: UserInput, context: OperationContext): FollowUpReport =
    context.codeMode().createObject<FollowUpReport>(request.content)
```

Choose the checker when registering the programming environment. In this
example TypeScript is the authoring language. The execution target is
JavaScript. The catalog contains the application's managed receivers.

```kotlin
val environment = ProgrammingEnvironment(
    ServiceSandbox(GraalProvider()),
    checks = DraftChecks(TypeScriptServer, maxRepairs = 1),
) { catalog }
```

An application using Java can supply the same contracts. The
[Java example](../services/examples/java/JavaServiceTest.java) uses the parser
and inspects a program without running it.

```java
var server = new NativeLanguageServer(ParsedJavaScript.INSTANCE);
LanguageServices services = env.languageServices(server);
var match = services.complete("places.s").getFirst();
var program = new ServicePrograms(context)
        .write(env, "Find places", new DraftChecks(server, 1));
```

The examples live in the prototype build. The JavaScript parser, TypeScript
compiler bridge, Lisp prompt guide and LSP session are test implementations.
No compiler, editor server or Node dependency was added to the Agent starter.

## Contracts for review

| Contract | What the caller can rely on |
| --- | --- |
| [LanguageServices](../services/main/api/LanguageServices.kt) | Inspect one selected schema, instructions and signatures. Complete a source prefix, check a draft or prepare it for execution. |
| [LanguageServer](../services/main/spi/LanguageServer.kt) | Implement `targetLanguageId`, `instructions`, `callForm` and `prepare`. The provider sees projected metadata and source. It receives no bean, callback port or grant. |
| [NativeLanguageServer](../services/main/spi/LanguageServer.kt) | Delegate to an existing language checker when the original draft is executable as written. |
| [ServiceLanguage](../services/main/spi/ServiceLanguage.kt) | Validate the runtime contract and link executable source to the selected host operations. |
| [SandboxProvider](../sandbox/main/spi/SandboxProvider.kt) | Run an admitted attempt under the selected profile. All service authority stays on the host. |

`check` reports `SyntaxChecked`, `TypeChecked`, `Rejected` or `Unavailable`.
Use `prepare` when you need the executable. It does the check and returns
`Ready(source, check)`, `Invalid(diagnostic)` or `Unavailable` in one call.
Calling both repeats the work. A compiler returns its output in `Ready`.
In the TypeScript experiment, the program digest identifies the emitted
JavaScript. Saving the original draft, compiler version and approval for
later reuse remains [future work](future-work.md).

[ServicePrograms](../services/main/api/ServicePrograms.kt) asks for one draft
by default. Installing `DraftChecks` requires a successful check. The default
repair budget is zero. The prototype permits up to three corrections.
Drafts are limited to 16 KiB before checking. A rejection gives the author the original instructions, the task, one
bounded diagnostic and the previous draft. An exhausted budget raises
`DraftRejectedException`. An unavailable checker or compiler failure stops
authoring. The host never executes an unchecked fallback.

On the [invocation path](../services/main/api/CodeModeInvocation.kt), the host
checks authoring policy again before a correction. The plain `ServiceSandbox`
above has no transaction manager. [SpringServiceSandbox](../services/main/spring/TransactionalServiceSandbox.kt)
suspends an ambient transaction during generation and repairs. With
`transactional()`, execution starts or joins a transaction after preparation.
The invocation submits one accepted program to the sandbox. Runtime exceptions, denials, timeouts
and incorrect reports never trigger this correction loop. An enclosing
application can still retry a whole Action. The test Action uses `FIRE_ONCE`.

A direct call to `ServicePrograms.write` has no sandbox policy or transaction
manager. Its caller owns those boundaries. Supplied and retained programs
also bypass the author. Execution admission, argument checks, current
permissions, call limits and result validation still apply.

## What each implementation checks

| Draft | Before execution | Limit |
| --- | --- | --- |
| [JavaScript](../services/examples/languages/JavaScriptServer.kt) | Rhino parses one ES5 `function main(input)` declaration. | Valid syntax says little about argument types. GraalVM runs the program in a separate local process. |
| [TypeScript](../services/examples/languages/TypeScriptServer.kt) | The host supplies the wrapper. The model writes a function body. A strict TypeScript 5.9.3 compiler checks it against [generated declarations](../services/examples/languages/TypeScriptDeclarations.kt) and returns ES2020 JavaScript. | TypeScript `number` includes fractions. Assertions can bypass type checks. SQL semantics and runtime values still need host checks. |
| [Typed Lisp](../providers/typed-lisp/examples/LispServer.kt) | The [interpreter](../providers/typed-lisp/main/TypedLisp.kt) checks the expression, query types, receivers and result. The example explains how to sequence dependent reads. | This limited read-only profile runs in the host JVM and shares its heap. Cancellation is cooperative. |

The [compiler helper](../services/examples/languages/typescript/check.cjs)
uses an in-memory file set with the stock ES2020 library. It rejects imports,
compiler directives and a second `main` wrapper. Only declarations and a
draft go to the Node child. It never evaluates the emitted JavaScript.
The adapter bounds frame size, time and V8 old space. It launches a new
process per request. These are operational limits. The compiler remains
trusted software running with the operator's OS permissions.

The [LSP example](../services/examples/languages/LanguageServerSession.kt)
handles JSON-RPC message bodies in process for one virtual document. It
supports initialization, open, versioned full changes, close,
`textDocument/completion`, `textDocument/diagnostic`, shutdown and exit.
The adapter maps one-based draft locations to zero-based UTF-16 positions.
It reports at most one issue. Missing locations are identified. A missing
checker returns an error. Completion matches service prefixes. It has no
workspace access, network listener, stdio framing or general editor support.
The [session tests](../services/examples/languages/LanguageServerSessionTest.kt)
and [Lisp test](../providers/typed-lisp/examples/LispDraftChecksTest.kt)
send protocol messages without running application code.

## What it cost

The final panel used GPT-6 Luna with reasoning off, a 1,024-token completion
limit per turn, one repair for code and at most six iterations of the
[default Embabel tool loop](../services/examples/scenarios/PilotToolLoops.kt).
We ran each route twice per condition and reversed the order in round two.
Each trial used fresh generation and the same [question, data, proxies and
independent checks](../services/examples/scenarios/FollowUpActionTest.kt).
We required the right ordered rows, totals and routes, plus the exact
necessary service calls. The code path used an Embabel Action. Tools used
the framework loop directly. Their prompt and response contracts differ.

| Clean trials | Correct | Model calls per task | Mean tokens | Estimated USD per task | Median time |
| --- | ---: | ---: | ---: | ---: | ---: |
| JavaScript | 1/2 | 1 | 902.5 | $0.00024245 | 7.71 s |
| TypeScript | 2/2 | 1 | 898 | $0.00020580 | 4.71 s |
| Typed Lisp | 2/2 | 1.5 | 2,160.5 | $0.00046089 | 4.95 s |
| Embabel tools | 1/2 | 4 | 3,498 | $0.00049120 | 4.99 s |

The run log identified a timeout in one clean JavaScript trial after one
service attempt. The recorded row retains only `CodeModeException`. One Lisp
draft had an unclosed form. The checker caught it, the author fixed it
and the report passed. One clean tool run made only five reads.

| Injected wrong minimum | Correct | Model calls per task | Mean tokens | Estimated USD per task | Median time |
| --- | ---: | ---: | ---: | ---: | ---: |
| JavaScript | 0/2 | 1 | 899.5 | $0.00024095 | 4.85 s |
| TypeScript | 2/2 | 2 | 2,187.5 | $0.00046795 | 7.43 s |
| Typed Lisp | 2/2 | 2 | 2,941 | $0.00060922 | 6.19 s |
| Embabel tools | 0/2 | 5 | 5,134 | $0.00060942 | 6.20 s |

The [injection](../providers/typed-lisp/examples/LanguageSpendTest.kt)
changed a literal SQL minimum of 600 to `"invalid"` in the first generated
program. We checked the unmodified originals separately outside the timer.
All four typed originals passed. The run logs recorded TS2345 for TypeScript. Lisp reported
a string where it expected an integer. Both rejected the bad draft before
execution. The two JavaScript originals and their mutations all parsed.
Both mutations failed at execution with zero SQL bean attempts. The separate
`syntaxAloneLetsTheInvalidArgumentReachTheHost` control uses a fixed program
and checks the denied host receipt. The live rows count bean attempts only.

The [tool control](../services/examples/scenarios/LanguageServiceTools.kt)
changed the first valid SQL minimum in the assistant tool call. The next
model request included that call and a field-specific validation error.
Both clean and injected trials used the same guard ahead of the one-call
SQL budget. The [original tool wrapper](../services/examples/scenarios/LanguageServiceToolsTest.kt)
charges the refused call and cannot retry it. A strict argument-generating
client could prevent this error entirely. We injected it after generation
to measure recovery. No clean native trial produced this argument error.

The **next inference** after the injected fault averaged 982 tokens with
tools, 1,268 with TypeScript and 1,665 with Lisp. Tools could replace one
call. Code Mode had to replace a program. The tool loop then sent subsequent
results back through the model. Both corrected tool runs missed a required
read. These numbers include failed tasks. They do not measure the natural
frequency of mistakes or establish a general cost or speed advantage.

Only TypeScript and Lisp had static argument checks in this panel. A JavaScript
parser error has no exact analogue in a structured tool call. We did not
charge the tool loop for an invented syntax failure.

The [35 provider responses](../services/flows/languages/checks.jsonl) used
37,242 input plus output tokens. Each row includes cache reads, cache writes,
reasoning, elapsed time and checks. The estimate uses the
[existing pilot rates](../tools/summarize-pilot.py) per million tokens
($0.10 uncached input, $0.01 cache reads, $0.125 writes, $0.50 output).
It excludes machines and compiler costs. Missing usage cannot count as free.

We retained the [first 16 trials](../services/flows/languages/checks-exploratory.jsonl)
separately. That version repeated the tool schemas in the prompt. The
initial Lisp instructions also lacked the unrelated query example and all
four Lisp trials failed. We removed redundant tool descriptions, added the
Lisp example and reran all routes. We did not pool the results. Neither
panel used remote execution or measured a production workload.

## How long did the checks take?

The [timing test](../providers/typed-lisp/examples/LanguagePerformanceTest.kt)
uses a fixed stock lookup, checks a valid and an invalid draft, then runs
the prepared valid program. Each sample must return 42 with zero reads during
preparation and one read during execution.

| Milliseconds | First prepare | Repeated prepare | Reject | Execute |
| --- | ---: | ---: | ---: | ---: |
| JavaScript | 0.602 | 0.205 | 0.252 | 583.985 |
| TypeScript | 504.418 | 487.282 | 526.792 | 649.310 |
| Typed Lisp | 233.036 | 1.912 | 0.647 | 4.095 |

[Sample zero](../services/flows/languages/check-timings.jsonl) is first use
per route in a shared test JVM. Other columns are medians of six additional
samples with rotating order. The malformed JavaScript lacks a brace. The
typed drafts pass a number for the SKU. Execution includes linking, worker
startup where applicable, one callback and result checks. A reusable
compiler process is worth measuring next. It must keep selected declarations
and source separate across callers.

## Reproduce

Read the [build order](review-guide.md#build-order) first. From
`code-mode-prototypes` the basic tests need JDK 21 and Maven.

```sh
mvn -Dtest=DraftChecksTest,LanguageServerSessionTest,LanguageServiceToolsTest,JavaServiceTest,TypeScriptDeclarationsTest test
```

For all three implementations, install the [typed Lisp dependency](typed-lisp-pilot.md)
and [JDK 25 service worker](../providers/javascript-isolate/README.md#service-worker).
Keep Maven on JDK 21. Set `CODE_MODE_GRAAL_HOME` to the JDK 25 home and
`TYPESCRIPT_HOME` to the absolute TypeScript 5.9.3 package directory.
We used Node 26.15.1. Missing optional settings skip the corresponding tests. The `languages` check
requires all three implementations and both deterministic fault controls.

```sh
node services/examples/languages/typescript/test.cjs
mvn -Ptyped-lisp -Dtest=DraftChecksTest,LanguageServerSessionTest,LispDraftChecksTest,TypeScriptDeclarationsTest,LanguageServiceToolsTest,JavaServiceTest,LanguageSpendTest test
python3 -B tools/check-qualification.py languages --reports target/typed-lisp/surefire-reports
CODE_MODE_TIMING_OUTPUT=target/check-times.jsonl \
  mvn -Ptyped-lisp -Dtest=LanguagePerformanceTest surefire:test
python3 -B tools/summarize-language-services.py services/flows/languages/checks.jsonl \
  --rounds 2 --timings services/flows/languages/check-timings.jsonl
```

The following separate opt-in test incurs model charges. Set
`OPENAI_API_KEY` in the environment. Each run requires a fresh output path.

```sh
CODE_MODE_SPEND_OUTPUT=target/check-spend.jsonl \
  mvn -Ptyped-lisp -Dtest=LanguageSpendTest surefire:test
python3 -B tools/summarize-language-services.py target/check-spend.jsonl \
  --rounds 2 --timings target/check-times.jsonl
```
