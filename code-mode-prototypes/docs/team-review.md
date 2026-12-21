# Code mode and the sandbox for team review

For a quick review, use the [review guide](review-guide.md), which has a fast path, hazards and a copyable
agent prompt. See the [framework comparison](framework-comparison.md) for how this sits beside tool loops
and typed Actions. [Compare the branch with its merge base](https://github.com/embabel/embabel-agent/compare/7c224f2a1f7650170997154a0682a064a49942ac...james/feat/code-mode-query-beans)
(`7c224f2a1f7650170997154a0682a064a49942ac` to `james/feat/code-mode-query-beans`).
Everything below works from this branch alone and is readable on GitHub without credentials.

[Start with the combined report](query-and-services.md). It shows the Action, the
model's own code and each call through the Spring proxies. We gave the same job
to the default and parallel tool loops. The model can write the SQL either way.
The difference shows up after the database returns the totals. The blocking
Spring AI example separately checks [proxy advice](what-changes.md#what-happens-to-our-spring-advice).
It preselects the method, so it can't answer [who chooses the next call](query-and-services.md#who-chooses-which-methods-run).

We asked which renewing customers had fewer orders than the median. We gave the
model the [service descriptions and result type](../services/flows/renewals/js/median/prompt.txt).
We didn't give it a single customer ID or order count.

The model wrote [this program](../services/flows/renewals/js/median/program.js).
A worker on another machine asked our Spring proxies for the customers and their
counts. It worked out the median and returned [C25](../services/flows/renewals/js/median/trace.txt).
The authoring model never needed to see the replies.

**Now change the question.** Who has the most orders among the customers who
qualify for a discount? Same Action. Same `RenewalReport`. A [different program](../services/flows/renewals/js/top/program.js)
kept track of the winner. We didn't implement either report.

An ordinary tool loop can answer new questions too. [We ran both Embabel loops](what-changes.md#what-happened-when-we-ran-the-tool-loops)
with a scripted model that did the math in Java. The loops used the replies in
their next decision and made one fewer call for the ranking. The generated program
made those decisions inside the worker. A typed criteria Action can keep that
work in process if its operators already cover what the user wants.

**Now give it a reporting service.** We asked about refunds, tied leaders and
everyone over a minimum. The model wrote a different query for each question.
One call to the same method could mean three joined tables or a ranking window
over four CTEs. In [nine local pairs](sample-comparison.md#could-we-just-make-the-query-method-a-tool)
an ordinary tool returned the same typed rows when we supplied the exact SQL.
For [a fourth question](sample-comparison.md#can-the-model-write-the-query-either-way)
two model sessions wrote independent drafts without a suggested strategy. A
worker, an ordinary tool loop and `returnDirect` agreed on all five inputs.

[Compare the other examples](sample-comparison.md). The graph, renewal watchlist,
venue search and payout cases each put a different part of the work in the
program. The payout still required us to implement the split a second time to
check it.

## What I'd like us to decide

1. **What belongs in Embabel Agent?** My preference is to keep the [Action API](api-review.md),
   [provider contracts and host checks](architecture.md) in the framework and release the
   execution providers separately. The [alternatives](alternatives.md) explain how we got here.
2. **What should work out of the box?** I'd start with bounded local calculations.
   For a program that calls application services, I'd want the application to choose
   its worker and explicitly approve the methods it can call.
3. **When are we comfortable with writes?** In one [retry test](qualification.md#one-action-history-entry-two-commits)
   the Action history showed one entry. The database had two shipping labels.
   I'd ship a read-only preview first and keep [write recovery](delivery-and-release.md)
   as a separate decision.

Start with the [Kotlin Action](../services/examples/environment/InvestigationTest.kt)
or [Java example](../services/examples/java/JavaInvocationTest.java).
The [native review](native-review.md) separates the five generated programs from the
[supervisor tests](qualification.md#supervisor-and-test-context-verification).
The framework builds the API on this branch. The workers still build separately.
The starter modules and independent repositories are proposals.

For a local demo, [run the JavaScript isolate](local-execution.md#reproduce) on JDK 25.
Its nine tests are in `JavaScriptIsolateTest` and don't use a model or Docker. Compare the
[live median run](local-execution.md) with the four answers the host accepted.

## What could work out of the box?

| Execution choice | What a developer can rely on | What still needs review |
| --- | --- | --- |
| [**Bounded arithmetic**](../providers/integer/README.md) | A closed set of integer operations over one supplied value, with bounded source, steps and stack. No loops, host calls, service objects, reflection or I/O in the language. | It shares the application's process, memory and failure modes. Bound request size and concurrency before evaluation. Independently check any consequential result. |
| [**Isolated JavaScript in process**](../providers/javascript-isolate/README.md) | The tested GraalVM `UNTRUSTED` configuration uses a fresh guest VM inside a stock JDK 25 process. JSON enters and a checked integer leaves. No callbacks. | Deployment needs a matching native image. CPU and heap budgets have limits. Validate each supported platform. |
| [**GraalVM service worker**](../providers/javascript-isolate/README.md#service-worker) | A JDK 25 child runs JavaScript with `UNTRUSTED`. The host checks JSON callbacks and dispatches to scoped Spring proxies on the caller thread. | Protect the native image and extraction path, cap concurrent workers and restrict the OS account. A `NO_NETWORK` requirement is refused. |
| **Local JavaScript fixture** | [Rhino](../sandbox/examples/worker/RhinoProvider.kt) runs in a child JVM with a watchdog. | The child has the user's OS authority. Use trusted fixtures and synthetic data. It cannot satisfy `NO_NETWORK`. |
| **Remote example** | A [disposable container](../services/examples/remote/RemoteProvider.kt) runs a worker with restricted networking and resources. | The operator, worker and image remain trusted. Approved data leaves the application. A source digest checks consistency only. |

In the local evaluator, a caller can multiply a number by three, add ten and clamp the
score to 0–100. In postfix notation, each operator follows its operands.

```kotlin
val score = IntegerExpressions.evaluate("input 3 * 10 + 0 max 100 min", 12L)
// 46
```

**Keep the two entry points distinct.** Direct evaluation is appropriate for a closed data
language. [The sandbox contract][contract] always requires a separate process, host-mediated
calls and a worker timeout. The `LocalIntegerProvider` runs the same arithmetic
in a fresh JVM. Refuse a missing language or control. Never fall back to an in-process
engine or silently switch providers. The [value API](../sandbox/main/api/ValueSandbox.kt) has a
separate program binding. It cannot accept a worker program, invoke service methods or use an
ambient SpEL, SCI or JVM interpreter.

## Two ways to use the worker prototype

### Ask for a program inside an Action

The agent executes a registered Action. In a planned workflow the planner can choose it, but it does not select guest calls.
The developer opts into code mode by calling `context.codeMode()` inside it. The [investigation agent](../services/examples/environment/InvestigationTest.kt)
uses an agent default for the investigation and a smaller Action scope for triage.
`ESCALATE` names the support Action. The application registers the [provider bean](api-review.md#start-with-a-registered-environment) once.

```kotlin
@Agent(description = "Investigate a customer incident", actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
@CodeModeScope(
    Blackboard::class, Services::class, Tools::class, Knowledge::class, Ai::class,
    actions = [ESCALATE], agents = ["support"],
)
class Investigator {
    @Action
    @AchievesGoal(description = "Return an investigation with a suggested handoff")
    fun investigate(request: UserRequest, context: OperationContext): Investigation =
        context.codeMode().createObject<Investigation>(request.text)

    @Action
    @CodeModeScope(Blackboard::class, Services::class, Tools::class, actions = [ESCALATE], agents = ["support"])
    @AchievesGoal(description = "Return a triage summary")
    fun triage(request: UserRequest, context: OperationContext): Triage =
        context.codeMode().createObject<Triage>(request.text)
}
```

Compare [triage with per-call selectors](../services/examples/environment/ScopedInvestigationTest.kt).
Both paths give the authoring model and the worker five functions. Only the full investigation
gets `knowledge.search` and `ai.classify`. A declaration selects from the current
caller's catalog. It never grants a write. With a manual catalog and no declaration, use explicit
selectors or `withAllApproved()` inside the Action. The [renewal example](../services/examples/languages/RenewalComparison.kt)
uses `withServices(customers, orders, pricing)` for all three requests.

Follow the median request from [prompt](../services/flows/renewals/js/median/prompt.txt)
to [generated JavaScript](../services/flows/renewals/js/median/program.js)
to [recorded trace](../services/flows/renewals/js/median/trace.txt).
One list call and three count calls yielded C25. The test checks that answer separately.
`createObject` runs reads and checks only the report shape. Use [`run` with an assessment](api-review.md#choose-how-to-accept-the-result)
to require supporting evidence, report the effect or handle partial results.

### Run a supplied program without a model, Action or planner

This [Java test][standalone] uses a sample contract, a test worker and a supplied script.
A supplied program can be human-written or generated earlier. Running it skips a new model generation
and still needs current checks. This differs from a follow-up test that scripts the author for replay.

```java
var sandbox = new Sandbox(new RhinoProvider());
var contract = Contracts.access();
var program = Program.supplied(contract, Scripts.ACCESS);
var outcome = sandbox.run(contract, program, List.of("rec-1", "rec-2"));
```

The [contract author](../sandbox/examples/Contracts.kt) declares operations,
limits and a fresh scope that projects input, handles calls and judges the candidate.
Keep the original `Program` to run it again. The sandbox checks compatibility and binds
fresh authority each time. [Revoking access][reuse] to the second record changes the same
program's result from `ACCEPTED` to `PARTIAL`. Reuse can repeat effects.

## Where the host must intervene

[SandboxPolicy](hardening.md) defaults to allowing each phase. Bind a trusted identity and
current grant in the host. The policy predicate receives only a phase name. The application must also
check the operation, arguments and data each caller may receive. The rows below describe what the
application should supply. Embabel doesn't apply them on its own.

| Decision | Responsibility |
| --- | --- |
| Author and start | Treat tasks and signatures as disclosures to the author. Fluent generation checks admission first. Direct `ServicePrograms.write` needs its own authoring policy. Validate supplied and retained programs at execution too. |
| Call and release | Check method, arguments, budget and current authority before dispatch. Recheck before releasing the reply. A release receipt cannot establish delivery. [Two denied replies][denied] differ because one write already ran. |
| Accept and publish | Decode and assess the candidate against host evidence. Check final access. The Action decides which facts to publish. Rejecting the answer cannot retract earlier disclosures or effects. |
| Commit | Require an explicit grant and assessment for writes. The [Spring adapter](architecture.md#transactions-and-worker-loss) invokes managed proxies on the waiting caller. Opt-in `transactional()` covers participating synchronous work. An outer transaction retains final say. Independent effects may survive. |
| Retry | Inspect receipts and `writeMayHaveRun`. [Failures just before and after commit][commit] both yield `INDETERMINATE`. Only the second leaves a committed row. Reconcile by business key before any retry. Stopping the worker cannot undo a call. |

## Proposed ownership and release order

Use a Spring Data-style split. Applications depend on stable contracts and explicitly choose
a compatible provider. Providers can patch workers on their own schedule. Maintainers must track
compatible versions and run the shared suite against every supported combination.

1. **Embabel framework**. The native entry point, registration, provider lookup and evidence types are in the Agent API. Extract the remaining standalone API, host policy and both
   worker SPIs. The [`ValueEvaluator`](../sandbox/main/spi/ValueEvaluator.kt)
   SPI takes source and projected JSON with no host port. [`ServiceLanguage`][language] validates the contract, describes the calling convention
   and links source. [`SandboxProvider`][provider] advertises a versioned language and controls,
   starts an attempt, uses a synchronous host port one call at a time, and returns a handle
   for completion, cancellation and cleanup.
2. Build **Embabel integrations** for Action authoring and service catalogs over the standalone
   runtime. Keep Spring proxy, identity and transaction handling in an optional integration.
   Preserve use without a model or Spring container. Start with reads. Require separate
   review of each write path.
3. Publish an **Embabel conformance kit** with tests for language mismatch, missing controls,
   stale authority, malformed replies, call limits, late callbacks, loss and write evidence.
   Passing them establishes protocol behavior. Verify isolation and resource limits separately
   for each deployment.
4. Ship the bounded evaluator and isolated workers in separate **provider repositories**. Each owns its runtime dependencies, packaging, transport,
   limits and compatibility declarations. Bundle only the bounded evaluator in the proposed
   starter. Keep general execution opt-in.

## Run the review demos

Use JDK 21 and Maven for these tests. Follow the [dependency setup](../README.md#build-and-run) first.
Use a fresh shell without `CODE_MODE_*` settings so the tests run local fixtures only. The
examples use scripted drafts or supplied programs, so this is a replay of fixtures and not a live model run.

```sh
cd code-mode-prototypes
mvn -Dtest=InvestigationTest,ScopedInvestigationTest,DeclaredScopeTest,JavaInvocationTest,CodeModeUseCasesTest,JavaCodeModeTest,ServicePolicyParityTest,TransactionPolicyTest,LanguageAdmissionTest test
```

- For the **Action**, compare `target/flows/triage_local.txt` and `target/flows/declared-triage_local.txt`. Both expose five signatures and only the support handoff.
- In the **standalone sandbox**, compare Ghent's three supported places out of five with Antwerp's two
  accepted places from the same source. Removing a required operation refuses reuse.
- For **write safety**, inspect the denied writes and commit tests above. A language mismatch also
  refuses the request before generation. See [qualification](qualification.md) for the scope of each test run.

For an optional remote demo, follow the [Docker setup](../services/remote.md#reproduce-on-another-machine)
and set `CODE_MODE_SANDBOX_SSH`. Then run `CODE_MODE_RENEWAL_REPLAY=true mvn -Dtest=JavaScriptMedianReplayTest test` from the module.
This is a replay of the saved draft on seven fresh datasets, not a live run. Compare [recorded results](renewal-results.md)
or [generate new drafts](../README.md#reproduce-the-javascript-comparison) with a trusted
author executable. Fresh calls can incur charges and produce different results.

## Optional history

Nothing above depends on these older branches. See the [qualification report](qualification.md#native-action-api-verification)
for this branch's counts and commands. The branches preserve earlier experiments. The earlier [worker baseline][baseline]
passed 139 prototype tests with 37 opt-in skips. The JavaScript isolate and live local median proof ran separately.
The [remote service bridge](../services/examples/live/LiveCaller.kt)
is an opt-in demo for an embedding host. It requires a controller on stdin. A reported callback failure
can follow a committed effect. Keep reconciliation in the application.

| Older branches | Review focus |
| --- | --- |
| [Team review](https://github.com/embabel/embabel-agent/tree/james/docs/code-mode-team-guide/code-mode-prototypes) · [JVM arithmetic](https://github.com/embabel/embabel-agent/tree/james/feat/code-mode-jvm-evaluator/code-mode-prototypes/providers/integer) · [JS isolate](https://github.com/embabel/embabel-agent/tree/james/feat/code-mode-jvm-script/code-mode-prototypes/providers/javascript-isolate) | Review the [in-process boundaries and measurements](local-execution.md). Which optional starter should ship first? |
| [Live caller example](../services/examples/live/LiveCaller.kt) | Follow the two annotated calls and the proxy advice. What counts as sufficient evidence to retry? |
| [Hardening](https://github.com/embabel/embabel-agent/tree/james/feat/code-mode-hardening/code-mode-prototypes) · [Contract change](https://github.com/embabel/embabel-agent/commit/488cb1f681787c42afda3f3f76e03d36ffe512f6) · [Transport change](https://github.com/embabel/embabel-agent/commit/e1f6c2f42751eb08ec1612cfc1dfa1790b2b69ad) | Start with the [policy and failure cases](hardening.md). Which controls should every deployment require? |
| [Combined API review](https://github.com/embabel/embabel-agent/tree/james/feat/code-mode-query-beans/code-mode-prototypes/docs) · [Shared runtime](https://github.com/embabel/embabel-agent/tree/james/feat/code-mode-runtime/code-mode-prototypes) | Review the [Kotlin and Java API](api-review.md) and [execution sequence](architecture.md). Which Actions should opt into the full catalog with `withAllApproved()`? |
| [SpEL](https://github.com/embabel/embabel-agent/tree/james/feat/code-mode-spel/code-mode-prototypes) · [SCI](https://github.com/embabel/embabel-agent/tree/james/feat/code-mode-sci/code-mode-prototypes) | Compare the [failed median and successful variants](renewal-results.md#where-the-median-broke). These adapters cover the renewal contract only. |

[baseline]: https://github.com/embabel/embabel-agent/tree/cc8a788308cc49a642b13382ca70fb427cc85e25/code-mode-prototypes
[contract]: ../sandbox/main/api/ProgramContract.kt
[action]: ../services/examples/languages/RenewalComparison.kt
[standalone]: ../sandbox/examples/java/JavaCodeModeTest.java
[reuse]: ../sandbox/examples/CodeModeUseCasesTest.kt
[denied]: ../services/examples/remote/ServicePolicyParityTest.kt
[commit]: ../services/examples/aop/TransactionPolicyTest.kt
[language]: ../services/main/spi/ServiceLanguage.kt
[provider]: ../sandbox/main/spi/SandboxProvider.kt
