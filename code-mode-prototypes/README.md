# Code mode and the standalone sandbox

**Start with the [query and service demo](docs/query-and-services.md).**
A model wrote SQL and JavaScript inside a registered Action. The JavaScript
ran on another machine, asked the application for aggregated sales and used
the totals to choose its next Spring calls. We changed an order, closed an
incident and tried an empty result. We also ran both native tool loops.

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
and choose which methods a program may call. If the same selection applies every time,
declare [`@CodeModeScope` on the agent or Action](docs/api-review.md#declare-a-scope-once).
That leaves the [investigation Action](services/examples/environment/InvestigationTest.kt) with one line.

```kotlin
context.codeMode().createObject<Investigation>(request.text)
```

The host resolves the current caller's services for each invocation. A declaration limits what
the model can see. The host still has to authorize each call, decide what data can leave the
application and check what comes back. `createObject` exposes reads only. For writes, the
application grants specific operations and [assesses the result](docs/api-review.md#example-of-an-assessed-write).

## What if I already have the program?

Skip the model. Supply source or retain a compatible program and run it with new input.
The [standalone sandbox](sandbox/README.md) works without an agent process, Spring or a model.
A saved program carries no permissions. The host checks it against the current contract on each run.

| I want to… | Start here |
| --- | --- |
| Write an Action in Kotlin or Java | [Code mode API](docs/api-review.md) and [calling services](services/README.md) |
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
uses JDK 25. From the repository root, install the matching framework snapshot first.

```sh
mvn -pl embabel-agent-api -am -DskipTests install
mvn -pl embabel-agent-api -Dtest=CodeModeScopeRegistrationTest,SpringCodeModeProviderTest,OperationContextCodeModeTest,OperationContextCodeModeJavaTest test
cd code-mode-prototypes
mvn clean test
python3 tools/check-qualification.py local
```

The default tests need no model credentials or remote machine. Some run JavaScript in a child JVM
with your OS permissions. Use synthetic data and trusted fixtures. See the
[security review](docs/hardening.md) before choosing a worker.

If Maven can't find `CodeModeRequest` or `Receipt`, rebuild the API and the examples from the
same checkout in the same Maven repository. An earlier build can have the same snapshot version.
The examples also depend on the published 1.5.5 skills interfaces.

## Reproduce the JavaScript comparison

Configure the [remote Docker worker](services/remote.md#reproduce-on-another-machine).
To test the saved median program against seven datasets without making a model call, run
this from `code-mode-prototypes/`.

```sh
CODE_MODE_RENEWAL_REPLAY=true mvn -Dtest=JavaScriptMedianReplayTest test
```

To generate fresh programs, set `CODE_MODE_RENEWAL_AUTHOR` to the absolute path of a trusted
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
