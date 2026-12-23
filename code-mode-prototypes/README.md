# Embabel Actions can run generated programs against Spring services

[Current architecture recommendation and experiment findings](docs/architecture-decisions.md)

An Action calls `context.codeMode()` to request a program. The application selects
the services and the runtime. The program can use one reply to choose the next call.
Spring invokes the service methods on the host.

[Run the SQL example](docs/query-and-services.md#local-replay) with JDK 21 and
Maven. The local tests use recorded model responses and synthetic data.
The [GraalVM worker](providers/javascript-isolate/README.md#service-worker)
runs generated JavaScript in a separate JDK 25 process.

The Agent API is experimental. The examples and workers in this directory build
separately. [API and build instructions](docs/review-guide.md) ·
[Framework comparison](docs/framework-comparison.md) ·
[Design review slides](docs/code-mode-review.pdf)

## Can the model fix a program before it runs?

In [18 trials of one SQL and service task](docs/language-services.md#what-it-cost),
JavaScript used the fewest tokens overall. The Embabel tool loop used the
fewest tokens to correct a bad argument. JavaScript and typed Lisp both
completed every report, including the ones that needed a second draft.

[Compare two ways to add application rules](docs/language-services.md#two-client-apis)
for request preprocessing, diagnostic feedback, result validation, sanitization
and metrics. The language provider keeps the editor protocol internal.

## Can we run without a worker?

The [typed Lisp pilot](docs/typed-lisp-pilot.md) adds an opt-in JVM default for
annotated reads. The first live run scored 4/20 for Lisp and 18/20 for JavaScript.
In the [follow-up with TypeScript](docs/language-comparison.md), Haiku and
Sonnet got every report right in both languages after repairs. TypeScript used
fewer tokens. When we made code optional, Haiku answered all 20 questions
through direct reads. See the first-draft results before choosing a runtime.

## Recovery decisions with GPT-6 Luna

The tables below describe the [earlier four-way pilot](docs/four-way-pilot.md).
A retention team first requested a recovery queue. It then requested one customer
near each region's median loss. The third request limited outreach to two customers
from different regions with different replacement products. One registered Action
used the same three reads for all three questions.

| Route | Right | Model calls / question | Tokens / question | List USD / question | Median time |
| --- | ---: | ---: | ---: | ---: | ---: |
| Embabel Code Mode (GraalVM) | 12/12 (100%) | 1.0 | 1,212 | $0.00042592 | 5.478 s |
| Embabel tools | 1/12 (8.3%) | 2.0 | 1,874 | $0.00010583 | 1.849 s |
| Spring AI tools | 3/12 (25%) | 3.2 | 3,641 | $0.00014303 | 2.597 s |
| LangChain4j tools | 2/12 (16.7%) | 3.0 | 3,286 | $0.00013635 | 2.235 s |

On the two new requirements, Code Mode passed 8/8 live trials, Spring AI
2/8, LangChain4j 0/8 and classic Embabel 0/8. Each route made all 24 required reads.
All four needed zero new application lines. The fixed Kotlin implementation added
67 lines for those two jobs and needs no model at runtime.

The eight generated programs for the two new jobs passed 48/48 replays across
six additional portfolios without more model calls. On the original recovery job
the programs passed only 9/24 replays. Three drafts checked delivery deadlines
too late and silently returned empty queues.

Code Mode used fewer tokens but cost more per attempt and took longer on recovery.
The generated JavaScript uses more output tokens than a short report.
[Check the replays and failure cases](docs/four-way-pilot.md) before reusing a program.

## SQL and dynamic routing with GPT-6 Luna

| Route | Right | Model calls / question | Tokens / question | List USD / question | Median time |
| --- | ---: | ---: | ---: | ---: | ---: |
| Embabel Code Mode (GraalVM) | 8/8 (100%) | 1.0 | 874 | $0.00023292 | 3.285 s |
| Embabel tools | 7/8 (87.5%) | 3.0 | 3,210 | $0.00038730 | 3.927 s |
| Spring AI tools | 7/8 (87.5%) | 3.4 | 3,869 | $0.00044161 | 4.694 s |
| LangChain4j tools | 7/8 (87.5%) | 3.2 | 3,569 | $0.00042189 | 4.818 s |

Code Mode used 79% fewer tokens per correct result than LangChain4j on these
eight attempts per route. The three conventional tool loops each passed seven.
Their mean token counts on nonempty cross-service cases differed by less than 1.2%.
Extra model requests on an empty store account for most of the gap among them.
[Per-case breakdown and failures](docs/four-way-pilot.md#sql-and-dependent-service-calls)

The [four-way benchmark](docs/four-way-pilot.md) used fresh model requests on
synthetic data. The tables include failed attempts and worker startup. Dollar
figures use the recorded API list prices. Actual charges are unknown.

<details>
<summary>Earlier SQL results with the Rhino worker</summary>

| Route | Right | Model calls / question | Tokens / question | List USD / question | Median time |
| --- | ---: | ---: | ---: | ---: | ---: |
| Embabel Code Mode | 8/8 (100%) | 1.0 | 864 | $0.00022780 | 2.913 s |
| Embabel tools | 7/8 (87.5%) | 3.0 | 3,216 | $0.00040731 | 3.926 s |
| Spring AI tools | 5/8 (62.5%) | 3.0 | 3,204 | $0.00038459 | 4.104 s |

The [earlier SQL pilot](docs/matched-pilot.md#gpt-6-luna-result) used different
generations. The [original recovery study](docs/recovery-pilot.md#original-three-route-experiment)
includes a separate control that supplied all service replies to the model.

</details>

## Application responsibilities

Register a [programming environment](docs/api-review.md#provider-registration)
or [enable discovery of all annotated Spring reads](docs/api-review.md#spring-service-discovery). To set a narrower default,
declare [`@CodeModeScope` on the agent or Action](docs/api-review.md#declared-service-scope).
That leaves the [investigation Action](services/examples/environment/InvestigationTest.kt) with one line.

```kotlin
context.codeMode().createObject<Investigation>(request.text)
```

The host resolves services for the current caller on each invocation.
The declaration limits visibility. The host separately authorizes each call. Method security and result checks apply only where the
application supplies grants and advice. The application also decides what data can leave it, and
a remote worker operator receives the replies the program requests. `createObject` runs reads and
checks only the result's shape. To run writes, the application grants specific operations and uses
`run` with an assessment, which [checks business evidence and reports the effect](docs/api-review.md#example-of-an-assessed-write).

## Supplied programs

Supply source or retain a compatible program and run it with new input.
The [standalone sandbox](sandbox/README.md) works without an agent process, Spring or a model.
A supplied program carries no permissions. The host checks it against the current contract on each run.
A stored program differs from a test that scripts the author to replay a draft.

| Task | Start here |
| --- | --- |
| Write an Action in Kotlin or Java | [Code mode API](docs/api-review.md) and [calling services](services/README.md) |
| Run generated JavaScript against scoped Spring beans | [GraalVM service worker](providers/javascript-isolate/README.md#service-worker) |
| Run a calculation with no callbacks | [Local execution options](docs/local-execution.md) |
| See a model write SQL, Cypher or virtual Cypher | [Query services and their limits](docs/query-beans.md) |
| Check what happens on a denied call, a lost reply or a retry | [Method security](docs/method-security.md), [transactions](services/transactions.md) and [test results](docs/qualification.md) |
| Implement a language or a worker | [Architecture and SPIs](docs/architecture.md), [sample provider](providers/integer/README.md) and [language comparison](docs/renewal-results.md) |
| Review the design | [Alternatives](docs/alternatives.md), [team review](docs/team-review.md) and [open issues](docs/native-review.md) |

## Build and run

The [framework API](../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/codemode)
is experimental. It builds with Embabel Agent. The adapters, workers and examples here have
their own Maven build with deployment disabled. See the [release plan](docs/delivery-and-release.md)
for the proposed packaging.

Use Maven 3.9 and JDK 21. The optional [JavaScript isolate](providers/javascript-isolate/README.md)
uses JDK 25. From the repository root, use a fresh shell without the optional `CODE_MODE_*` author and
Docker settings, then install the matching framework snapshot.

```sh
mvn -pl embabel-agent-api -am -DskipTests install
mvn -pl embabel-agent-api -Dtest=CodeModeScopeRegistrationTest,SpringCodeModeProviderTest,OperationContextCodeModeTest,OperationContextCodeModeJavaTest test
cd code-mode-prototypes
mvn clean test
python3 tools/check-qualification.py local
```

The checker runs no tests. It reads only the Surefire XML under `target/surefire-reports`, so run it right after a
successful `mvn clean test`. With no `CODE_MODE_*` settings, the model and Docker tests skip and
the `local` lane checks the rest. Some tests run JavaScript in a child JVM
with your OS permissions. Use synthetic data and trusted fixtures. See the
[security review](docs/hardening.md) before choosing a worker.

If Maven can't find `CodeModeRequest` or `Receipt`, rebuild the API and the examples from the
same checkout in the same Maven repository. An earlier build can have the same snapshot version.
The examples also depend on the published 1.5.5 skills interfaces.

## Reproduce the JavaScript comparison

Both commands need `CODE_MODE_SANDBOX_SSH` and the
[remote Docker worker](services/remote.md#reproduce-on-another-machine). Run them from `code-mode-prototypes/`.

The replay test runs the saved median program on seven
datasets with no model call.

```sh
CODE_MODE_RENEWAL_REPLAY=true mvn -Dtest=JavaScriptMedianReplayTest test
```

For fresh generation, set `CODE_MODE_RENEWAL_AUTHOR` to the absolute path of a trusted
executable. It receives one synthetic prompt on stdin in an empty directory and writes only
JavaScript to stdout. Each of the three requests can incur a model charge.

```sh
mvn -Dtest=JavaScriptRenewalTest test
```

Check the executed and skipped counts. Compare `target/renewals/js/` with the
[recorded drafts](services/flows/renewals/js/). A fresh draft can fail. The tests disable
automatic reruns so a second generation can't hide the first failure.
The [SCI](services/workers/sci/README.md) and [SpEL](services/workers/spel/README.md)
workers have their own setup instructions. Both currently cover the renewal example only.

If you ran an earlier checkout, see the [changes to example names and settings](docs/alternatives.md#running-an-older-example).
