# G. Write JavaScript against a Spring service catalog

An application can provide a programming environment for each Action. The Action can
also choose the services itself. Each service owner marks which methods a program can
call. The same catalog drives the prompt, JavaScript functions and host dispatch.
This prototype uses F's sandbox and keeps Spring proxies in the host application.

## An environment for each Action

The [investigation](examples/environment/InvestigationTest.kt) runs on the isolated
Embabel test platform. [`OperationContext.codeMode()`](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/common/OperationContext.kt)
is a native member. The Spring platform resolves the [programming environment](main/api/ProgrammingEnvironment.kt)
as a provider bean. Neither Kotlin nor Java agents need to inject it.

Declare [`@CodeModeScope`](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/annotation/CodeModeScope.kt) on the agent, an Action, or both.
The framework reads it when registering Actions. Here `ESCALATE` names the approved support Action.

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

The agent's seven functions are the default. Triage keeps five. A wider
declaration fails at registration. Without a class declaration, only the annotated
method has a default. [Java callers](examples/java/JavaInvocationTest.java) pass the result class.

```java
return context.codeMode().createObject(request.text(), StockReport.class);
```

Register the factory once. It receives the live `OperationContext` on every
`codeMode()` call, so the application can choose a view for this process and caller.
Here `services` is an injected Spring proxy. The two name sets come from approved
platform metadata. The other views are application examples.

```kotlin
val environment = ProgrammingEnvironment(SpringServiceSandbox(provider, manager)) { context ->
    ServiceCatalog.of(
        services, Blackboard(context),
        ActionCatalog(context, approvedActions), AgentCatalog(context, approvedAgents),
        Tools(), Knowledge(), Ai(context),
    )
}
```

The [actual author prompt](flows/investigation.prompt.txt) contains the task, result
shape, descriptions, typed parameters, return types and call limits. The test checks
that the case values and a private note are absent. The [generated program](flows/investigation.js)
ran in a separate Linux container on another machine. The [host trace](flows/G.investigation_remote-live.txt)
shows one call per namespace and a typed result.

| JavaScript function | Host binding | Boundary in this example |
| --- | --- | --- |
| `blackboard.caseFile()` | A typed fact from this process | No key lookup or mutation |
| `services.accountTier(id)` | Annotated Spring proxy | One synthetic account |
| `tools.incident(product)` | Embabel `Tool.fromFunction` | One typed operation with a synthetic response |
| `knowledge.search(product)` | In-memory `LiteralText` | One approved runbook |
| `ai.classify(status)` | A separate, tool-free prompt | Fixed task, enumerated inputs and a scripted decision |
| `actions.list()` | Public Action names, descriptions, input and output types, preconditions | Approved names, description only |
| `agents.list()` | Other deployed agents | Approved names, description only |

The [application views](examples/environment/InvestigationViews.kt) and
[platform catalogs](main/api/FrameworkCatalog.kt) keep the Spring context and planner
on the host. The author was live. The second model operation was scripted. A real
delegated call can cost money, disclose data and hold a transaction open. Keep it
outside a write catalog unless the application deliberately allows those effects.
Treat the returned handoff as advice. `createObject` checks structure. Before acting
on a suggestion, validate it against current host metadata and permissions.

### Choose a smaller scope

The bound declaration limits every selector, including `withAllApproved()`.
The [scope tests](examples/environment/DeclaredScopeTest.kt) check grants, metadata and
sibling Actions. The executing Action must be uniquely registered in the current process.
Without a declared scope, select at the call site or explicitly choose `withAllApproved()`.
Repeat a selector only to reduce the set. Each chain leaves its source unchanged.

```kotlin
val supportOnly = context.codeMode()
    .withServices(services)
    .withOperations("blackboard.caseFile", "tools.incident")
    .withActions(escalation)
    .withAgents("support")

val report = supportOnly.createObject<Triage>(request.text)
```

| Selector | Pass in | What the program gets |
| --- | --- | --- |
| `withServices(pricingService, renewalLedger)` | Exact registered proxies | Their approved service methods |
| `withOperations("blackboard.caseFile", "tools.incident")` | Exact names in the application catalog | Only these functions on the selected receivers |
| `withActions(escalation)` | Approved platform Action names | Filtered rows from `actions.list()` |
| `withAgents("support")` | Approved agent names | Filtered rows from `agents.list()` |

The application chooses what each function may read and which arguments it accepts.
For example, a runbook function still owns the choice of searchable documents.
The selectors operate on exposed names, without automatic access to private facts,
arbitrary Spring beans or the underlying tool registry. An empty selection includes
nothing from that group. Unknown entries fail before authoring. Exact operation
names restrict a receiver even when it also appears in `withServices`. The two
platform metadata adapters require their own selectors. The application supplied
`blackboard`, `tools`, `knowledge` and `ai` as ordinary views. `@LlmTool` alone
never adds a method to the catalog. See the [tool discovery test](examples/ServiceOptInTest.kt).

The [triage Action](examples/environment/ScopedInvestigationTest.kt) starts with
seven namespaces, two Actions and two agents. The [author prompt](flows/triage.prompt.txt)
contained five signatures. The [live JavaScript](flows/triage.js) returned the complete
Action and agent lists. The [remote result](flows/G.triage_remote-live.txt) contains
only support and its escalation Action. The worker had neither knowledge nor AI bindings.
The [policy tests](examples/environment/ProgrammingEnvironmentPolicyTest.kt) also
check that excluded methods are refused by host dispatch and stay hidden after
filtering out writes.

### Two services in one transaction

The [renewal Action](examples/environment/FluentTransactionTest.kt) uses a different
environment factory. It grants two annotated writes for a specific customer and
amount. The Action keeps just those two proxies. Its assessment checks both released
calls, their order and amounts against the result.

```kotlin
val result = context.codeMode()
    .withServices(pricingService, renewalLedger)
    .transactional()
    .run<Int>(request.text) { amount, calls ->
        val expected = listOf("securedPricing.applyDiscount", "renewalLedger.post")
        if (amount == 1_000 && calls.map { it.operation } == expected &&
            calls.all { it.isWrite && it.value.asInt() == amount }) Assessment.Supported(amount)
        else Assessment.Rejected("Discount and ledger must agree")
    }
```

An environment allows service selection by exact registered receiver.
A caller cannot substitute a catalog or add a write grant.
On this path `createObject` always projects reads. `run` requires an assessment and
can use the configured grants. `transactional()` changes no grants and fails before
authoring if the sandbox has no transaction manager.

The [Spring adapter](main/spring/TransactionalServiceSandbox.kt) wraps the fluent
authoring step in `NOT_SUPPORTED` and checks that no Spring transaction is active
before invoking the author. Execution with `transactional()` uses `REQUIRED`.
For the same JDBC transaction manager, the [remote run](flows/G.fluent_remote-live.txt)
observed the following sequence.

1. An outer transaction inserted a marker. The Action saw its JDBC resource.
2. The live JavaScript author saw neither an active transaction nor a bound JDBC resource.
3. Both Spring services and the host assessment saw the original resource by identity.
4. The caller rolled back. Discount, ledger and marker tables were empty.

The [local control](flows/G.fluent_local-new.txt) started without a transaction and
committed both writes. The [policy tests](examples/environment/ProgrammingEnvironmentPolicyTest.kt)
also check restoration when author setup throws. Suspending a caller transaction
can still leave its connection and locks held. Prefer an Action without an outer
transaction when generation latency matters. The standalone `ServicePrograms.write` method
has no manager. Delegated calls during execution, separate transaction managers,
independent commits and external effects fall outside this authoring guarantee.

### Reproduce the environment tests

Run `mvn -o -Dtest=InvestigationTest,ScopedInvestigationTest,FluentTransactionTest,ProgrammingEnvironmentPolicyTest,DeclaredScopeTest,JavaInvocationTest test`
in the prototype module with cached dependencies. Local runs use scripted drafts.
For remote runs, set the [Docker variables](#reproduce-on-another-machine) and
point `G_ENV_AUTHOR` at a trusted author executable that reads the prompt on stdin and returns only the source on stdout.
Inspect `target/live-g-investigation/`, `target/live-g-triage/`, `target/live-g-declared-triage/`, `target/live-g-fluent/` and `target/flows/`.

## Select services inside an Action

The [Kotlin example](examples/live/DiscountActionTest.kt) selects three injected
services. The application registers a provider on the platform. The Action uses
the same context API as the annotated examples above.

```kotlin
@Action(actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
@AchievesGoal(description = "Identify customers eligible for a renewal discount")
fun review(request: UserInput, context: OperationContext): RenewalReport =
    context.codeMode()
        .withServices(customerService, orderService, pricingService)
        .createObject<RenewalReport>(request.content)
```

In the [live prompt](flows/discounts.prompt.txt), the request was “Identify customers
eligible for a renewal discount”. The model received three methods. It wrote
[JavaScript](flows/discounts.js) that listed customers, checked completed orders and asked
pricing about eligibility. The [remote run](flows/G.withServices_remote-live.txt) returned
`RenewalReport(customerIds=[C41, C73])`. An additional payments bean in Spring, internal
notes and a discount write were absent from the catalog. The Action finished in one step.

For an individual method, the [inventory test](examples/InventoryTransactionTest.kt)
uses an ordinary Spring service. No separate catalog interface is required.

```kotlin
@Service
class InventoryService(private val repository: InventoryRepository) {
    @CodeModeRead
    @Transactional(readOnly = true)
    fun available(sku: String): Int = repository.available(sku)
}
```

The model gets `inventoryService.available(sku: string) -> integer`. Supply
`@CodeModeRead("Units available for sale", maxCalls = 3)` for meaning and a call budget.
An unmarked method stays private to the application even if it has `@Transactional`.
The transaction test uses Spring AOP and a recording transaction manager. It observes
the start, read-only flag and commit on the host callback thread for both providers.
It uses no database and does not propagate an outer transaction.

The [Java examples](examples/java/JavaInvocationTest.java) exercise both paths. The registered agent uses `context.codeMode()`. The following standalone setup uses [ServicePrograms](main/api/ServicePrograms.kt) when the application owns the catalog. It does not read the Action's scope. Use the native entry point whenever that declaration must apply.

```java
var report = ServicePrograms.using(context, sandbox)
        .withServices(inventoryService)
        .createObject("Check stock", StockReport.class);
```

### Selection and limits

- With explicit `ServicePrograms.using`, start with zero services. `withServices` accepts instances, an iterable or a
  `ServiceCatalog`. The first call binds a catalog. Configure any explicit write grants
  before narrowing. Subsequent selections keep the selected receivers and their
  existing grants. Replacing the catalog requires a new invocation.
- `@CodeModeRead` opts a method in. `@CodeModeWrite` requires an additional grant from
  the caller. A write-only view contributes zero operations until a grant is added.
  Registration rejects unmarked views, conflicting markers and ambiguous bindings before the model call. The host also rejects calls absent from the catalog.
- `@ScriptService` can name and describe a class or interface. Existing named views with
  `@ScriptRead` still work. Only named views participate in explicit context discovery.
  No annotation exports an entire implementation by default.
- The invocation uses the same catalog for the prompt, JavaScript functions and host
  dispatch. In explicit setup a named interface can narrow the available operations with
  `withServices(ServiceCatalog.from(spring, Usage::class.java))`.
- `createObject` projects reads on both setup paths. It sends the task to the author and passes an empty object to the program.
  It returns the decoded value only for an accepted run. `CodeModeException.outcome`
  preserves the sandbox status, program when available, gaps and receipts. Authoring
  exceptions propagate. The invocation does not retry or change providers.
- The short form checks structure. Application-specific evidence and authorization checks
  belong in the explicit environment below. A declared read is a promise by the service
  owner. It does not grant caller authorization or prove that an implementation is pure.

## Apply a discount and recover a lost reply

The [pricing service](examples/live/DiscountActionTest.kt) fixes the amount and checks the
customer's eligibility again. The guest supplies only the customer ID.

```kotlin
@CodeModeWrite("Apply the fixed renewal discount to one eligible customer and return the receipt", maxCalls = 2)
fun applyDiscount(customerId: String): DiscountReceipt {
    require(eligible(orders.completed(customerId))) { "Ineligible renewal" }
    return discounts.apply(customerId, amountCents = 1_000)
}
```

The [explicit adapter example](examples/writes/RenewalWriteTest.kt) chooses when to make this method visible. On the native path the provider factory owns `allowWrite`. An Action cannot add grants to that catalog.
It runs once with `ActionRetryPolicy.FIRE_ONCE` and retains the whole outcome.

```kotlin
val outcome = ServicePrograms.using(context, sandbox)
    .withServices(customers, orders, pricing)
    .allowWrite("pricingService.applyDiscount", approval::allows)
    .run(request.content, AppliedDiscounts::class.java, approval::confirm)
```

The [model prompt](flows/apply-discounts.prompt.txt) labels the write and lists its argument,
receipt shape and two-call limit. The [generated JavaScript](flows/apply-discounts.js)
chooses when to call it. The host checks the arguments against a trusted approval for C41
and C73 before invoking the Spring proxy and again before releasing its reply. An assessment
is required for writes. It compares the returned report with successful proxy calls and
stored receipts. A rejected report or withheld reply can still follow a committed effect.

### One draft, two remote workers, three calls to the write method

The [recorded run](flows/G.write_remote-retry.txt) used synthetic customers and a temporary
file-backed H2 database. After C41 committed, the test withheld the reply and instructed
the first remote Node process to exit with code 86. EOF ended the attempt as
`INDETERMINATE` with no report. A `RELEASED` host receipt means the callback port allowed
the reply. Only the service's database established which discounts had committed.

| Customer | Opening balance | After loss | After explicit retry |
|---|---:|---:|---:|
| C41 | $100 | $90 | $90, original receipt |
| C25 | $100 | $100 | $100, ineligible |
| C73 | $100 | $100 | $90, new receipt |

The test rebuilt the Spring context, reopened the store and checked the committed state.
It then made a fresh authorization decision and ran the retained program on a different
worker using `ServiceSandbox.run`. There was one model request in total. This is a rerun
from the beginning with current data. There is no automatic retry or rollback of the batch.

The [store](examples/writes/DiscountStore.kt) uses a database per tenant, renewal period
and campaign in this fixture. The customer ID completes the business key. One host JDBC
transaction locks the renewal, checks the receipt and commits the balance and receipt
together. A matching duplicate returns the same receipt. A different amount for the key
fails. [Tests](examples/writes/DiscountStoreTest.kt) also race four deliveries and inject
a failure between the two database changes.

Call budgets reset per attempt. The service must enforce any cross-attempt limit. Use a
stable business key that survives a new worker, a changed program and a reordered list.
For an external effect, the destination needs its own duplicate handling or an authoritative
way to check completion. If the effect remains unknown and repeating it could cause harm,
stop for reconciliation. An annotation alone cannot make a write safe to retry.

## One transaction for a generated program

[TransactionalServiceSandbox](main/spring/TransactionalServiceSandbox.kt) is the Spring
adapter for an all-or-nothing run. Wire it in place of `ServiceSandbox`. The Action
still selects services, grants individual writes and assesses the result. The guest
protocol and the provider SPI stay unchanged.

```kotlin
val sandbox = TransactionalServiceSandbox(provider, transactionManager)
val program = ServicePrograms(context).write(environment, task)
val outcome = sandbox.run(environment, program, Renewal("C41"))
```

```java
var sandbox = new TransactionalServiceSandbox(provider, transactionManager);
var program = new ServicePrograms(context).write(environment, task);
var outcome = sandbox.run(environment, program, new Renewal("C41"));
```

Here `environment` contains the selected proxies, argument-specific write grants and
a host assessment. `run` uses a Spring `TransactionTemplate` and forces caller-thread
dispatch. The transaction covers worker startup, service calls, result validation
and assessment. Each participating service uses the same transaction manager.
Only `ACCEPTED` with a committable transaction can return a value. Other statuses
mark the transaction rollback-only, including a lost worker returning normally as
`INDETERMINATE`. Partial results become `REJECTED` with their gaps and receipts
preserved. An assessment exception produces a failed outcome with receipts. A
completion exception after an observed attempt returns `INDETERMINATE` with receipts.
The owner of an outer transaction remains responsible for its later commit.

With no ambient transaction the template completes before returning. With an existing
transaction, Spring's default `REQUIRED` joins it. Its owner controls final commit,
and a rejected program marks that shared transaction rollback-only. Keep the authoring
Action outside an enclosing transaction to avoid holding a connection during generation.

### Remote rollback evidence

An Embabel Action generated [one program](flows/transactions.js) from the
[service catalog and task](flows/transactions.prompt.txt). A transaction listener
observed zero begins during generation. [The test](examples/aop/TransactionalRenewalTest.kt)
reused the same source in nine fresh Docker containers. Each case began with empty
discount and ledger tables. A separate JDBC connection counted committed rows.

| After execution | Program status | Discount rows | Ledger rows |
|---|---|---:|---:|
| Both service calls and assessment succeed | ACCEPTED | 1 | 1 |
| Second service throws after its insert | FAILED | 0 | 0 |
| Same exception with per-service transactions | FAILED | 1 | 0 |
| Docker kills the worker after the first write | INDETERMINATE | 0 | 0 |
| Same kill with per-service transactions | INDETERMINATE | 1 | 0 |
| Docker kills the worker after both writes | INDETERMINATE | 0 | 0 |
| Host rejects the result | REJECTED | 0 | 0 |
| Host finds a partial result | REJECTED | 0 | 0 |
| Worker deadline expires during the first service call | TIMED_OUT | 0 | 0 |

The first service saw its own $10 insert while the independent connection saw no
committed rows. The ledger then read that discount and inserted its own row before
the injected exception. The test compared Spring's bound JDBC resource by reference.
The successful case also used that resource in the assessment.

For each abrupt exit the host issued Docker `SIGKILL` against the new test container's
full ID from its local cidfile, after the service returned and before sending its reply.
It checked the Docker command, EOF and exit 137. The guest received no crash request.
The host retained its call receipts. `RELEASED` records the decision to answer, and
`INDETERMINATE` describes loss of the worker. The database independently established
the rollback.

The guarantee covers synchronous work enlisted in this transaction. An independent
transaction, external API, separate datastore or already-committed effect can survive.
This experiment did not kill the host or database during commit. There is no automatic
retry. A blocked method can still outlast the guest deadline and hold database locks.

[Remote trace](flows/G.transactions_remote-live.txt) · [Local trace](flows/G.transactions_local.txt) ·
[Action API controls](examples/aop/TransactionPolicyTest.kt) ·
[Docker fault injection](examples/remote/RemoteProvider.kt)

### Reproduce the rollback test

Run `mvn -o -Dtest=TransactionalRenewalTest,TransactionPolicyTest test` in the module
with cached dependencies. The local test uses a scripted draft. Configure the
[remote Docker settings](#reproduce-on-another-machine) to include the remote test.
This explicitly kills three containers created by the test. Set `G_TX_AUTHOR` to the
absolute path of a trusted author executable to request fresh JavaScript. Otherwise
the remote test also uses the scripted draft. Inspect `target/live-g-transactions/`
and `target/flows/G.transactions_remote-live.txt` to verify a live request.

## What crosses the Spring proxy

One model-written JavaScript program ran in 16 fresh Linux containers over Docker SSH.
Each worker asked the same Spring CGLIB proxy in the host JVM to apply a $10 renewal
discount. An Embabel Action authored the [program](flows/aop.js) once from the
[service descriptions](flows/aop.prompt.txt), before opening a transaction. The
[comparison](examples/aop/ProxyParityTest.kt) reused it through the standalone sandbox.
All cases used the same H2 database, cleared before each invocation.

Choose the dispatch policy when wiring the sandbox. Application code keeps using
`context.codeMode().withServices(...)`. The provider supplies any explicit write grants.

```kotlin
val sandbox = ServiceSandbox(provider)
```

```java
var sandbox = new ServiceSandbox(provider);
```

Service calls run on the waiting caller thread by default for all receiver types.
`ServiceSandbox(provider, CallbackThread.PROVIDER)` opts into provider dispatch.
Standalone `Sandbox` still defaults to provider dispatch.
[Method security and denied writes](../docs/method-security.md) covers the effect on callers and receipts.

With `CALLER`, F's
[dispatcher](../alternative-f-typed-sandbox/main/api/CallerDispatch.kt) runs the
transport on a helper virtual thread. A synchronous call posts the operation and JSON
arguments to a one-slot queue for this run. The thread inside `Sandbox.run` handles it
and returns the reply. This covers access checks, argument validation, grants, proxy
invocation and release checks. No Spring context, token, MDC map or JDBC holder travels
to the guest. The host service has the caller's ambient authority, so keep the method
selection and write grants narrow. Reuse of thread state also means a service can
change that state. A method should restore any temporary changes as it would on a direct call.

### What the tests observed

[SecuredPricing](examples/aop/SecuredPricing.kt) combines `@CodeModeWrite`,
`@PreAuthorize("hasAuthority('renewal:apply')")` and `@Transactional` with an
outermost custom `@Around` aspect. The test checked proxy identity even for denials.
It compared the actual thread, security context, authentication token and Spring JDBC
resource by reference, checked the MDC tenant value, observed transaction completion
and queried committed rows. The virtual caller established its scopes before entering G.

| Observation | Direct | Remote explicit provider | Remote with identity adapter | Remote Spring default, platform or virtual |
|---|---|---|---|---|
| Aspect ran on caller | Yes | No | No | Yes |
| Security at proxy | Original | Missing | Rebuilt token | Original |
| MDC tenant | tenant-blue | Missing | Missing | tenant-blue |
| Authorized caller, no outer transaction | $10 committed | Denied before SQL | $10 committed | $10 committed |
| Viewer | Denied | Untested | Denied | Denied |
| Exception after SQL insert | Rolled back | Untested | Rolled back | Rolled back |
| Caller rolls back after success | $0 remains | Untested | $10 remains | $0 remains |
| Caller tries to commit after service exception | Unexpected rollback | Untested | Caller marker commits | Unexpected rollback |

Earlier traces used `DEFAULT` for what is now explicit provider dispatch. [Remote trace](flows/G.aop_remote-live.txt) · [Local child JVM](flows/G.aop_local.txt) ·
[Test-only identity adapter](examples/aop/CallerIdentityProvider.kt)

The explicit provider callback saw no authentication. The adapter reconstructed a synthetic
identity for the duration of each call. It left the caller's transaction and MDC behind.
Both caller-thread variants joined the existing transaction under Spring's default
`REQUIRED` propagation. The test observed a separate caller marker and the discount
disappear together. A joined service exception marked the transaction rollback-only
even though G translated that exception to `FAILED`. Attempting to commit raised
`UnexpectedRollbackException`. The host aspect distinguished missing credentials,
insufficient authority and a method failure. The current host reports
`AUTHORIZATION_DENIED` for missing authentication or insufficient authority and
`FAILED` for the application exception.

### Where rollback stops

The [failure experiments](examples/aop/CallerEffectsTest.kt) used supplied JavaScript
with the same proxy. [Remote evidence](flows/G.effects_remote-js.txt) and
[local evidence](flows/G.effects_rhino-worker.txt) show the difference between the
program's outcome and the transaction's outcome.

- A JavaScript exception after the service returned produced `FAILED`. Spring still
  allowed commit. Ignoring the outcome committed the row. Explicitly marking the outer
  transaction rollback-only removed it.
- A simulated worker exit before receiving the reply yielded `INDETERMINATE`. The
  application marked its transaction rollback-only and the row disappeared.
- Without an outer transaction, we paused the service for 5.4 seconds after inserting.
  The five-second worker deadline expired. The owner finished the call without
  interruption, recorded a receipt and observed one committed row before returning
  `TIMED_OUT`. The explicit provider path retains its earlier race.

The [Spring adapter](#one-transaction-for-a-generated-program) implements this policy.
For comparison, a manual transaction around a plain caller-thread sandbox looks like this.

```kotlin
val program = ServicePrograms(context).write(environment, task)
val outcome = transactions.execute { tx ->
    val result = sandbox.run(environment, program, input)
    if (result.status != Status.ACCEPTED) tx.setRollbackOnly()
    result
}
```

This policy is an application choice. Waiting holds the connection and may hold locks
through startup and round trips. Bound database operations separately. Run on a
blocking-capable thread. An indefinitely blocked method can still block the caller.
`ACCEPTED` precedes outer commit, and `RELEASED` records a host decision about a
reply. Neither proves delivery or durable commit. Independent transactions, external
effects, post-call revocation, idempotency, self-invocation and asynchronous handoffs
need separate treatment. The queue makes no exactly-once or isolation guarantee.

### Agent context and concurrency controls

- A [real Action with a scripted draft](examples/aop/CallerActionTest.kt) sampled
  `AgentProcess.get()` directly and through two ordered service calls. The
  [remote run](flows/G.process_remote-js.txt) and [local run](flows/G.process_rhino-worker.txt)
  saw the same process object both times in caller mode. Both explicit provider callbacks saw null.
  Only counts crossed the wire.
- The [JDK 25 preview control](../tools/StructuredCallerProbe.java) forked a
  `StructuredTaskScope` child. It inherited the scoped request ID. A direct call in
  the child lacked authentication, MDC and JDBC state. The owner serviced the queued
  request before joining, and both owner writes rolled back. This was a
  [local control](flows/structured-caller.txt). The normal runtime uses Java 21 APIs.
- A [local coroutine and Reactor control](examples/aop/ContextBoundaryTest.kt)
  observed the [uncommitted marker](flows/context-hops.txt) after suspension on the
  same virtual caller. A fresh virtual thread, `Dispatchers.Default` and Reactor
  `publishOn` saw zero rows and no imperative security context or MDC. The subscriber
  retained its explicitly supplied identity and tenant. Reactive transactions and
  automatic propagation hooks were outside the test.

### Run the comparison

From the prototype module with dependencies cached, run
`mvn -o -Dtest=ProxyParityTest,CallerDispatchTest,CallerActionTest,CallerEffectsTest,ContextBoundaryTest test`.
Set the [remote Docker settings](#reproduce-on-another-machine) to include remote tests.
Without `G_AOP_AUTHOR` the remote comparison uses supplied JavaScript. Set it to the
absolute path of a trusted author to generate a fresh program. Inspect
`target/live-g-aop/` and `target/flows/G.aop_remote-live.txt` for the prompt, source,
request count and host observations.

To reproduce the separate structured concurrency control, run the following on JDK 25
after the comparison. Preview features stay confined to this command.

```sh
CP=$(python3 - <<'PY'
from pathlib import Path
import xml.etree.ElementTree as ET
report = next(Path("target/surefire-reports").glob("TEST-*ProxyParityTest.xml"))
print(ET.parse(report).find(".//property[@name='java.class.path']").attrib["value"])
PY
)
java --enable-preview --source 25 -cp "$CP" tools/StructuredCallerProbe.java
```

## Two more service workflows

Each example uses an isolated Embabel Action, one live model request and a fresh remote
container per execution. The first execution runs inside the Action. Subsequent executions
use `ServiceSandbox.run` with the original program and current service instances.
The [test harness](examples/scenarios/ScenarioProof.kt) matches the remote operations
to Spring proxy advice and host receipts, and checks that the linked source hash stays
the same within each scenario. All inputs and service responses are synthetic.

### Tripper and an unverified entrance

Find step-free venues within a walking limit, nearest first. The [generated program](flows/tripper.js)
reads the nearby venues and checks entrances only within the requested time. The
[host assessment](examples/scenarios/Tripper.kt) verifies every required lookup, including
negative answers, and derives gaps from explicit `UNKNOWN` responses.

| Same program, four runs | Execution status | What the caller can use |
|---|---|---|
| 12 minutes, V31 unverified | `PARTIAL` | V23 and V52 confirmed. V31 is listed separately. |
| V31 verified on a later run | `ACCEPTED` | V23, V31 and V52 in walking order. |
| Limit reduced to 2 minutes | `ACCEPTED` | Empty list. No entrance lookups were needed. |
| Entrance service throws | `FAILED` | No plan. The host has a failed call receipt. |

The [tests](examples/scenarios/TripperTest.kt) reject a correct-looking plan with skipped
or repeated checks, a hidden unknown and an unfamiliar provider code. The service owner
decides which gaps can be represented as ordinary data. A failed callback prevents the
assessment from publishing a partial value in this prototype. This distinction requires
an application check. The short `createObject` form alone checks structure.

[Author prompt](flows/tripper.prompt.txt) · [Four-worker trace](flows/G.tripper_remote-live.txt)

### Hold stock, then book a shipment

The [second program](flows/fulfillment.js) passes the stock hold ID into the carrier call.
The [host](examples/scenarios/Fulfillment.kt) grants both writes for one order and keeps
lookup and release outside the guest catalog. The carrier is an in-memory simulator.

| Carrier behavior | Code mode outcome | Host decision |
|---|---|---|
| Booking returned | `ACCEPTED` with `BOOKED` | Confirm the booking and retain the hold. |
| Explicit decline returned | `ACCEPTED` with `DECLINED` | Verify the decision and release only the matching hold. |
| Booking recorded, service throws | `FAILED` without a value | Keep the hold while lookup is unavailable. Confirm the existing booking when lookup recovers. |

The carrier failure happens **inside a host callback**. The renewal experiment lost
the **worker** after the host returned successfully. Both can leave a committed effect.
The [fulfillment tests](examples/scenarios/FulfillmentTest.kt) also try an unauthorized
order, another order's hold and a fabricated decline after catching a failed call.
The fixture demonstrates the decision to reconcile. It supplies no durable recovery
after JVM loss, distributed transaction or automatic compensation.

[Author prompt](flows/fulfillment.prompt.txt) · [Three-worker trace](flows/G.fulfillment_remote-live.txt)

### What these cases ask of the API

Keep the execution status, typed business decision and host evidence separate. An Action
that receives a verified decline has a reliable answer. An Action with no report may
still have work to reconcile. The order ID and status lookup belong to the host, so the
host can investigate even if JavaScript never returns.

The application still has to encode its evidence rules, which can repeat part of the
selection logic. The carrier's service-level read is optional. A [write-only label
printer](examples/aop/ShipmentRetryTest.kt) demonstrates explicit grants without any read method.
See [the qualification results](../docs/qualification.md) for the split payout and retry cases.

For local runs with the recorded drafts, leave `G_SCENARIO_AUTHOR` unset and run
`mvn -o -Dtest=TripperTest,FulfillmentTest,SplitPayoutTest test`. For live runs, follow the
[remote setup](#reproduce-on-another-machine) below.

## Inspect a program and run it later

Read the [exact prompt](flows/renewals.prompt.txt), [model response](flows/renewals.js)
and [observed Spring calls](flows/G.service-catalog_live.txt). The model had four methods to
choose from. It used three and left the count of closed incidents alone.

The [remote sandbox](#remote-sandbox) also ran a fresh model draft on a second machine.
The first run used the original Action. Two standalone runs reused the program and proxies.

### Kotlin

The [renewal example](examples/live/ServiceCodeModeTest.kt) registers three advised services
in a Spring context. Here is one public view.

```kotlin
@ScriptService(name = "usage", description = "Product consumption")
fun interface Usage {
    @ScriptRead(description = "Signed percentage change in usage. A decline is negative.")
    fun change(@ScriptParam("ref") ref: String): Int
}
```

Build the environment once for the Action. The example's `assess` checks that the returned
references match the actual renewal, usage and incident evidence. The default check only
validates the result's declared structure.

```kotlin
val catalog = ServiceCatalog.discover(spring)
val environment = ServiceEnvironment(catalog, Policy::class.java, Watchlist::class.java)
    .withAssessment(::assess)
val sandbox = ServiceSandbox(provider)
```

Inside the Action, `context` is its `OperationContext`. Authoring and execution are separate.
The author receives the task and the signatures. The execution receives the current policy.

```kotlin
val program = ServicePrograms(context).write(environment, task)
val source = program.source
val first = sandbox.run(environment, program, Policy(20))
val later = sandbox.run(environment, program, Policy(30))
```

The live test observed `[R1, R2]` and then `[R1]`. The same program ran twice and each run
obtained fresh data. The model wrote the program once. Neither a service invocation nor a
policy value was needed to write it. The test compares the sequence of Spring advice calls
with the sandbox receipts and rejects a plausible list with no evidence.

### Java

[JavaServiceTest](examples/java/JavaServiceTest.java) works with Java records and a JDK proxy.
The service reads a search term and returns a list of typed matches.

```java
@ScriptService(name = "places", description = "Search nearby places")
public interface Directory {
    @ScriptRead(description = "Matches in walking order", maxCalls = 1)
    List<Match> search(@ScriptParam(name = "term", description = "Requested category") String term);
}
```

```java
var env = new ServiceEnvironment<>(ServiceCatalog.of(proxy), Request.class, Selection.class);
var generated = new ServicePrograms(context).write(env, "Find the nearest places.");
var sandbox = new ServiceSandbox(provider);
var outcome = sandbox.run(env, generated, new Request("tea"));
```

Standalone use needs only an environment, a provider and an existing program. Supply
application code with `env.program(source)` or retain the original `Program` from authoring.

```java
var supplied = env.program("function main(input) { return {places: places.search(input.term)}; }");
var outcome = sandbox.run(env, supplied, new Request("coffee"));
```

Retaining the original program preserves compatibility checks. Wrapping bare source against
a different environment is a new application decision to trust that binding.

## Who supplies each part

| Question | G's answer |
|---|---|
| Which services are available? | A `ProgrammingEnvironment` supplies the initial catalog. Otherwise start empty. `ServiceCatalog.discover(spring)` finds views marked `@ScriptService`. Use `from(spring, Usage::class.java)` to select exact public views, or `of(bean)` for annotated reads of selected instances. |
| What can the model see? | `environment.describe()` renders input and result shapes, service and method descriptions, positional parameter names and types, parameter notes and call limits. `catalog.functions` exposes structured metadata. The current prompt includes the entire selected catalog. |
| How do names become calls? | [ServiceSandbox](main/api/ServiceSandbox.kt) installs JavaScript functions at execution. They turn positional arguments into a JSON object. F carries the operation and arguments to the application and enforces the call count. [ServiceCatalog](main/api/ServiceCatalog.kt) validates and invokes the selected method on the retained receiver. |
| Who decides access? | Selected reads are enabled by default. Writes require `allowWrite` and a host predicate. Use `withAccess` for an additional host check before dispatch and again before returning a value. Choose a narrower catalog when the model must not learn a signature. No authorization data is stored in a program. |
| What does a result establish? | [WireType](main/api/WireType.kt) checks the declared shape. [ServiceEnvironment](main/api/ServiceEnvironment.kt) passes the decoded candidate and successful calls to a domain check, required for writes. Only publish values whose evidence is sufficient for the next Action. |
| What changes on reuse? | The selected names, descriptions, types, budgets and application version enter F's compatibility fingerprint. A removed or changed operation refuses an old program, even for an unused entry. Equivalent catalogs with different managed receivers work. Bump the application version for otherwise invisible changes. |

G reuses F's provider SPI, immutable program, scoped callback port and outcomes. It replaces
the handwritten signatures and dispatch used by F's examples. The program digest identifies
the original author response and contract. The worker also receives the generated JavaScript
bindings. The binding convention has its own version. The tests exercise both a local child
JVM and a remote container.

## Deliberate limits

- Use public, synchronous methods explicitly marked as reads or writes. This prototype
  requires a supported return type for writes. A write-only view can start empty.
  The service owner declares the effect. The framework cannot infer whether an
  implementation has side effects.
- Use non-null strings, booleans, signed 32-bit integers, finite doubles, concrete lists in
  signatures and DTOs, Kotlin data classes and Java records. Use a concrete class for the
  top-level input and output. Supply Java parameter names with `-parameters` or `@ScriptParam`.
  Overloaded methods, unsupported types and duplicate namespaces fail at registration.
- Signatures are guidance for a JavaScript author. There is no static JavaScript type checker.
  The host checks requests, service responses and output independently. Errors throw in the
  guest, and catching a denied call cannot remove its receipt.
- Use a dedicated authoring Action without model tools or sensitive prompt contributions.
  A service call crosses the supplied proxy. An explicit provider-thread callback can lack
  the caller's authentication or thread-bound JDBC transaction. The Spring adapter and
  the default service sandbox use the waiting caller. Request-scoped services
  and tool decorators remain untested.
- The child JVM is a test provider with a deadline and 64 callbacks per execution. It has
  no OS-level network or filesystem isolation. Production containment requires another
  provider with independently checked controls. For example, `ServiceSandbox(provider, Control.NO_NETWORK)`
  refuses this worker before starting execution. The live example uses synthetic data.

## Run the proof

From `code-mode-prototypes/` with the [module dependencies](../README.md#build-and-run)
cached, run the offline suite or opt into a single live model request.

```sh
mvn -o test
G_CODE_MODE_AUTHOR="/absolute/path/to/author" mvn -o -Dtest=ServiceCodeModeTest test
```

The trusted executable reads a prompt from stdin and writes only the JavaScript to stdout.
The test uses an empty working directory. The author may use the network. The test saves
the prompt and source under `target/live-g/` and records the run in `target/flows/`.
Live tests never read the archived programs. A separate portability test loads the earlier
local JavaScript as an application-supplied program.

## Remote sandbox

The [Action](examples/live/ServiceCodeModeTest.kt) still calls `ServicePrograms(context).write(environment, task)`
and `sandbox.run(environment, program, policy)`. Only the provider injected into
`ServiceSandbox(provider)` changes. The same provider also runs saved programs outside the Action.

1. The application on an ARM64 Mac used the [same prompt](flows/renewals.prompt.txt) to
   request [fresh JavaScript](flows/renewals.remote.js) once. It kept the three Spring
   proxies and the business check in the host JVM.
2. The [test provider](examples/remote/RemoteProvider.kt) opened a Docker attach stream over
   SSH to a different Linux x86-64 machine. Each run started a new container. The host sent
   the draft with G's service bindings, the projected input and a time limit.
3. The [worker](examples/remote/worker.cjs) returned the attempt ID, its container hostname
   and the SHA-256 of the source it received. The host checked these against the attempt,
   Docker's container ID and the locally computed hash before serving any requests.
4. A call such as `incidents.open("R1")` sent an operation and arguments back over the
   same stream. The host checked the call, invoked the Spring proxy and replied with JSON.
   JavaScript continued with that value. No application listener, reverse tunnel, container
   network connection or Spring object was required.

The [trace](flows/G.service-catalog_remote-live.txt) distinguishes the program digest
(which includes the contract), the model's exact source hash and the hash after linking
the JavaScript bindings. Each run matched the ordered requests, host receipts and Spring advice.

| Run | Input | Host data | Accepted watchlist |
|---|---|---|---|
| Action | 20% | Original incidents | R1, R2 |
| Standalone | 30% | Original incidents | R1 |
| Standalone | 20% | Host resolved R1 | R2 |

The third run changed only the host service's answer relative to the first run. No rows or
incident data went into the authoring prompt. The data for each read did cross the machine
boundary. Each synchronous call costs a round trip.

The [other remote tests](examples/remote/RemoteProviderTest.kt) check that a local and a
remote execution of the same saved program agree, that a caught denial is still rejected,
and that a computation with no calls times out. Killing the transport after a proxy read
returns `INDETERMINATE` with one receipt and no retry. A release receipt records the host's
decision. It cannot establish delivery to the worker.

### Reproduce on another machine

The remote tests are opt-in. Set `G_SANDBOX_SSH` to a trusted, configured SSH alias for a
Linux Docker host. The Docker client must already be able to use that alias without prompts.
The example uses an existing image with Node 26 and `/usr/bin/timeout`. It never pulls an
image. To use another preloaded image, set `G_SANDBOX_IMAGE` to its name or ID. For the
recorded run, the image provided Linux libraries and the watchdog. The host supplied its
installed Node binary and libatomic through two read-only file mounts. The optional
`G_SANDBOX_NODE` and `G_SANDBOX_LIBATOMIC` variables take absolute paths on the remote
machine. Leave both unset when the image includes the runtime.

```sh
export G_SANDBOX_SSH=your-worker-alias
export G_SANDBOX_IMAGE=node:26-trixie
mvn -o -Dtest=RemoteProviderTest,InventoryTransactionTest test
G_SERVICES_AUTHOR="/absolute/path/to/author" mvn -o -Dtest=DiscountActionTest test
G_WRITE_AUTHOR="/absolute/path/to/author" mvn -o -Dtest=RenewalWriteTest test
G_SCENARIO_AUTHOR="/absolute/path/to/author" mvn -o -Dtest=TripperTest,FulfillmentTest,SplitPayoutTest test
G_AOP_AUTHOR="/absolute/path/to/author" mvn -o -Dtest=ProxyParityTest test
G_TX_AUTHOR="/absolute/path/to/author" mvn -o -Dtest=TransactionalRenewalTest,TransactionPolicyTest test
G_ENV_AUTHOR="/absolute/path/to/author" mvn -o -Dtest=InvestigationTest,ScopedInvestigationTest,FluentTransactionTest,ProgrammingEnvironmentPolicyTest,DeclaredScopeTest,JavaInvocationTest test
G_REMOTE_AUTHOR="/absolute/path/to/author" mvn -o -Dtest=ServiceCodeModeTest test
```

The remote author follows the same stdin/stdout contract as the local author. Its files
go to `target/live-g-services/` for the short form, `target/live-g-write/` for the
lost reply experiment, `target/live-g-tripper/` and `target/live-g-fulfillment/` for
the extra workflows or `target/live-g-remote/` for the separate authoring and execution
example. The remote tests have no local fallback. Check the test
counts since unset variables skip the corresponding tests.

This is a transport and behavior test with synthetic data. The container runs as a non-root
user with networking disabled, a read-only root filesystem, dropped capabilities, CPU,
memory and process limits, and a six-second watchdog. The five-second host deadline includes
startup and callbacks. A blocked host operation may outlive the deadline. The service view,
host admission and application assessment still matter. The worker and Docker host are
trusted in this test. The hash check verifies consistency. It cannot attest to the remote runtime.
