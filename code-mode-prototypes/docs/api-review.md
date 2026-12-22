# An Action can select Spring services for a generated program

One Action handled [three renewal requests](renewal-results.md). The application
supplied the services and result type. The model generated a different program
for each request.

```kotlin
context.codeMode()
    .withServices(customers, orders, pricing)
    .createObject<RenewalReport>(request.content)
```

The [query and service example](query-and-services.md) uses the shorter
`context.codeMode().createObject<FollowUpReport>(request.content)` form.
Its scope comes from the registered Action. You can also [let Spring discover all annotated reads](#spring-service-discovery).

If the same services should be available every time, [declare the scope once](#declared-service-scope).
For an existing program, [skip authoring](#program-generation-and-execution).

The experimental [entry point](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/common/OperationContext.kt),
[scope annotation](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/annotation/CodeModeScope.kt)
and [provider SPI](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/codemode/CodeModeProvider.kt)
are in `embabel-agent-api`. [Build the adapters and workers separately](../README.md#build-and-run).
See [API alternatives](alternatives.md).

## Action contract

The caller supplies the same input type and expects the same result type. In the
[renewal comparison](what-changes.md), the generated program changed which calls
it made and how it combined their replies. Nobody added a report-specific method.
Including order counts alongside IDs requires a DTO change.

With the service adapter, `createObject` checks the candidate before constructing
a Kotlin data class or Java record. An undeclared field, even in a nested list
item, rejects the candidate. A fabricated ID can fit the schema. If a decision
depends on the reads or their values, use `run` with an application assessment.
See [the MVC tests](what-changes.md#http-response-validation)
for what can reach a REST client.

## Spring service discovery

If every Action should see the same approved reads, put
[`@EnableCodeModeServices`](../services/main/spring/EnableCodeModeServices.kt) on one Spring configuration
and supply your chosen `ServiceSandbox` bean. This imports the scanning provider.
Use it in place of the manual provider below.

```kotlin
@Configuration(proxyBeanMethods = false)
@EnableCodeModeServices
class CodeModeConfig

@Service
@CodeModeService("Customer account ledger")
class AccountLedger(private val accounts: Accounts) {
    @CodeModeRead("Look up the tier of a customer", returns = "Tier name such as gold")
    fun tier(@CodeModeParam("Customer identifier") customerId: String): String =
        accounts.tier(customerId)
}

@Action
fun investigate(request: UserRequest, context: OperationContext): Investigation =
    context.codeMode().createObject<Investigation>(request.text)
```

The [Spring test](../services/examples/environment/ServiceScanTest.kt) picks up both a described
service and a service with just `@CodeModeRead`. The model sees the operation signature,
the call limit and the descriptions of the service, method, result and parameters.
The same [annotations](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/annotation/CodeModeService.kt)
work in Java. Java parameter names require `-parameters` or an explicit `@CodeModeParam(name = "sku")`.

```java
@CodeModeService(description = "Search nearby places")
public interface Directory {
    @CodeModeRead(description = "Matches in walking order", maxCalls = 1)
    List<Match> search(@CodeModeParam(name = "term", description = "Requested category") String term);
}
```

At startup Spring validates the read catalog and keeps the managed beans or their scoped proxies.
A bad signature, duplicate grant or unproxied prototype or request bean stops startup. Use a scoped
proxy for a changing receiver, or build a catalog per request with the manual provider. The
[scan](../services/main/spring/EnableCodeModeServices.kt) inspects the local context and checks
methods declared on the bean class or its interfaces. A read inherited only from a superclass stays
out. A lazy factory must advertise a type that exposes the annotated reads.
A plain method, an `@LlmTool` alone, a class description or an `@CodeModeWrite` cannot add a callable read.
The author gets descriptions, so keep private data out of them. A description guides generation.
The service still enforces authorization and the read contract.

Adding a read expands every unscoped Action in that application. For a smaller catalog, pass
the injected beans to `withServices`, declare `@CodeModeScope(AccountLedger::class)`, or register a
caller-specific provider. An explicit scope applies before the model sees any descriptions.
An Action can only narrow an agent's scope. The scan gives no access to raw Spring objects,
framework metadata lists or write grants.

### Method selection from descriptions

The request specified units of K9 available to ship today. Both methods took a SKU and returned an integer.
Only their descriptions told the author which one represented available units. The second run swapped the
descriptions and corresponding fixture implementations.

| Live draft | Where today's stock was described | Only remote callback | Typed result |
| --- | --- | --- | --- |
| [First prompt](../services/flows/service-intent/first.prompt.txt) | First method | [`inventory.first("K9")`](../services/flows/service-intent/first.js) | 17 units |
| [Second prompt](../services/flows/service-intent/second.prompt.txt) | Second method | [`inventory.second("K9")`](../services/flows/service-intent/second.js) | 17 units |

The [test](../services/examples/environment/ServiceIntentTest.kt) checks both prompts agree after
removing the two descriptions. Each [remote worker](../services/flows/service-intent/trace.txt)
made one call. This pair shows the model changed its choice in this example. It tells us nothing about its error rate.

There was a separate failure in the triage example. The author wrote `var actions = actions.list()`.
JavaScript treats the local variable as declared at the start of the function, so it hid the
service before the call. The [JavaScript instructions](../services/main/spi/ServiceLanguage.kt)
now list service names to avoid as local variables. Fresh triage and investigation drafts passed.
This is a prompt hint. A later draft can still make the same mistake.

Replay both saved stock programs and verify the prompts with `mvn -Dtest=ServiceIntentTest#local,ServiceScanTest test` in
`code-mode-prototypes`. For fresh drafts, configure the [remote worker](../services/remote.md#reproduce-on-another-machine)
and set `CODE_MODE_ENV_AUTHOR` to an absolute path to a trusted author command.
Run `mvn -Dtest=ServiceIntentTest#remoteLive test` and check that the test ran without a skip.
The prompts and returned JavaScript are under `target/live-stock-first` and `target/live-stock-second`.

## Provider registration

Register one [`ProgrammingEnvironment`](../services/main/api/ProgrammingEnvironment.kt) as a Spring bean. The platform resolves the provider on each call. The provider factory receives the current `OperationContext`, so facts, permissions and service receivers can differ by caller. For example, a service owner can expose one inventory method.

```kotlin
@Service
class InventoryService(private val repository: InventoryRepository) {
    @CodeModeRead("Units available for sale", maxCalls = 3)
    @Transactional(readOnly = true)
    fun available(sku: String): Int = repository.available(sku)
}
```

Pass the managed receiver to the catalog with `ServiceCatalog.of(inventoryService)`. The annotation declares the intended effect. The service remains responsible for enforcing permissions and read-only behavior.

An environment can also include views bound to the current process. In this [investigation example](../services/examples/environment/InvestigationTest.kt), the application defines the fact, tool, knowledge and AI views. The framework adapters project approved Action and agent metadata.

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

The host chooses a sandbox bean and its worker. The views in the example are application code. Registering an agent alone never starts a worker or exposes other Spring beans. A platform without a provider can run ordinary Actions. Calling `codeMode()` then fails before authoring. Multiple Spring providers need a unique candidate, for example an explicit primary.

## Declared service scope

The [investigation agent](../services/examples/environment/InvestigationTest.kt) needs only the operation context. Registration reads the class and method annotations. `ESCALATE` is the registered name of the support Action.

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

The class supplies the default and the upper bound. The `investigate` Action sees seven functions. Its sibling `triage` declares a complete subset of five. It cannot use `knowledge.search` or `ai.classify`. The `actions` and `agents` arguments select rows returned by the two metadata lists. They give the program no permission to start an Action or agent.

| Where the scope is declared | What the short call gets |
| --- | --- |
| Agent only | The agent's selection on every directly declared Action. |
| Action only | That Action's selection. Siblings retain the provider default. |
| Both | The Action's selection. A wider declaration fails when binding the agent. |
| Neither | All scanned reads with `@EnableCodeModeServices`. A manual catalog still requires an explicit selection. |

The [Java example](../services/examples/java/JavaInvocationTest.java) uses the same context member with a class token.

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

A manual provider can rebuild the catalog for the current caller on each call. The Spring scan shares the approved read catalog and projects it to the current scope. A declaration cannot grant a write, recover a revoked binding or make `createObject` writable. A missing requested service view or explicitly selected method fails before the model runs. A selector on the invocation can narrow the declared scope further. Even `withAllApproved()` stays inside it. See the [scope tests](../services/examples/environment/DeclaredScopeTest.kt).

Registration and execution. [AgentMetadataReader](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/annotation/support/AgentMetadataReader.kt) attaches an immutable [selection](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/codemode/CodeModeSelection.kt) to the Action it creates. Nested states inherit the enclosing class's effective scope. Two paths to a shared state must agree on its effective scope, or registration fails. A method restriction applies to that Action only. If a narrowed triage method returns a state, put the restriction on the state class as well to constrain its own Actions. It does not derive the class from an operation name. The current process must contain exactly one Action with that name and it must be the executing instance. Unregistered contexts and ambiguous matches are refused. See the [registration tests](../../embabel-agent-api/src/test/kotlin/com/embabel/agent/api/annotation/support/CodeModeScopeRegistrationTest.kt) for custom names and proxy behavior.

Provider contract. The framework creates a [CodeModeRequest](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/codemode/CodeModeProvider.kt) from the registered Action. The provider receives one request containing the context and its effective selection. The service provider applies the selection to the caller's current catalog before authoring, linking and host dispatch. A custom provider runs as trusted application code and must enforce the same rules. An annotation cannot constrain an arbitrary provider.

Migrating an earlier example. Remove `CodeModeSupport`, `environment.forAgent(...)` and the environment constructor parameter. Import `com.embabel.agent.api.annotation.CodeModeScope`. Register the provider once on the platform. Recompile consumers against this branch. The assessment, call and receipt types now live in `com.embabel.agent.api.codemode`. The [native API](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/codemode/CodeMode.kt) takes a two-argument assessment in Kotlin and Java.

## Action tests

Use a [recording provider](../../embabel-agent-api/src/test/kotlin/com/embabel/agent/api/codemode/OperationContextCodeModeTest.kt) when testing the framework call alone. For authoring and callbacks, register a real provider and script the model draft as in the [Java inventory test](../services/examples/java/JavaInvocationTest.java). Neither fixture needs a live model.

1. Register the provider in a Spring `GenericApplicationContext` and refresh it. Build the agent from the annotated instance with `AgentMetadataReader().createAgentMetadata(instance)`.
2. In Kotlin, use `IntegrationTestUtils.dummyAgentPlatform(model, spring)`. In Java, use `IntegrationTestUtils.dummyAgentPlatformWithContext(model, spring)`. Start the process with the registered agent, process options and typed input. Run it and assert the typed result.
3. Check what reached the provider as well as the returned value. The [Kotlin test](../../embabel-agent-api/src/test/kotlin/com/embabel/agent/api/codemode/OperationContextCodeModeTest.kt) compares the executing Action by identity. The [Java test](../../embabel-agent-api/src/test/java/com/embabel/agent/api/codemode/OperationContextCodeModeJavaTest.java) checks the inherited class scope and two-argument assessment.

For a unit test without Spring, pass the registered agent, one of its actual Actions and a recording provider to [FakeOperationContext.withCodeMode](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/test/unit/FakeOperationContext.kt). Java and Kotlin use the same factory. A bare `FakeOperationContext.create()` supplies neither a registered Action nor a provider. A second Action with the same name is also refused.

```kotlin
val action = agent.actions.single { it.shortName() == "investigate" }
val context = FakeOperationContext.withCodeMode(agent, action, provider)
val report = investigator.investigate(request, context)
```

### Where errors surface

| When | What fails |
| --- | --- |
| Registration, including Spring metadata scanning | Empty or widened declarations, misplaced annotations, incompatible method managers and conflicting shared states raise `IllegalArgumentException`. |
| Opening the native invocation | No configured provider raises `IllegalStateException`. An unregistered or ambiguous Action raises `IllegalArgumentException`. Spring can also reject an ambiguous provider lookup. |
| Building the live catalog | The service provider rejects a missing service view or method before authoring. Revocation can cause this even after successful registration. |
| Executing a program | A typed read requires an accepted result. An assessed run returns an outcome and any receipts. See the [failure guide](hardening.md). |

For annotated agents with `PlannerType.SUPERVISOR`, the built-in [supervisor](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/annotation/support/SupervisorAgentFactory.kt) registers a synthetic Action that owns the original tools and goal. The identity check includes those exact children. Each keeps its own scope. This covers direct children. Nested wrappers, `SupervisorInvocation` and custom method managers need separate qualification.

## Service selection at invocation

The [triage Action](../services/examples/environment/ScopedInvestigationTest.kt) picks five functions from that catalog. It leaves knowledge retrieval and delegated AI out of this request.

```kotlin
@Agent(description = "Triage one case", actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
class TriageAgent(
    private val services: Services,
    private val escalation: String,
) {
    @Action
    @AchievesGoal(description = "Return a triage summary")
    fun triage(request: UserRequest, context: OperationContext): Triage =
        context.codeMode()
            .withServices(services)
            .withOperations(Blackboard::caseFile, Tools::incident)
            .withActions(escalation)
            .withAgents("support")
            .createObject<Triage>(request.text)
}
```

In Java, each of these two views declares just one approved read. Use a narrow interface to keep it that way.

```java
var triage = context.codeMode()
        .withServices(services)
        .withViews(Blackboard.class, Tools.class)
        .withActions(escalation)
        .withAgents("support")
        .createObject(task, Triage.class);
```

## Invocation scope

Choose the scope in application code before passing the task to the author. Without a bound declaration, a manually registered environment requires a selector or an explicit `withAllApproved()`. Omitting both fails before a model call.

| Selection | What it means |
| --- | --- |
| `withServices(pricing, ledger)` | Select the original receiver instances and retain their approved operations and grant predicates. |
| `withViews(InventoryLookup.class)` | Select an exact registered declaring class or interface. Other views of the same proxy stay hidden. |
| `withOperations(Blackboard::caseFile, Tools::incident)` | Select exact unbound Kotlin method references. Here `Blackboard::caseFile` is a method on the application's [Blackboard view](../services/examples/environment/InvestigationViews.kt). The application chooses which binding it reads. |
| `withOperations(Knowledge::search, Ai::classify)` | The same selector works for any application view. These two methods use a runbook and a delegated model operation in the sample. |
| `withActions(escalation)`, `withAgents("support")` | Filter the [framework metadata adapters](../services/main/api/FrameworkCatalog.kt) by approved platform names. The model can suggest a handoff. Only the application can initiate one through this example. |
| `withAllApproved()` | Choose the full declared scope or, without a declaration, the factory's approved view. `createObject` still exposes only reads. An assessed `run` can also use the factory's write grants. |

Pass method references in one `withOperations` call. `withViews` and `withOperations` narrow the same selection. Different selectors compose. A repeated selector can only narrow its previous set. Exact method references take precedence over a whole receiver in either order. Empty lists grant nothing in that group. Unknown names, attempts to restore a removed operation and attempts to select `actions.list` or `agents.list` as generic operations fail before authoring. Each selection returns a new invocation. Start a fresh invocation for a different scope.

Service selection uses host identities. `withServices` matches the injected instance, including a proxy.
A class literal selects a registered view by exact type. A Kotlin reference such as `Tools::incident`
selects its declared JVM method. A bound reference such as `tools::incident` is rejected because the
provider owns the live receiver. A script alias can change without changing a host selector.
[Tests](../services/examples/environment/TypedViewTest.kt) cover distinct views on one proxy and
denied attempts to restore a sibling method.

### Explicit setup and grants

Kotlin can grant one declared write with `allowWrite(SecuredPricing::applyDiscount, approval::allowsDiscount)`.
Java can use `allowWrite(InventoryService.class, grant)` for a registered view with exactly one eligible
write. If that view has two, the host rejects the grant. Use separate write interfaces to distinguish them.


Use [ServicePrograms](../services/main/api/ServicePrograms.kt) only when the application builds its own catalog outside the registered path. This lower-level helper does not look up a platform provider or apply an Action declaration. Keep it out of code that relies on the declared scope. Both fluent paths use the same two-argument assessment. The input-aware assessment belongs to the standalone sandbox. With `ServicePrograms.using(context, sandbox)`, the first `withServices` installs a catalog from receivers or accepts a prepared `ServiceCatalog`. Grant eligible writes on that initial catalog, then narrow. On the native path, authorize writes in the factory and use [an assessed run](../services/examples/environment/FluentTransactionTest.kt). The Action cannot add grants. Neither path allows replacing an installed catalog.

```kotlin
val scoped = ServicePrograms.using(context, sandbox)
    .withServices(pricingService, renewalLedger)
    .allowWrite(SecuredPricing::applyDiscount, approval::allowsDiscount)
    .allowWrite(RenewalLedger::post, approval::allowsPosting)
    .withServices(pricingService)
```

The first service list counts as a receiver selection on both paths. For example, selecting pricing and ledger, then selecting only `SecuredPricing::amountCents` with `withOperations`, limits the pricing receiver to that method and keeps the separate ledger selection. To remove the ledger, narrow by receiver first, as above.

The pricing grant survives because the exact receiver remains selected. The ledger and its grant drop out. A different pricing instance fails selection. [Java regression tests](../services/examples/java/JavaInvocationTest.java) exercise both setup paths and check that the retained grant runs before invocation and before release.

### Tool exposure

[`@LlmTool`](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/annotation/LlmTool.kt) opts a method into Embabel tool discovery. Code mode requires its own opt-in. A method marked with both `@LlmTool` and `@CodeModeRead` appears once in each surface when both are registered. A tool alias does not create another JavaScript function. The [discovery test](../services/examples/ServiceOptInTest.kt) checks all three annotation combinations. The sample `Tools.incident` manually wraps a `Tool`. It provides no automatic bridge to the tool registry.

### Caller authority and task text

[`ServiceSandbox(provider)`](../services/main/api/ServiceSandbox.kt) runs callbacks on the waiting caller thread for plain objects and Spring proxies. This includes the language example below. `SpringServiceSandbox` also uses the caller and supplies Spring transaction support. Explicit `CallbackThread.PROVIDER` opts out on the plain service sandbox. The lower-level standalone `Sandbox` keeps its provider-thread default.

The [author](../services/main/api/ServicePrograms.kt) includes the task text in the prompt. Treat it as untrusted. A request can influence which granted operations the model tries and with what arguments. Keep the factory scoped to the caller, choose the smallest useful selection, and enforce permissions and argument checks in the host. The [selection tests](../services/examples/environment/ProgrammingEnvironmentPolicyTest.kt) show that text asking for additional services or writes cannot add them to the prompt's declarations or the worker bindings. They do not establish that every use of a granted method is safe.

## What can the author call?

The Action stays the same. An adapter or a developer inspecting a draft can use
[language services](../services/main/api/LanguageServices.kt) on the selected
service environment. The same selection supplies prompt instructions, parameter
descriptions, call limits, return types and the spelling of each call.

```kotlin
val catalog = ServiceCatalog.of(customers, orders, pricing)
val environment = ServiceEnvironment(catalog, Unit::class.java, RenewalReport::class.java)
    .withLanguage(language)
val help = environment.languageServices
val match = help.complete("orderService.comp").single()
println(match.call)
println(match.function.description)
val check = help.check(draft)
```

Java callers use the same view. For example, given a typed service environment,

```java
var help = environment.getLanguageServices();
var match = help.complete("orderService.comp").getFirst();
System.out.println(match.getCall());
if (help.check(draft) instanceof SourceCheck.Rejected problem) {
    System.out.println(problem.getMessage());
}
```

The prefix is partial source typed by an author. It cannot select a bean or grant
a method. The application still controls the catalog. In an Action, use the
framework's scoped catalog. Building a new catalog from beans is an explicit
application choice and does not inherit the Action's scope.

| Language | Call form for the same order count |
| --- | --- |
| JavaScript and TypeScript | `orderService.completed(customerId)` |
| Typed Lisp | `(orderService/completed orderService customerId)` |
| SCI renewal worker | `(completed customerId)` |
| SpEL renewal workers | `#completed(customerId)` |

A check returns `Unavailable`, `SyntaxChecked`, `TypeChecked` or `Rejected`.
A rejection can include a one-based line and column. The
[Lisp adapter](../providers/typed-lisp/main/TypedLisp.kt) checks types against
the selected methods and the report. The comparison harness supplies a
syntax-only JavaScript checker. The ordinary JavaScript, SCI and SpEL adapters
report `Unavailable`. Checking never runs the program or spends a service call.
Pass `DraftChecks(server, maxRepairs = 1)` when configuring the programming
environment to require a successful check and allow one correction before
execution. The [language service examples](language-services.md) show a
JavaScript parser, a TypeScript compiler, a Lisp checker and the LSP interface.
`prepare` returns the executable source on success. With TypeScript this is
emitted JavaScript. The default invocation still requests one draft. A service
or worker failure never starts a draft repair.

See [scope and signature tests](../services/examples/languages/LanguageAdmissionTest.kt)
and [how adapters separate authoring from execution](architecture.md#language-adapter).

## Worker languages

JavaScript is the default for worker examples. Applications can also install the [opt-in JVM Lisp default](typed-lisp-pilot.md). The [renewal comparison](../services/examples/languages/RenewalComparison.kt) pairs the provider and language when constructing the environment. All profiles use the same Action.

```kotlin
val environment = ProgrammingEnvironment(ServiceSandbox(provider), language) {
    ServiceCatalog.of(customers, orders, pricing)
}

// Inside the Action
val report = context.codeMode()
    .withServices(customers, orders, pricing)
    .createObject<RenewalReport>(request.content)
```

The provider advertises one language ID. Configure the language on the environment. The native invocation is language independent. The adapter-specific API also supports `withLanguage(language)` on an explicit invocation or a `ServiceEnvironment`. A mismatch refuses the request before authoring.

### Renewal eligibility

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

## Result acceptance

- `createObject<T>` returns a decoded value only for `ACCEPTED`. Both setup paths project reads only. Use an assessed `run` for writes. If execution returns any other status, inspect `CodeModeException.outcome`. Authoring errors can propagate directly.
- `run<T>` returns a [`CodeModeOutcome<T>`](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/codemode/CodeModeOutcome.kt). Supply a [`ResultAssessment<T>`](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/codemode/CodeMode.kt) that checks the decoded candidate against the ordered calls whose replies the host released. A valid DTO can still contain an invented customer ID.
- `transactional()` selects the Spring execution boundary. It requires a configured transaction manager and adds no authority. See [transaction semantics](architecture.md#transactions-and-worker-loss).

### A write-only receiver

A [label printer](../services/examples/aop/ShipmentRetryTest.kt) needs only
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
        .allowWrite(SecuredPricing::applyDiscount, approval::allowsDiscount)
        .allowWrite(RenewalLedger::post, approval::allowsPosting)
}
```

The [renewal Action](../services/examples/environment/FluentTransactionTest.kt) narrows the two receivers to the granted methods and checks that both services agree. Keep authorization and assessment separate. Rejecting the final report cannot undo an independent commit.

```kotlin
val result = context.codeMode()
    .withServices(pricingService, renewalLedger)
    .withOperations(SecuredPricing::applyDiscount, RenewalLedger::post)
    .transactional()
    .run<Int>(request.text) { amount, calls ->
        val expected = listOf("securedPricing.applyDiscount", "renewalLedger.post")
        if (amount == 1_000 && calls.map { it.operation } == expected &&
            calls.all { it.isWrite && it.value.asInt() == amount }) {
            Assessment.Supported(amount)
        } else {
            Assessment.Rejected("Discount and ledger must agree")
        }
    }
```

In Java the [assessment callback](../services/examples/java/JavaInvocationTest.java) accepts a `ResultAssessment<Integer>`. Here `verifyPosting` is an application function that checks both released calls and returns an `Assessment<Integer>`.

```java
var outcome = context.codeMode()
        .withServices(pricingService, renewalLedger)
        .transactional()
        .run(task, Integer.class, (amount, calls) -> verifyPosting(amount, calls));
```

## Program generation and execution

For a standalone sandbox with no service catalog, see the [typed contract examples in Kotlin and Java](../sandbox/README.md). A caller with a program and a provider needs no model or agent process.

The native outcome exposes an optional `AuthoredProgram` with source and a digest. If you need a reusable `Program`, use the adapter below. It keeps the contract binding and takes typed input separately. The [Java test](../services/examples/java/JavaServiceTest.java) uses a directory proxy and two record types.

```java
var env = new ServiceEnvironment<>(ServiceCatalog.of(proxy), Request.class, Selection.class);
var generated = new ServicePrograms(context).write(env, "Find the nearest places.");
var supplied = env.program("function main(input) { return {places: places.search(input.term)}; }");
var first = sandbox.run(env, generated, new Request("tea"));
var second = sandbox.run(env, supplied, new Request("coffee"));
```

The same sandbox entry point is available from Kotlin.

```kotlin
val env = ServiceEnvironment(ServiceCatalog.of(proxy), Request::class.java, Selection::class.java)
val program = ServicePrograms(context).write(env, "Find the nearest places.")
val outcome = sandbox.run(env, program, Request("tea"))
```

Supplying source and reusing a retained `Program` both skip the author. Rebuild the environment with current receivers and permissions for each new caller. A compatible program reads fresh data and can repeat effects. The prototype provides no persistent approval store or automatic retry.

The [seven proposed follow-on features](future-work.md) explore what this API would need
to support saving, reviewing, sharing and scheduling a program.

## Host policy

An application can bind a [sandbox policy](hardening.md) to a trusted request scope, then inject the resulting sandbox into its programming environment. On `AUTHORIZATION_DENIED`, inspect the [denial phase on the receipt](method-security.md) and check `outcome.writeMayHaveRun` across the whole attempt before considering a retry. A refusal after a service executes can leave a write even though the result is absent.

## Decisions for maintainers

| Topic | Prototype choice | Trade-off |
| --- | --- | --- |
| Entry point | Use the native `OperationContext.codeMode()` member. Bind a provider on the platform. | The framework owns the fluent API and SPI. An application still chooses the execution backend. |
| Scope inheritance | Select a complete subset of the class declaration. Reject additions before authoring. | An Action must repeat the service types it keeps. Omitted methods and metadata rows stay hidden. |
| Service selection | Use an injected bean, a declaring type or an unbound Kotlin method reference. | `withActions` and `withAgents` still select metadata rows by platform name. |
| Callback thread | Default service dispatch to the caller. Keep the standalone sandbox on the provider thread by default. | Synchronous Spring calls see the caller's authority, MDC and any ambient transaction. A blocking method can hold the caller. |
| Repeated selection | Narrow by receiver identity and preserve surviving grants on both paths. | Replacing a catalog or switching to unrelated receivers requires a fresh invocation. |
| Default access | Only applications that opt into the Spring scan get all annotated reads by default. | Adding a read expands that catalog. Select a narrow view or exact method references when that matters. |
| Tool annotations | Keep independent opt-ins. With both annotations, the method can be invoked through both surfaces. | Enforce policy in the shared service and account for both access paths. |
| Java assessment | Native `run` takes a two-argument `ResultAssessment<O>`. The standalone [`ServiceAssessment<I, O>`](../services/main/api/ServiceEnvironment.kt) also receives a reconstruction of the projected input. | Java callers of the native API never need to name `kotlin.Unit`. |
| Business validation | Require assessment for every write. Encourage it for decisions consumed by other Actions. | The host defines what evidence is sufficient. |
| Experimental features | Keep language adapters, remote transport and transaction integration replaceable. | Each combination needs evidence for its actual binding, failure and context behavior. |
