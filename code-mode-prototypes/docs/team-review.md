# The proposed preview limits code mode to approved reads

The [registered Action](query-and-services.md) runs a generated program against
Spring proxies. The [four-way comparison](four-way-pilot.md) measures model usage
and correctness. The [review guide](review-guide.md) lists the API changes,
build commands and execution requirements.

## Open questions

| Decision | Recommendation | Evidence |
| --- | --- | --- |
| API ownership | Keep scope resolution and outcomes in Agent. Package execution providers separately. | [Provider contract](architecture.md) |
| Default execution | Evaluate a limited in-JVM Lisp default in an opt-in read package. Require an explicit worker when process isolation is needed. | [Typed Lisp pilot](typed-lisp-pilot.md) |
| Draft checks | Use one language SPI and let the adapter manage LSP. Offer optional draft checks and a bounded correction before execution. | [JavaScript, Lisp and tools](language-services.md) |
| Application rules | Compose request filters, draft checks and typed result rules at registration. Keep metrics outside the result decision. | [Two API candidates](language-services.md#two-client-apis) |
| Write access | Require a recovery policy for every operation that can commit an effect. | [Duplicate shipping labels](qualification.md#one-action-history-entry-two-commits) |

## Provider options

| Execution choice | What a developer can rely on | What still needs review |
| --- | --- | --- |
| [Typed Lisp](typed-lisp-pilot.md) | Typed expressions can call selected read services from the JVM. | The interpreter shares memory with the application. Confirm distribution, maintenance and workload fit before offering a default. |
| [Bounded arithmetic fixture](../providers/integer/README.md) | A closed set of integer operations over one supplied value, with bounded source, steps and stack. No loops, host calls, service objects, reflection or I/O in the language. | It shares the application's process, memory and failure modes. Bound request size and concurrency before evaluation. Independently check any consequential result. |
| [Isolated JavaScript in process](../providers/javascript-isolate/README.md) | The tested GraalVM `UNTRUSTED` configuration uses a fresh guest VM inside a stock JDK 25 process. JSON enters and a checked integer leaves. No callbacks. | Deployment needs a matching native image. CPU and heap budgets have limits. Validate each supported platform. |
| [GraalVM service worker](../providers/javascript-isolate/README.md#service-worker) | A JDK 25 child runs JavaScript with `UNTRUSTED`. The host checks JSON callbacks and dispatches to scoped Spring proxies on the caller thread. | Protect the native image and extraction path, cap concurrent workers and restrict the OS account. A `NO_NETWORK` requirement is refused. |
| Local JavaScript fixture | [Rhino](../sandbox/examples/worker/RhinoProvider.kt) runs in a child JVM with a watchdog. | The child has the user's OS authority. Use trusted fixtures and synthetic data. It cannot satisfy `NO_NETWORK`. |
| Remote example | A [disposable container](../services/examples/remote/RemoteProvider.kt) runs a worker with restricted networking and resources. | The operator, worker and image remain trusted. Approved data leaves the application. A source digest checks consistency only. |

In the local evaluator, a caller can multiply a number by three, add ten and clamp the
score to 0–100. In postfix notation, each operator follows its operands.

```kotlin
val score = IntegerExpressions.evaluate("input 3 * 10 + 0 max 100 min", 12L)
// 46
```

Keep the two entry points distinct. Direct evaluation is appropriate for a closed data
language. The [worker contract][contract] requires a separate process, host-mediated
calls and a worker timeout. The `LocalIntegerProvider` exercises that contract
in a fresh JVM. The checked interpreter profile supports host-mediated reads
in the current JVM. Refuse a missing language or required control. Never switch
profiles on failure. The [value API](../sandbox/main/api/ValueSandbox.kt) has a
separate program binding. It cannot accept a worker program, invoke service methods or use an
ambient SpEL, SCI or JVM interpreter.

## Two ways to use the worker prototype

### Ask for a program inside an Action

The agent executes a registered Action. In a planned workflow the planner can choose it, but it does not select guest calls.
The developer opts into code mode by calling `context.codeMode()` inside it. The [investigation agent](../services/examples/environment/InvestigationTest.kt)
uses an agent default for the investigation and a smaller Action scope for triage.
`ESCALATE` names the support Action. The application registers the [provider bean](api-review.md#provider-registration) once.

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
`createObject` runs reads and checks only the report shape. Use [`run` with an assessment](api-review.md#result-acceptance)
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

## Host checks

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

1. Embabel framework. The native entry point, registration, provider lookup and evidence types are in the Agent API. Extract the remaining standalone API, host policy and both
   worker SPIs. The [`ValueEvaluator`](../sandbox/main/spi/ValueEvaluator.kt)
   SPI takes source and projected JSON with no host port. [`ServiceLanguage`][language] validates the contract, describes the calling convention,
   checks the draft and links source. [Client rules](language-services.md#two-client-apis)
   can reject a typed answer before the transaction completes. [`SandboxProvider`][provider] advertises a versioned language and controls,
   starts an attempt, uses a synchronous host port one call at a time, and returns a handle
   for completion, cancellation and cleanup.
2. Build Embabel integrations for Action authoring and service catalogs over the standalone
   runtime. Keep Spring proxy, identity and transaction handling in an optional integration.
   Preserve use without a model or Spring container. Start with reads. Require separate
   review of each write path.
3. Publish an Embabel conformance kit with tests for language mismatch, missing controls,
   stale authority, malformed replies, call limits, late callbacks, loss and write evidence.
   Passing them establishes protocol behavior. Verify isolation and resource limits separately
   for each deployment.
4. Package qualified language services and runtimes separately. Each needs a maintainer for
   dependencies, security fixes, packaging, transport and compatibility. Keep the arithmetic
   fixture in tests. Evaluate typed Lisp for an opt-in read starter with a clean JVM install.
   Keep the remote Docker recipe operator-managed.

## Local review tests

Use JDK 21 and Maven for these tests. Follow the [dependency setup](../README.md#build-and-run) first.
Use a fresh shell without `CODE_MODE_*` settings so the tests run local fixtures only. The
examples use scripted drafts or supplied programs, so this is a replay of fixtures and not a live model run.

```sh
cd code-mode-prototypes
mvn -Dtest=InvestigationTest,ScopedInvestigationTest,DeclaredScopeTest,JavaInvocationTest,CodeModeUseCasesTest,JavaCodeModeTest,ServicePolicyParityTest,TransactionPolicyTest,LanguageAdmissionTest test
```

- For the Action, compare `target/flows/triage_local.txt` and `target/flows/declared-triage_local.txt`. Both expose five signatures and only the support handoff.
- In the standalone sandbox, compare Ghent's three supported places out of five with Antwerp's two
  accepted places from the same source. Removing a required operation refuses reuse.
- For write safety, inspect the denied writes and commit tests above. A language mismatch also
  refuses the request before generation. See [qualification](qualification.md) for the scope of each test run.

For an optional remote demo, follow the [Docker setup](../services/remote.md#reproduce-on-another-machine)
and set `CODE_MODE_SANDBOX_SSH`. Then run `CODE_MODE_RENEWAL_REPLAY=true mvn -Dtest=JavaScriptMedianReplayTest test` from the module.
The test replays the saved draft on seven fresh datasets without calling a model. Compare [recorded results](renewal-results.md)
or [generate new drafts](../README.md#reproduce-the-javascript-comparison) with a trusted
author executable. Fresh calls can incur charges and produce different results.

## Earlier experiments

The original worker tests passed 139 cases and skipped 37 opt-in cases.
The JavaScript isolate and live median calculation ran separately.
The [qualification report](qualification.md#native-action-api-verification)
lists the test configurations, counts and commands.

The [remote service bridge](../services/examples/live/LiveCaller.kt) requires a
controller on standard input. A service may commit before the worker reports a
callback failure. Check the service ledger before retrying.

| Example | Review focus |
| --- | --- |
| [Integer evaluator](../providers/integer/README.md) and [JavaScript isolate](../providers/javascript-isolate/README.md) | Compare [execution limits and measurements](local-execution.md). |
| [Live caller](../services/examples/live/LiveCaller.kt) | Follow the two annotated calls and the proxy advice. |
| [Service authorization](hardening.md) and [callback dispatch](../services/remote.md#callback-sequence) | Check the [retry conditions](hardening.md#retry-conditions) and [caller-thread tests](../services/spring.md#test-results). |
| [Action API](api-review.md) and [execution sequence](architecture.md) | Check each use of `withAllApproved()` against the declared Action scope. |
| [SpEL](../services/workers/spel/README.md) and [SCI](../services/workers/sci/README.md) | Compare the [median results](renewal-results.md#median-evaluation-failure). These adapters cover only the renewal contract. |

[contract]: ../sandbox/main/api/ProgramContract.kt
[action]: ../services/examples/languages/RenewalComparison.kt
[standalone]: ../sandbox/examples/java/JavaCodeModeTest.java
[reuse]: ../sandbox/examples/CodeModeUseCasesTest.kt
[denied]: ../services/examples/remote/ServicePolicyParityTest.kt
[commit]: ../services/examples/aop/TransactionPolicyTest.kt
[language]: ../services/main/spi/ServiceLanguage.kt
[provider]: ../sandbox/main/spi/SandboxProvider.kt
