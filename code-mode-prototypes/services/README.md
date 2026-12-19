# Calling application services from code mode

What happens when JavaScript running on another machine calls `inventoryService.available("tea")`?

The worker sends an operation name and arguments back to our application. The host checks
the call and invokes the Spring proxy we registered. If the host can release the answer,
the worker gets a number and carries on. The bean, the transaction and the caller's
credentials stay in the application.

The examples below use the [standalone sandbox](../sandbox/README.md). Pick the question
you want to try.

| Question | Example |
| --- | --- |
| Can Spring find all the reads? | [Opt in and describe the services](../docs/api-review.md#let-spring-find-the-reads) |
| Can I set the scope once? | [An investigation and a smaller triage Action](#an-environment-for-each-action) |
| Can I pass the beans I already have? | [Three renewal services](#select-services-inside-an-action) |
| What happens if the worker dies after a write? | [Discounts, rollback and retries](transactions.md) |
| Which advice runs and whose transaction is it? | [The same Spring proxy called directly and through a worker](spring.md) |
| How do I run it on another machine? | [Docker over SSH](remote.md#reproduce-on-another-machine) |
| What if I can't verify an answer or a shipment? | [Accessible venues and order fulfillment](workflows.md) |
| Can I keep the program and run it tomorrow? | [Supplied and retained code in Kotlin and Java](#inspect-a-program-and-run-it-later) |

## An environment for each Action

To opt into every annotated Spring read, use [`@EnableCodeModeServices`](../docs/api-review.md#let-spring-find-the-reads)
and supply a sandbox. `@CodeModeService` describes the service. `@CodeModeRead` selects a method
and can describe its result. `@CodeModeParam` explains the argument. The
[stock example](examples/environment/ServiceIntentTest.kt) changes the descriptions and observes
which method two fresh programs called. The manual provider below lets the application choose
a different catalog per caller and authorize individual writes.

The [investigation](examples/environment/InvestigationTest.kt) runs on the isolated
Embabel test platform. [`OperationContext.codeMode()`](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/common/OperationContext.kt)
is a native member. The Spring platform resolves the [programming environment](main/api/ProgrammingEnvironment.kt)
as a provider bean. Neither Kotlin nor Java agents need to inject it.

Declare [`@CodeModeScope`](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/annotation/CodeModeScope.kt) on the agent, an Action, or both.
The framework reads it when registering Actions. Here `ESCALATE` names the approved support Action.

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

The agent's seven functions are the default. Triage keeps five. A wider
declaration fails at registration. Without a class declaration, only the annotated
method has a default.

The [Java example](examples/java/JavaInvocationTest.java) uses a nested agent class. The agent
can see the stock count for a product. It can't see incoming shipments.

```java
@Agent(name = "stock", description = "Report current stock", actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
@CodeModeScope(InventoryLookup.class)
public static class StockAgent {
    @Action
    @AchievesGoal(description = "Report the available units")
    public StockReport check(StockRequest request, OperationContext context) {
        return context.codeMode().createObject(request.text(), StockReport.class);
    }
}
```

### Register the environment

Here is the [Spring configuration](../docs/api-review.md#start-with-a-registered-environment)
for the Kotlin investigation. Supply a `ServiceSandbox` bean and the managed `Services`
receiver. The factory builds the views for the current process and caller each time
the Action calls `codeMode()`.

```kotlin
@Bean
fun programmingEnvironment(
    sandbox: ServiceSandbox,
    services: Services,
): ProgrammingEnvironment = ProgrammingEnvironment(sandbox) { context ->
    ServiceCatalog.of(
        services, Blackboard(context), Tools(), Knowledge(), Ai(context),
        ActionCatalog(context, setOf(ESCALATE)),
        AgentCatalog(context, setOf("support")),
    )
}
```

The [actual author prompt](flows/investigation.prompt.txt) contains the task, result
shape, descriptions, typed parameters, return types and call limits. The test checks
that the case values and a private note are absent. The [generated program](flows/investigation.js)
ran in a separate Linux container on another machine. The [host trace](flows/investigation_remote-live.txt)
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
With a manually registered environment and no declaration, select at the call site or choose `withAllApproved()`.
Repeat a selector only to reduce the set. Each chain leaves its source unchanged.

```kotlin
val supportOnly = context.codeMode()
    .withServices(services)
    .withOperations(Blackboard::caseFile, Tools::incident)
    .withActions(escalation)
    .withAgents("support")

val report = supportOnly.createObject<Triage>(request.text)
```

| Selector | Pass in | What the program gets |
| --- | --- | --- |
| `withServices(pricingService, renewalLedger)` | Exact registered proxies | Their approved service methods |
| `withViews(InventoryLookup.class)` | Exact registered declaring view | Only approved methods on that interface |
| `withOperations(Blackboard::caseFile, Tools::incident)` | Unbound Kotlin method references | Only these functions on the selected receivers |
| `withActions(escalation)` | Approved platform Action names | Filtered rows from `actions.list()` |
| `withAgents("support")` | Approved agent names | Filtered rows from `agents.list()` |

The application chooses what each function may read and which arguments it accepts.
For example, a runbook function still owns the choice of searchable documents.
The service selectors use receiver identity, declaring types or method references, without automatic access to private facts,
arbitrary Spring beans or the underlying tool registry. An empty selection includes
nothing from that group. Unknown entries fail before authoring. Exact method
references restrict a receiver even when it also appears in `withServices`. The two
platform metadata adapters require their own selectors. The application supplied
`blackboard`, `tools`, `knowledge` and `ai` as ordinary views. `@LlmTool` alone
never adds a method to the catalog. See the [tool discovery test](examples/ServiceOptInTest.kt).

The [triage Action](examples/environment/ScopedInvestigationTest.kt) starts with
seven namespaces, two Actions and two agents. The [author prompt](flows/triage.prompt.txt)
contained five signatures. The [live JavaScript](flows/triage.js) returned the complete
Action and agent lists. The [remote result](flows/triage_remote-live.txt) contains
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
For the same JDBC transaction manager, the [remote run](flows/fluent_remote-live.txt)
observed the following sequence.

1. An outer transaction inserted a marker. The Action saw its JDBC resource.
2. The live JavaScript author saw neither an active transaction nor a bound JDBC resource.
3. Both Spring services and the host assessment saw the original resource by identity.
4. The caller rolled back. Discount, ledger and marker tables were empty.

The [local control](flows/fluent_local-new.txt) started without a transaction and
committed both writes. The [policy tests](examples/environment/ProgrammingEnvironmentPolicyTest.kt)
also check restoration when author setup throws. Suspending a caller transaction
can still leave its connection and locks held. Prefer an Action without an outer
transaction when generation latency matters. The standalone `ServicePrograms.write` method
has no manager. Delegated calls during execution, separate transaction managers,
independent commits and external effects fall outside this authoring guarantee.

### Reproduce the environment tests

Run `mvn -o -Dtest=InvestigationTest,ScopedInvestigationTest,FluentTransactionTest,ProgrammingEnvironmentPolicyTest,DeclaredScopeTest,JavaInvocationTest test`
in the prototype module with cached dependencies. Local runs use scripted drafts.
For remote runs, set the [Docker variables](remote.md#reproduce-on-another-machine) and
point `CODE_MODE_ENV_AUTHOR` at a trusted author executable that reads the prompt on stdin and returns only the source on stdout.
Inspect `target/live-investigation/`, `target/live-triage/`, `target/live-declared-triage/`, `target/live-fluent/` and `target/flows/`.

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
pricing about eligibility. The [remote run](flows/withServices_remote-live.txt) returned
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
- `@CodeModeRead` opts a method in. `@CodeModeWrite` needs a grant from
  the host. The registered provider owns grants on the native path. A write-only view contributes zero operations until a grant is added.
  Registration rejects unmarked views, conflicting markers and ambiguous bindings before the model call. The host also rejects calls absent from the catalog.
- `@CodeModeService` supplies an optional description and script alias. `@CodeModeParam` explains a parameter.
  A service description alone exposes no methods.
- The invocation uses the same catalog for the prompt, JavaScript functions and host
  dispatch. In explicit setup a named interface can narrow the available operations with
  `withServices(ServiceCatalog.from(spring, Usage::class.java))`.
- `createObject` projects reads on both setup paths. It sends the task to the author and passes an empty object to the program.
  It returns the decoded value only for an accepted run. `CodeModeException.outcome`
  preserves the sandbox status, program when available, gaps and receipts. Authoring
  exceptions propagate. The invocation does not retry or change providers.
- Use `run` with an assessment to check business evidence. Enforce authorization
  in the host and service on every call. A declared read is a promise by the service
  owner. It does not grant caller authorization or prove that an implementation is pure.

## Inspect a program and run it later

Read the [exact prompt](flows/renewals.prompt.txt), [model response](flows/renewals.js)
and [observed Spring calls](flows/service-catalog_live.txt). The model had four methods to
choose from. It used three and left the count of closed incidents alone.

The [remote sandbox](remote.md) also ran a fresh model draft on a second machine.
The first run used the original Action. Two standalone runs reused the program and proxies.

### Kotlin

The [renewal example](examples/live/ServiceCodeModeTest.kt) registers three advised services
in a Spring context. Here is one public view.

```kotlin
@CodeModeService(name = "usage", description = "Product consumption")
fun interface Usage {
    @CodeModeRead(description = "Signed percentage change in usage. A decline is negative.")
    fun change(@CodeModeParam(name = "ref") ref: String): Int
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
@CodeModeService(name = "places", description = "Search nearby places")
public interface Directory {
    @CodeModeRead(description = "Matches in walking order", maxCalls = 1)
    List<Match> search(@CodeModeParam(name = "term", description = "Requested category") String term);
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

| Question | How the catalog works |
|---|---|
| Which services are available? | A `ProgrammingEnvironment` supplies the initial catalog. Otherwise start empty. `ServiceCatalog.discover(spring)` finds views marked `@CodeModeService`. Use `from(spring, Usage::class.java)` to select exact public views, or `of(bean)` for annotated reads of selected instances. |
| What can the model see? | `environment.describe()` renders input and result shapes, service and method descriptions, positional parameter names and types, parameter notes and call limits. `catalog.functions` exposes structured metadata. The current prompt includes the entire selected catalog. |
| How do names become calls? | [ServiceSandbox](main/api/ServiceSandbox.kt) installs JavaScript functions at execution. They turn positional arguments into a JSON object. The sandbox carries the operation and arguments to the application and enforces the call count. [ServiceCatalog](main/api/ServiceCatalog.kt) validates and invokes the selected method on the retained receiver. |
| Who decides access? | Selected reads are enabled by default. Writes require `allowWrite` and a host predicate. Use `withAccess` for an additional host check before dispatch and again before returning a value. Choose a narrower catalog when the model must not learn a signature. No authorization data is stored in a program. |
| What does a result establish? | [WireType](main/api/WireType.kt) checks the declared shape. [ServiceEnvironment](main/api/ServiceEnvironment.kt) passes the decoded candidate and successful calls to a domain check, required for writes. Only publish values whose evidence is sufficient for the next Action. |
| What changes on reuse? | The selected names, descriptions, types, budgets and application version enter the sandbox compatibility fingerprint. A removed or changed operation refuses an old program, even for an unused entry. Equivalent catalogs with different managed receivers work. Bump the application version for otherwise invisible changes. |

The service catalog builds on the [sandbox provider SPI](../sandbox/main/spi/SandboxProvider.kt). It derives signatures and dispatch from the services you select. The program digest identifies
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
  top-level input and output. Supply Java parameter names with `-parameters` or `@CodeModeParam`.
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

## Run the examples

From `code-mode-prototypes/` with the [module dependencies](../README.md#build-and-run)
cached, run the offline suite or opt into a single live model request.

```sh
mvn -o test
CODE_MODE_CATALOG_AUTHOR="/absolute/path/to/author" mvn -o -Dtest=ServiceCodeModeTest test
```

The trusted executable reads a prompt from stdin and writes only the JavaScript to stdout.
The test uses an empty working directory. The author may use the network. The test saves
the prompt and source under `target/live-catalog/` and records the run in `target/flows/`.
Live tests never read the archived programs. A separate portability test loads the earlier
local JavaScript as an application-supplied program.
