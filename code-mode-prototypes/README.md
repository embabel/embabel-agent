# Code mode and the standalone sandbox

## GPT-6 Luna · new behavior from existing Spring beans

A retention team changed its request twice. First it needed a representative customer
near each region's median loss. Then it had only two outreach slots and needed a pair
from different regions with different replacement products. One registered Action
used the same three reads for all three questions.

| Route | Right | Model calls / question | Tokens / question | List USD / question | Median time |
| --- | ---: | ---: | ---: | ---: | ---: |
| Embabel Code Mode (GraalVM) | 12/12 (100%) | 1.0 | 1,212 | $0.00042592 | 5.478 s |
| Embabel tools | 1/12 (8.3%) | 2.0 | 1,874 | $0.00010583 | 1.849 s |
| Spring AI tools | 3/12 (25%) | 3.2 | 3,641 | $0.00014303 | 2.597 s |
| LangChain4j tools | 2/12 (16.7%) | 3.0 | 3,286 | $0.00013635 | 2.235 s |

On the **two new requirements**, Code Mode passed **8/8** live trials, Spring AI
2/8, LangChain4j 0/8 and classic Embabel 0/8. Each route made all 24 required reads.
All four needed zero new application lines. The fixed Kotlin implementation added
67 lines for those two jobs and needs no model at runtime.

The eight generated programs for the two new jobs passed **48/48** replays across
six additional portfolios without more model calls. On the original recovery job
the programs passed only **9/24** replays. Three drafts checked delivery deadlines
too late and silently returned empty queues.

Code Mode used fewer tokens but cost more per attempt and took longer on recovery.
The generated JavaScript uses more output tokens than a short report.
[Check the replays and failure cases](docs/four-way-pilot.md) before reusing a program.

## GPT-6 Luna · SQL and dynamic routing

| Route | Right | Model calls / question | Tokens / question | List USD / question | Median time |
| --- | ---: | ---: | ---: | ---: | ---: |
| Embabel Code Mode (GraalVM) | 8/8 (100%) | 1.0 | 874 | $0.00023292 | 3.285 s |
| Embabel tools | 7/8 (87.5%) | 3.0 | 3,210 | $0.00038730 | 3.927 s |
| Spring AI tools | 7/8 (87.5%) | 3.4 | 3,869 | $0.00044161 | 4.694 s |
| LangChain4j tools | 7/8 (87.5%) | 3.2 | 3,569 | $0.00042189 | 4.818 s |

Code Mode used **79% fewer tokens per correct result than LangChain4j** on these
eight attempts per route. The three conventional tool loops each passed seven.
Their averages on the nonempty cross-service cases differed by less than 1.2%.
Extra model requests on an empty store account for most of the gap among them.
[Per-case breakdown and failures](docs/four-way-pilot.md#sql-and-dependent-service-calls)

<details>
<summary>Earlier three-route experiments with the Rhino worker</summary>

## How many tokens did it take to get a correct result?

In the [SQL follow-up pilot](docs/matched-pilot.md#gpt-6-luna-result), classic Embabel
tools used **28% fewer tokens per correct result** than Spring AI tools. Embabel Code
Mode used **76% fewer tokens per correct result** than classic Embabel tools. All three used
GPT-6 Luna on the same four cases, twice each.

| Route | Passed | Total tokens | Tokens / attempt | Tokens / correct result |
| --- | ---: | ---: | ---: | ---: |
| Spring AI tools | 5/8 | 25,632 | 3,204 | 5,126 |
| Embabel tools | 7/8 | 25,729 | 3,216 | 3,676 |
| Embabel Code Mode | 8/8 | 6,912 | 864 | 864 |

Both averages include every attempt. For the last column, divide total tokens by
the number of trials with the right typed answer **and** the required call order.
The two tool loops used almost identical tokens per attempt and each returned seven
correct typed answers. Spring AI made an offer lookup before checking the incident
in two of those trials. Code Mode used fewer tokens per attempt as well, because
the JavaScript handled the intermediate results without another model request.

The [recovery pilot](docs/recovery-pilot.md) below tests a different workload.
Classic Embabel had no passes there, so its tokens per correct result are undefined.
This earlier run compared Spring AI and Embabel. See the [four-way comparison](docs/four-way-pilot.md) for the subsequent LangChain4j results.

## New algorithms over existing Spring services

One Action handled customer recovery, regional medians and constrained product
allocation. [The recovery study](docs/recovery-pilot.md) covers usage, coding time,
maintenance and comparable JVM approaches. GPT-6 Luna ran three jobs on two portfolios twice.

| Route | Right | Model calls / question | Tokens / question | List USD / question | Median time |
| --- | ---: | ---: | ---: | ---: | ---: |
| Embabel Code Mode | 10/12 (83.3%) | 1.0 | 1,268 | $0.00045413 | 5.408 s |
| Embabel tools | 0/12 (0%) | 2.0 | 1,864 | $0.00015120 | 1.804 s |
| Spring AI tools | 2/12 (16.7%) | 3.4 | 3,885 | $0.00018009 | 2.843 s |
| PREFETCH | 0/12 (0%) | 1.0 | 899 | $0.00011423 | 1.047 s |

The last row is a separate control that supplied all three service replies up front.
Code Mode cost more per attempt, even with fewer tokens than the tool loops.
On new data the saved programs passed **40/60** replays. Moving a deadline check
upstream in the test raised that to **60/60**. [See the silent failure](docs/recovery-pilot.md#the-deadline-failure)
before drawing conclusions from the smaller SQL pilot below.

## GPT-6 Luna · four SQL pilot cases, two runs each

Code Mode averaged **864 tokens per question**, about 73% fewer than either tool loop.
It passed all eight trials. The program chose subsequent reads inside the worker, so
intermediate service replies stayed out of the model conversation.

See [the generated JavaScript calling Spring beans](docs/application-lines.md#how-generated-javascript-calls-existing-spring-beans).
One unchanged refund program followed the current Spring proxy targets as an incident
reached its deadline and then closed.

| Route | Right | Model calls / question | Tokens / question | List USD / question | Median time |
| --- | ---: | ---: | ---: | ---: | ---: |
| Embabel Code Mode | 8/8 (100%) | 1.0 | 864 | $0.00022780 | 2.913 s |
| Embabel tools | 7/8 (87.5%) | 3.0 | 3,216 | $0.00040731 | 3.926 s |
| Spring AI tools | 5/8 (62.5%) | 3.0 | 3,204 | $0.00038459 | 4.104 s |

Each route attempted the same synthetic outreach cases, including an empty store and a
query-only control. “Right” requires both the typed answer and the required service calls
in dependency order. The means include failed trials. Calls count model requests.
Tokens include input, cache reads, cache writes and output, counting each once.
Time covers the whole trial, including local worker startup for Code Mode. Prices are
API list estimates. Actual charges are unknown.

This is a small pilot. On GPT-4.1 mini, every route failed every nonempty trial.
See the [matched results and per-trial records](docs/matched-pilot.md) and the
[application code comparison](docs/application-lines.md). Code Mode took 25 lines for
two jobs, versus 24–28 for dynamic tools and 51 for a fixed Action.

</details>

## Review this change

Code mode lets an Action ask a model for a program and run it against the application's own
services. See the [comparison matrix](docs/framework-comparison.md) beside typed Actions, tool loops and
direct-return tools, and the [query and service demo](docs/query-and-services.md) for the main example.
The [review guide](docs/review-guide.md) has the rest. The [team presentation (PDF)](docs/code-mode-review.pdf) covers the framework comparison and product review.

[Seven follow-on features](docs/future-work.md) cover saving a program, tracing a run,
sharing approved versions and recovering interrupted work. Which two would you use first?

| Question | Short answer |
| --- | --- |
| What does a developer gain | A new question can run without a new method. The program decides its next call from real replies inside the worker, and replies need not reach the authoring model. |
| Who runs the Action | The agent executes a registered Action. In a planned workflow the planner can choose it. The planner does not select guest calls. |
| Who opts into code mode | The developer, with `context.codeMode()` inside that Action. |
| Who chooses the callable methods | The application can enable discovery of all annotated reads, declare a typed scope or pass injected beans. |
| Who writes the program and who decides calls | A model writes it, or the developer supplies one that was human-written or generated earlier. Once running, the program picks which approved calls to make and the host checks each call against the application's grants and advice. |
| Existing capabilities | Actions, tool loops, direct-return tools and supervisors stay as they are. A single query or a stable rule is often better served by them. |
| Additions | A scope annotation, the `codeMode()` entry point, a provider SPI and outcome types in the Agent API. Workers, providers and the sandbox are prototypes. |
| Standalone sandbox | Runs a supplied program with no agent, Spring or model. Providers are chosen separately. |

The main example is one registered Action with a combined query and services program. Both live
tool loops answered the same question for comparison, and the demo page has every trace. Breadth cases follow below with links.
The [current branch comparison](https://github.com/embabel/embabel-agent/compare/1ea24dadec3047571249c701fed293297bf1066c...james/feat/code-mode-query-beans)
uses the tested main revision. The [original comparison](https://github.com/embabel/embabel-agent/compare/7c224f2a1f7650170997154a0682a064a49942ac...a3e2188e265a258f5f063127e4b1a386513d7094)
preserves the earlier review baseline.
Recorded runs and traces are readable on GitHub. Running anything yourself is optional,
and the [review guide](docs/review-guide.md) lists build order, opt-in hazards and a copyable prompt for a coding agent.

**Start with the [query and service demo](docs/query-and-services.md).**
A model wrote SQL and JavaScript inside a registered Action. The JavaScript
ran on another machine, asked the application for aggregated sales and used
the totals to choose its next Spring calls. We changed an order, closed an
incident and tried an empty result. The model wrote one draft live and the
three later cases replayed it. Both native tool loops made fresh live decisions in all four cases.

- **Observed change.** Pending order O2 dropped C17 to 750, so the same draft skipped the
  incident check and made [5 calls instead of 6](docs/query-and-services.md#what-happened-when-the-data-changed).
  See the [recorded calls](services/flows/follow-up/remote.txt).
- **Limit.** The tool-loop adapter calls the catalog directly and skips the worker policy path,
  so the comparison shows [no policy parity](docs/query-and-services.md#did-we-give-the-tools-a-fair-shot).
  It is one question on synthetic fixtures, with no cost or speed result.

Which customers qualify for a renewal discount? We already have services that can answer that.
Now ask a slightly different question. Which renewing customers placed fewer orders than the median?

We didn't write a method for the second question. We gave the model the same three services and
asked it to write a program. Here’s the [same Action with the native API](services/examples/languages/RenewalComparison.kt).

```kotlin
@Action
@AchievesGoal(description = "Produce a renewal report")
fun review(request: UserInput, context: OperationContext): RenewalReport =
    context.codeMode().withServices(customers, orders, pricing).createObject<RenewalReport>(request.content)
```

In the [earlier recorded run](services/flows/renewals/js/median/trace.txt), the model wrote
[JavaScript](services/flows/renewals/js/median/program.js) that ran on another machine.
It called `customerService.renewing()` once and `orderService.completed(id)` three times.
The Spring proxies ran in our application. The program calculated the median, skipped the pricing
service entirely and returned C25. You can [read the prompt](services/flows/renewals/js/median/prompt.txt)
to see what we gave the model. The recording predates native Action registration.

**What changed was the program.** We replayed all three drafts through one registered
Action. Every call returned a `RenewalReport`. We then gave the same reads and tasks
to Embabel's ordinary and parallel tool loops. Both got the same answers in the
scripted comparison. For the top customer, the loops even made one fewer call.
[See who decided to skip a call](docs/what-changes.md) and what the developer
had to implement in each case.

We tried it with [SQL and Cypher](docs/query-beans.md) too. A user asked about
refunds. The model wrote a three-table query. For a different report it wrote four
CTEs and a window function to keep ties. Both went through the same Spring method.
The database did the arithmetic and we got back typed rows.
[Compare the samples](docs/sample-comparison.md). We also asked two independent
model sessions to find customers who beat their regional average. One wrote SQL,
the other wrote JavaScript containing SQL. [Both drafts worked](docs/sample-comparison.md#can-the-model-write-the-query-either-way).
For one query Embabel's existing direct-return tool is a strong choice.

## What does the application have to do?

Register a [programming environment](docs/api-review.md#start-with-a-registered-environment)
or [enable discovery of all annotated Spring reads](docs/api-review.md#let-spring-find-the-reads). To set a narrower default,
declare [`@CodeModeScope` on the agent or Action](docs/api-review.md#declare-a-scope-once).
That leaves the [investigation Action](services/examples/environment/InvestigationTest.kt) with one line.

```kotlin
context.codeMode().createObject<Investigation>(request.text)
```

The host resolves the current caller's services for each invocation. A declaration selects what
the model can see. It grants nothing. Method security and result checks apply only where the
application supplies grants and advice. The application also decides what data can leave it, and
a remote worker operator receives the replies the program requests. `createObject` runs reads and
checks only the result's shape. To run writes, the application grants specific operations and uses
`run` with an assessment, which [checks business evidence and reports the effect](docs/api-review.md#example-of-an-assessed-write).

## What if I already have the program?

Skip the model. Supply source or retain a compatible program and run it with new input.
The [standalone sandbox](sandbox/README.md) works without an agent process, Spring or a model.
A supplied program can be human-written or generated earlier. Running it skips a new model generation.
It carries no permissions, so the host checks it against the current contract on each run.
A stored program differs from a test that scripts the author to replay a draft.

| I want to… | Start here |
| --- | --- |
| Write an Action in Kotlin or Java | [Code mode API](docs/api-review.md) and [calling services](services/README.md) |
| Run generated JavaScript against scoped Spring beans | [GraalVM service worker](providers/javascript-isolate/README.md#service-worker) |
| Run a calculation with no callbacks | [Local execution options](docs/local-execution.md) |
| See a model write SQL, Cypher or virtual Cypher | [Query services and their limits](docs/query-beans.md) |
| Check what happens on a denied call, a lost reply or a retry | [Method security](docs/method-security.md), [transactions](services/transactions.md) and [test results](docs/qualification.md) |
| Implement a language or a worker | [Architecture and SPIs](docs/architecture.md), [sample provider](providers/integer/README.md) and [language comparison](docs/renewal-results.md) |
| Review the design | [Alternatives we considered](docs/alternatives.md), [team review](docs/team-review.md) and [open issues](docs/native-review.md) |

## Build and run

The [framework API](../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/codemode)
is experimental. It builds with Embabel Agent. The adapters, workers and examples here have
their own Maven build with deployment disabled. See the [release plan](docs/delivery-and-release.md)
for what we would ship separately.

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

**Replay of the saved fixture, not a live run.** This runs the saved median program on seven
datasets with no model call.

```sh
CODE_MODE_RENEWAL_REPLAY=true mvn -Dtest=JavaScriptMedianReplayTest test
```

**Live run.** Set `CODE_MODE_RENEWAL_AUTHOR` to the absolute path of a trusted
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
