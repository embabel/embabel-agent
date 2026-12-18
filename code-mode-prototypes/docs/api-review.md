# Code mode API for review

**Status** — experimental, isolated from the main Embabel build. The examples use the service API in Alternative G. The last section proposes decisions for a supported API.

A renewal service can look up completed orders. The next request might ask for customers below the median order count. The application can give the model a small set of functions, let it write that computation at runtime, then validate its proposed answer. The developer still defines the Action, the output type and the authority available to each invocation.

## Start with a registered environment

The application supplies a [`ProgrammingEnvironment`](../alternative-g-service-catalog/main/api/ProgrammingEnvironment.kt). Its factory receives the current `OperationContext` on each call to `codeMode()`. For example, a service owner can expose one inventory method.

```kotlin
@Service
class InventoryService(private val repository: InventoryRepository) {
    @CodeModeRead("Units available for sale", maxCalls = 3)
    @Transactional(readOnly = true)
    fun available(sku: String): Int = repository.available(sku)
}
```

Pass the managed receiver to the catalog with `ServiceCatalog.of(inventoryService)`. The annotation declares the intended effect. The service remains responsible for enforcing permissions and read-only behavior.

An environment can also include views bound to the current process. In this [investigation example](../alternative-g-service-catalog/examples/environment/InvestigationTest.kt), the application defines the fact, tool, knowledge and AI views. The framework adapters project approved Action and agent metadata.

```kotlin
val environment = ProgrammingEnvironment(sandbox) { context ->
    ServiceCatalog.of(
        services, Blackboard(context), Tools(), Knowledge(), Ai(context),
        ActionCatalog(context, approvedActions),
        AgentCatalog(context, approvedAgents),
    )
}
```

An agent can delegate the Kotlin member extension to that environment. The prototype leaves the core `OperationContext` interface unchanged.

```kotlin
@Agent(description = "Investigate a customer incident", actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
class Investigator(environment: ProgrammingEnvironment) : CodeModeSupport by environment {
    @Action
    @AchievesGoal(description = "Return an investigation with a suggested handoff")
    fun investigate(request: UserRequest, context: OperationContext): Investigation =
        context.codeMode().createObject<Investigation>(request.text)
}
```

The equivalent Java call uses a class token.

```java
var report = environment.codeMode(context)
        .createObject(task, Investigation.class);
```

## Limit what one invocation can see

With **no selectors**, all approved operations for the chosen terminal method are available. The first selector starts an explicit list. Different groups compose in any order. Selecting the same group again can only narrow it. An empty selection grants nothing from that group. An unknown entry fails before authoring. Each call builds a new invocation, leaving the original one intact.

```kotlin
val triage = context.codeMode()
    .withServices(services)
    .withBlackboard("caseFile")
    .withTools("incident")
    .withActions(escalation)
    .withAgents("support")
    .createObject<Triage>(request.text)
```

Here `escalation` is a registered platform Action name. The [triage test](../alternative-g-service-catalog/examples/environment/ScopedInvestigationTest.kt) checks the rows returned by both metadata functions. The model can suggest a handoff. The application retains the decision to initiate it.

| Selection | Host interpretation |
| --- | --- |
| `withServices(pricing, ledger)` | Match the registered receivers by identity. Retain their eligible methods and existing grants. |
| `withBlackboard("caseFile")` | Expose one typed accessor. The view controls which facts it returns. |
| `withTools("incident")`, `withKnowledge("search")`, `withAi("classify")` | Choose published functions. Each implementation controls arguments, data access and downstream effects. |
| `withActions(escalation)`, `withAgents("support")` | Filter the host's `list()` results by approved names. The lists describe possible work. |

**Explicit setup without a registered environment** starts empty. For example, [Java callers](../alternative-g-service-catalog/examples/java/JavaInvocationTest.java) can use `CodeMode.using(context, sandbox).withServices(inventoryService).createObject(task, StockReport.class)`. On this path each service selection replaces the previous one. The application can also provide its own catalog and write grants. Framework selectors require a registered environment.

## Choose a language the worker supports

JavaScript is the default. The [renewal comparison](../alternative-g-service-catalog/examples/languages/RenewalComparison.kt) pairs the provider and language when constructing the environment. All profiles use the same Action.

```kotlin
val environment = ProgrammingEnvironment(ServiceSandbox(provider), language) {
    ServiceCatalog.of(customers, orders, pricing)
}

// Inside the Action
val report = context.codeMode()
    .withServices(customers, orders, pricing)
    .createObject<RenewalReport>(request.content)
```

To override the default, call `withLanguage(language)` on the invocation. The provider advertises one language ID. Choosing a language leaves the provider and existing permissions in place. A mismatch refuses the fluent request before authoring. For separate execution, call `withLanguage(language)` on the `ServiceEnvironment` used to author or supply the program.

### Which customers qualify for a renewal discount?

For a filter, SpEL can express the whole query in one line. The following examples illustrate the guest syntax for the same three reads.

```text
#renewing().?[#eligible(#completed(#this))]
```

The Small Clojure Interpreter (SCI) running inside Babashka can use a collection function.

```clojure
(filterv (fn [id] (eligible (completed id))) (renewing))
```

JavaScript exposes the service names directly and constructs the report in the guest.

```javascript
function main(input) {
  var ids = customerService.renewing().filter(function (id) {
    return pricingService.eligible(orderService.completed(id))
  })
  return { customerIds: ids }
}
```

Now ask for customers below the median order count. The program must retain the association between IDs and counts, sort a copy and recover the original report order. JavaScript variables and SCI's `let` make those intermediate values explicit. The second SpEL profile adds a worker-defined `#bind` helper to explore the same need.

The SpEL and SCI adapters accept only the three renewal reads and convert an ID sequence into the declared report. Arbitrary environments would require additional binding and type conversion work. See the [actual generated programs and results](renewal-results.md) and [language and provider responsibilities](architecture.md#language-and-provider-responsibilities).

## Choose how to accept the result

- **`createObject<T>`** returns a decoded value only for `ACCEPTED`. A registered environment projects reads only. An explicitly supplied write-enabled catalog requires an assessment. If execution returns any other status, inspect `CodeModeException.outcome`. Authoring errors can propagate directly.
- **`run<T>`** takes an assessment and returns an `Outcome<T>`. Use this for writes and for reads requiring evidence. The assessment receives a fresh reconstruction of the projected input, the decoded candidate, and the ordered calls whose responses the host released. A valid DTO can still contain an invented customer ID.
- **`transactional()`** selects the Spring execution boundary. It requires a configured transaction manager and adds no authority. See [transaction semantics](architecture.md#transactions-and-worker-loss).

### A write-only receiver

A [label printer](../alternative-g-service-catalog/examples/aop/ShipmentRetryTest.kt) needs only
`@CodeModeWrite fun issue(shipment: String): Int`. Passing the receiver exposes zero operations until
the application grants `labelPrinter.issue`. An explicitly granted write also requires an assessment.
The [retry experiment](qualification.md#one-action-history-entry-two-commits) shows why the service
must still own the business key. The per-attempt budget resets on a new Action attempt.

### Example of an assessed write

An application registers a Spring sandbox and grants two `@CodeModeWrite` methods. In this abbreviated example, `approvalFor` denotes application policy. Its predicates inspect the proposed JSON arguments against a trusted customer ID and amount. The host checks each predicate before dispatch and again before releasing a value.

```kotlin
val environment = ProgrammingEnvironment(SpringServiceSandbox(provider, manager)) { context ->
    val approval = approvalFor(context)
    ServiceCatalog.of(pricingService, renewalLedger)
        .allowWrite("securedPricing.applyDiscount", approval::allowsDiscount)
        .allowWrite("renewalLedger.post", approval::allowsPosting)
}
```

The [renewal Action](../alternative-g-service-catalog/examples/environment/FluentTransactionTest.kt) checks that both services agree. Keep authorization and assessment separate. Rejecting the final report cannot undo an independent commit.

```kotlin
val result = context.codeMode()
    .withServices(pricingService, renewalLedger)
    .transactional()
    .run<Int>(request.text) { _, amount, calls ->
        val expected = listOf("securedPricing.applyDiscount", "renewalLedger.post")
        if (amount == 1_000 && calls.map { it.operation } == expected &&
            calls.all { it.isWrite && it.value.asInt() == amount }) {
            Assessment.Supported(amount)
        } else {
            Assessment.Rejected("Discount and ledger must agree")
        }
    }
```

In Java, an application can supply the same check as a `ServiceAssessment<kotlin.Unit, Integer>`.

```java
var outcome = environment.codeMode(context)
        .withServices(pricingService, renewalLedger)
        .transactional()
        .run(task, Integer.class, assessment);
```

## Separate authoring from execution

For a standalone sandbox with no service catalog, see the [typed contract examples in Kotlin and Java](../alternative-f-typed-sandbox/README.md). A caller with a program and a provider needs no model or agent process.

Use the lower-level API to inspect source, supply application-owned code, retain a program or pass typed input separately. The [Java test](../alternative-g-service-catalog/examples/java/JavaServiceTest.java) uses a directory proxy and two record types.

```java
var env = new ServiceEnvironment<>(ServiceCatalog.of(proxy), Request.class, Selection.class);
var generated = new CodeMode(context).write(env, "Find the nearest places.");
var supplied = env.program("function main(input) { return {places: places.search(input.term)}; }");
var first = sandbox.run(env, generated, new Request("tea"));
var second = sandbox.run(env, supplied, new Request("coffee"));
```

The same sandbox entry point is available from Kotlin.

```kotlin
val env = ServiceEnvironment(ServiceCatalog.of(proxy), Request::class.java, Selection::class.java)
val program = CodeMode(context).write(env, "Find the nearest places.")
val outcome = sandbox.run(env, program, Request("tea"))
```

Supplying source and reusing a retained `Program` both skip the author. Rebuild the environment with current receivers and permissions for each new caller. A compatible program reads fresh data and can repeat effects. The prototype provides no persistent approval store or automatic retry.

## Apply host policy

An application can bind a [sandbox policy](hardening.md) to a trusted request scope, then inject the resulting sandbox into its programming environment. Check `outcome.writeMayHaveRun` before considering a retry. A refusal after a service executes can leave a write even though the result is absent.

## Decisions for maintainers

| Question | Recommendation | Trade-off |
| --- | --- | --- |
| Where should code mode enter the framework? | Start with an injectable environment. Keep the explicit setup for applications with their own service catalogs. | Kotlin delegation adds a line per agent. The explicit path has different selection defaults. |
| Should the full approved view be the default? | Keep it for small, deliberately scoped environments. Encourage selectors on workflows with sensitive data or high call costs. | Larger catalogs consume prompt space and disclose additional metadata. |
| Which operations need business validation? | Require assessment for every write. Encourage it for decisions consumed by other Actions. | The host must define what evidence is sufficient. |
| What should remain experimental? | Keep language-specific adapters, remote transport and transaction integration separately replaceable. | Each combination needs evidence for its actual binding, failure and context behavior. |
