# Team review of Embabel code mode and the sandbox

**Experimental framework API.** A Kotlin or Java Action can call [`context.codeMode()`](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/common/OperationContext.kt) directly. [`@CodeModeScope`](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/annotation/CodeModeScope.kt) is resolved during agent registration. An application provides a [`CodeModeProvider`](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/codemode/CodeModeProvider.kt) on its platform. No agent constructor parameter, delegation clause or default worker is required.

Read the [red-team findings and product review](native-review.md) for the fixes and remaining release questions. The [five generated programs](native-review.md#what-ran-remotely) and [supervisor checks](qualification.md#supervisor-and-test-context-verification) have separate evidence. Start with the [working agent](../alternative-g-service-catalog/examples/environment/InvestigationTest.kt), [Java example](../alternative-g-service-catalog/examples/java/JavaInvocationTest.java) and [API decisions](api-review.md#decisions-for-maintainers). The [delivery plan](delivery-and-release.md) and [native verification results](qualification.md#native-action-api-verification) explain why writes still have a separate release gate. The retry experiment committed two labels for one Action history entry.

**Decision requested.** Keep the application API, provider contracts, host enforcement and
framework integrations in Embabel. Release execution providers independently. Offer a
bounded evaluator for local arithmetic and an opt-in JavaScript isolate for pure
calculations. Require an explicitly selected worker for programs that call services.

A renewal analyst asks for the eligible customers today and the customers below the median
order count tomorrow. One Action can support both questions. The model chooses a computation
over three approved reads. The host decides which calls may run and which answers it will use.
For a fixed rule, ordinary application code is easier to test.

The [worker baseline at `cc8a7883`][baseline] predates the native API. On this branch, the Agent API and method registration build in the framework reactor. The execution adapter and provider examples still build separately. The independent repositories and starters below are proposals.

**Five-minute demo.** Run the [local JavaScript example](local-execution.md#reproduce) on JDK 25.
No model or Docker is required for its nine tests. The [live median run](local-execution.md)
shows the exact code a model wrote and the four answers the host accepted.

## What could work out of the box?

| Execution choice | What a developer can rely on | What still needs review |
| --- | --- | --- |
| [**Bounded arithmetic**](../providers/integer/README.md) | A closed set of integer operations over one supplied value, with bounded source, steps and stack. No loops, host calls, service objects, reflection or I/O in the language. | It shares the application's process, memory and failure modes. Bound request size and concurrency before evaluation. Independently check any consequential result. |
| [**Isolated JavaScript in process**](../providers/javascript-isolate/README.md) | The tested GraalVM `UNTRUSTED` configuration uses a fresh guest VM inside a stock JDK 25 process. JSON enters and a checked integer leaves. No callbacks. | Deployment needs a matching native image. CPU and heap budgets have limits. Validate each supported platform. |
| **Local JavaScript fixture** | [Rhino](../alternative-f-typed-sandbox/examples/worker/RhinoProvider.kt) runs in a child JVM with a watchdog. | The child has the user's OS authority. Use trusted fixtures and synthetic data. It cannot satisfy `NO_NETWORK`. |
| **Remote example** | A [disposable container](../alternative-g-service-catalog/examples/remote/RemoteProvider.kt) runs a worker with restricted networking and resources. | The operator, worker and image remain trusted. Approved data leaves the application. A source digest checks consistency only. |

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
engine or silently switch providers. The [value API](../alternative-f-typed-sandbox/main/api/ValueSandbox.kt) has a
separate program binding. It cannot accept a worker program, invoke service methods or use an
ambient SpEL, SCI or JVM interpreter.

## Two ways to use the worker prototype

### Ask for a program inside an Action

The [investigation agent](../alternative-g-service-catalog/examples/environment/InvestigationTest.kt)
uses an agent default for the investigation and a smaller Action scope for triage.
`ESCALATE` names the support Action. The application registers the [provider bean](api-review.md#start-with-a-registered-environment) once.

```kotlin
@Agent(description = "Investigate a customer incident", actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
@CodeModeScope(
    "blackboard.caseFile", "services.accountTier", "tools.incident", "knowledge.search", "ai.classify",
    actions = [ESCALATE], agents = ["support"],
)
class Investigator {
    @Action
    @AchievesGoal(description = "Return an investigation with a suggested handoff")
    fun investigate(request: UserRequest, context: OperationContext): Investigation =
        context.codeMode().createObject<Investigation>(request.text)

    @Action
    @CodeModeScope("blackboard.caseFile", "services.accountTier", "tools.incident", actions = [ESCALATE], agents = ["support"])
    @AchievesGoal(description = "Return a triage summary")
    fun triage(request: UserRequest, context: OperationContext): Triage =
        context.codeMode().createObject<Triage>(request.text)
}
```

Compare [triage with per-call selectors](../alternative-g-service-catalog/examples/environment/ScopedInvestigationTest.kt).
Both paths give the author and worker five functions. Only the full investigation
gets `knowledge.search` and `ai.classify`. A declaration selects from the current
caller's catalog. It never grants a write. Without a declaration, use explicit
selectors or `withAllApproved()` inside the Action. The [renewal example](../alternative-g-service-catalog/examples/languages/RenewalComparison.kt)
uses `withServices(customers, orders, pricing)` for all three requests.

Follow the median request from [prompt](../alternative-g-service-catalog/flows/renewals/js/median/prompt.txt)
to [generated JavaScript](../alternative-g-service-catalog/flows/renewals/js/median/program.js)
to [recorded trace](../alternative-g-service-catalog/flows/renewals/js/median/trace.txt).
One list call and three count calls yielded C25. The test checks that answer separately.
`createObject` checks the report shape. Use [`run` with an assessment](api-review.md#choose-how-to-accept-the-result)
to require supporting evidence or handle partial results.

### Run a supplied program without a model, Action or planner

This [Java test][standalone] uses a sample contract, a test worker and a supplied script.

```java
var sandbox = new Sandbox(new RhinoProvider());
var contract = Contracts.access();
var program = Program.supplied(contract, Scripts.ACCESS);
var outcome = sandbox.run(contract, program, List.of("rec-1", "rec-2"));
```

The [contract author](../alternative-f-typed-sandbox/examples/Contracts.kt) declares operations,
limits and a fresh scope that projects input, handles calls and judges the candidate.
Keep the original `Program` to run it again. The sandbox checks compatibility and binds
fresh authority each time. [Revoking access][reuse] to the second record changes the same
program's result from `ACCEPTED` to `PARTIAL`. Reuse can repeat effects.

## Where the host must intervene

[SandboxPolicy](hardening.md) defaults to allowing each phase. Bind a trusted identity and
current grant in the host. The policy predicate receives only a phase name. The application must also
check the operation, arguments and data each caller may receive.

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
   worker SPIs. The [`ValueEvaluator`](../alternative-f-typed-sandbox/main/spi/ValueEvaluator.kt)
   SPI takes source and projected JSON with no host port. [`ServiceLanguage`][language] validates the contract, describes the calling convention
   and links source. [`SandboxProvider`][provider] advertises a versioned language and controls,
   starts an attempt, uses a synchronous host port one call at a time, and returns a handle
   for completion, cancellation and cleanup.
2. **Embabel integrations** — Layer Action authoring and service catalogs over the standalone
   runtime. Keep Spring proxy, identity and transaction handling in an optional integration.
   Preserve use without a model or Spring container. Start with reads. Require separate
   review of each write path.
3. **Embabel conformance kit** — Publish shared tests for language mismatch, missing controls,
   stale authority, malformed replies, call limits, late callbacks, loss and write evidence.
   Passing them establishes protocol behavior. Verify isolation and resource limits separately
   for each deployment.
4. **Provider repositories** — Ship the bounded evaluator and isolated workers in separate
   implementation repositories. Each owns its runtime dependencies, packaging, transport,
   limits and compatibility declarations. Bundle only the bounded evaluator in the proposed
   starter. Keep general execution opt-in.

## Run the review demos

Use JDK 25 and Maven. Follow the [dependency setup](../README.md#build-and-run) first.
Run from the repository root with `G_SANDBOX_SSH` unset for local fixtures. The
examples use scripted drafts or supplied programs.

```sh
cd code-mode-prototypes
mvn -Dtest=InvestigationTest,ScopedInvestigationTest,DeclaredScopeTest,JavaInvocationTest,CodeModeUseCasesTest,JavaCodeModeTest,ServicePolicyParityTest,TransactionPolicyTest,LanguageAdmissionTest test
```

- **Action** — Compare `G.triage/local` and `G.declared-triage/local`. Both expose five signatures and only the support handoff.
- **Standalone** — Compare Ghent's three supported places out of five with Antwerp's two
  accepted places from the same source. Removing a required operation refuses reuse.
- **Safety** — Inspect the denied writes and commit tests above. A language mismatch also
  refuses the request before generation. See [qualification](qualification.md) for the scope of each test run.

For an optional remote demo, follow the [Docker setup](../alternative-g-service-catalog/README.md#reproduce-on-another-machine).
Run `G_RENEWAL_REPLAY=true mvn -Dtest=JavaScriptMedianReplayTest test` from the module.
It runs the saved draft on seven fresh datasets. Compare [recorded results](renewal-results.md)
or [generate new drafts](../README.md#reproduce-the-javascript-comparison) with a trusted
author executable. Fresh calls can incur charges and produce different results.

## Branches and review notes

Review the current [native integration](https://github.com/embabel/embabel-agent/tree/james/feat/code-mode-query-beans/code-mode-prototypes) or its [method security branch](https://github.com/embabel/embabel-agent/tree/james/test/code-mode-method-security/code-mode-prototypes). See the [qualification report](qualification.md#native-action-api-verification) for current counts and commands. The other branches below preserve earlier experiments. The [worker baseline][baseline] passed 139 prototype tests with 37 opt-in skips. The JavaScript isolate and live local median proof ran separately. The [remote service bridge](../alternative-g-service-catalog/examples/live/LiveCaller.kt)
is an opt-in demo for an embedding host. It requires a controller on stdin. A reported callback failure
can follow a committed effect. Keep reconciliation in the application.

| Branches | Review focus |
| --- | --- |
| [Team review](https://github.com/embabel/embabel-agent/tree/james/docs/code-mode-team-guide/code-mode-prototypes) · [JVM arithmetic](https://github.com/embabel/embabel-agent/tree/james/feat/code-mode-jvm-evaluator/code-mode-prototypes/providers/integer) · [JS isolate](https://github.com/embabel/embabel-agent/tree/james/feat/code-mode-jvm-script/code-mode-prototypes/providers/javascript-isolate) | Review the [in-process boundaries and measurements](local-execution.md). Which optional starter should ship first? |
| [Live caller](https://github.com/embabel/embabel-agent/tree/james/test/code-mode-live-caller/code-mode-prototypes/alternative-g-service-catalog/examples/live) | Follow the two annotated calls and the proxy advice. What counts as sufficient evidence to retry? |
| [Hardening](https://github.com/embabel/embabel-agent/tree/james/feat/code-mode-hardening/code-mode-prototypes) · [Contract change](https://github.com/embabel/embabel-agent/commit/488cb1f681787c42afda3f3f76e03d36ffe512f6) · [Transport change](https://github.com/embabel/embabel-agent/commit/e1f6c2f42751eb08ec1612cfc1dfa1790b2b69ad) | Start with the [policy and failure cases](hardening.md). Which controls should every deployment require? |
| [Combined API review](https://github.com/embabel/embabel-agent/tree/james/feat/code-mode-query-beans/code-mode-prototypes/docs) · [Shared runtime](https://github.com/embabel/embabel-agent/tree/james/feat/code-mode-runtime/code-mode-prototypes) | Review the [Kotlin and Java API](api-review.md) and [execution sequence](architecture.md). Which Actions should opt into the full catalog with `withAllApproved()`? |
| [SpEL](https://github.com/embabel/embabel-agent/tree/james/feat/code-mode-spel/code-mode-prototypes) · [SCI](https://github.com/embabel/embabel-agent/tree/james/feat/code-mode-sci/code-mode-prototypes) | Compare the [failed median and successful variants](renewal-results.md#where-the-median-broke). These adapters cover the renewal contract only. |

[baseline]: https://github.com/embabel/embabel-agent/tree/cc8a788308cc49a642b13382ca70fb427cc85e25/code-mode-prototypes
[contract]: https://github.com/embabel/embabel-agent/blob/cc8a788308cc49a642b13382ca70fb427cc85e25/code-mode-prototypes/alternative-f-typed-sandbox/main/api/ProgramContract.kt#L25-L38
[action]: https://github.com/embabel/embabel-agent/blob/cc8a788308cc49a642b13382ca70fb427cc85e25/code-mode-prototypes/alternative-g-service-catalog/examples/languages/RenewalComparison.kt#L49-L61
[standalone]: https://github.com/embabel/embabel-agent/blob/cc8a788308cc49a642b13382ca70fb427cc85e25/code-mode-prototypes/alternative-f-typed-sandbox/examples/java/JavaCodeModeTest.java#L63-L73
[reuse]: https://github.com/embabel/embabel-agent/blob/cc8a788308cc49a642b13382ca70fb427cc85e25/code-mode-prototypes/alternative-f-typed-sandbox/examples/CodeModeUseCasesTest.kt#L83-L95
[denied]: https://github.com/embabel/embabel-agent/blob/cc8a788308cc49a642b13382ca70fb427cc85e25/code-mode-prototypes/alternative-g-service-catalog/examples/remote/ServicePolicyParityTest.kt#L58-L88
[commit]: https://github.com/embabel/embabel-agent/blob/cc8a788308cc49a642b13382ca70fb427cc85e25/code-mode-prototypes/alternative-g-service-catalog/examples/aop/TransactionPolicyTest.kt#L135-L158
[language]: https://github.com/embabel/embabel-agent/blob/cc8a788308cc49a642b13382ca70fb427cc85e25/code-mode-prototypes/alternative-g-service-catalog/main/spi/ServiceLanguage.kt#L6-L12
[provider]: https://github.com/embabel/embabel-agent/blob/cc8a788308cc49a642b13382ca70fb427cc85e25/code-mode-prototypes/alternative-f-typed-sandbox/main/spi/SandboxProvider.kt#L7-L53
