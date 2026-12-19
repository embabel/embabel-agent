# Review of native code mode

**Decision for the team.** Keep the native Action call and make the provider an application choice. Start with a read-only preview. Hold general write support until the host can reconcile a lost reply and an Action retry against a durable business operation. The [retry example](qualification.md#one-action-history-entry-two-commits) produced two committed labels for one Action history entry.

**How much can change behind one signature?** The [local comparison](what-changes.md)
ran three earlier model drafts through a single registered `RenewalReview.review`.
One checked every customer, one kept a running winner and one calculated a
median. The same Spring receivers served all three. A second check ran both
Embabel tool loops against those reads. The [proxy and REST checks](what-changes.md#what-happens-to-our-spring-advice)
cover separate fixtures. None of these runs required a new model request.

A typed criteria Action with the right operators can cover all three requests.
The design question is whether we want to keep extending those operators or
let the model supply a computation within the existing service and result contract.

## What developers get

A developer declares the operations once, beside the agent or Action. The framework registers those names against the actual Action. When the Action calls `context.codeMode().createObject<Investigation>(request.text)`, the application provider offers a current view of the allowed reads. A model chooses a computation. Service calls run on the host, where the application still owns authorization and result acceptance.

- [Kotlin and Java API](api-review.md#declare-a-scope-once) shows the class default, the narrower sibling Action and the Java class token.
- [Spring registration](api-review.md#start-with-a-registered-environment) shows the one provider bean. There is no delegate, agent constructor dependency or implicit bean scanning for guest functions.
- [Provider contract](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/codemode/CodeModeProvider.kt) defines the request. [Service provider](../services/main/api/ProgrammingEnvironment.kt) shows how to project the catalog. [Standalone authoring](../services/main/api/ServicePrograms.kt) is a separate, application-controlled path.
- [Qualification](qualification.md#native-action-api-verification) gives the tested revision, commands, pass counts and skips. Read the [authorization evidence](method-security.md) before considering writes.

## What ran remotely

These are the model's five JavaScript drafts for the [reviewed implementation](https://github.com/embabel/embabel-agent/commit/ecb9fb58bc493e276832e0384e578cb0aea80cb7). They ran in separate Linux workers with the same host API. The worker received bindings to host callbacks. Spring beans, database connections and the caller's credentials stayed in the host process. The examples used synthetic inputs.

| Action | What happened |
| --- | --- |
| Investigate | The class scope admitted seven functions. The result was gold tier, a degraded incident, high severity and a support handoff. The delegated classifier was scripted. |
| Triage | The method scope and the explicit selectors gave the model the same five signatures. Both workers called the case file, account tier, incident, Action list and agent list in that order. Neither could see the knowledge or AI functions. |
| Post renewal | The author observed no active transaction or JDBC binding. Pricing applied 1,000 cents and the ledger posted the same amount. A caller rollback left all three test tables empty. |
| Investigate refunds | The program wrote a grouped SQL query against the service contract. The host returned C17 and C39 in descending refund order. |

<details>
<summary>Investigation with the class default</summary>

```javascript
function main(input) {
  var caseFile = blackboard.caseFile()
  var tier = services.accountTier(caseFile.customerId)
  var status = tools.incident(caseFile.product)
  var severity = ai.classify(status)
  var instruction = knowledge.search(caseFile.product)
  var action = actions.list()[0]
  var agent = agents.list()[0]

  return {
    tier: tier,
    status: status,
    severity: severity,
    instruction: instruction,
    action: action,
    agent: agent
  }
}
```

</details>

<details>
<summary>Identical author prompt for the two triage paths</summary>

```text
Write only the source of one synchronous JavaScript function main(input).
Use ES5 syntax with var, arrays and plain objects. No imports, async, Markdown or type annotations.
Call the listed functions directly using positional arguments. They return values or throw.
The signatures use integer for a signed 32-bit number and T[] for an array of T.
Task: Read the current case, look up its account tier and incident status, and return both with the complete unmodified lists of visible actions and agents.
Input: {}
Return: {tier: string, status: string, actions: {name: string, description: string, inputs: string[], outputs: string[], preconditions: string[]}[], agents: {name: string, description: string}[]}
actions.list() -> {name: string, description: string, inputs: string[], outputs: string[], preconditions: string[]}[]   [up to 1 calls]
  Public Action metadata, without execution authority. List approved actions with input and output types and declared preconditions
agents.list() -> {name: string, description: string}[]   [up to 1 calls]
  Other agents available for a proposed handoff. List approved agent names and descriptions without starting another process
blackboard.caseFile() -> {customerId: string, product: string}   [up to 1 calls]
  Blackboard. Read the customerId and product for this investigation
services.accountTier(customerId: string) -> string   [up to 1 calls]
  Services. Look up the account tier for the case file's customerId
tools.incident(product: string) -> string   [up to 1 calls]
  Tools. Check the incident status for the case file's product
```

</details>

<details>
<summary>Triage with the Action declaration</summary>

```javascript
function main(input) {
  var caseFile = blackboard.caseFile();
  return {
    tier: services.accountTier(caseFile.customerId),
    status: tools.incident(caseFile.product),
    actions: actions.list(),
    agents: agents.list()
  };
}
```

</details>

<details>
<summary>Triage with explicit selectors</summary>

```javascript
function main(input) {
  var caseFile = blackboard.caseFile()
  return {
    tier: services.accountTier(caseFile.customerId),
    status: tools.incident(caseFile.product),
    actions: actions.list(),
    agents: agents.list()
  }
}
```

</details>

<details>
<summary>Renewal through the Spring proxies</summary>

```javascript
function main(input) {
  var cents = securedPricing.applyDiscount('C41');
  return renewalLedger.post('C41', cents);
}
```

</details>

<details>
<summary>Refund query through the SQL service</summary>

```javascript
function main(input) {
  var statement = "SELECT c.id AS customer, SUM(r.cents) AS score FROM customers c JOIN orders o ON o.customer_id = c.id JOIN refunds r ON r.order_id = o.id WHERE c.region = :region AND o.state = 'PAID' GROUP BY c.id HAVING SUM(r.cents) >= :minimum ORDER BY score DESC, customer ASC LIMIT 10";
  return { rows: salesReports.sql(statement, 'west', 100) };
}
```

</details>

## What changed after review

The review covered the [initial change](https://github.com/embabel/embabel-agent/compare/fd466c6ea3ac57ff2e4d9557fb7da64f95cbfb7c...5905e2a66d7379383bf1bb228bb3672c94ba471f) and the [revised change](https://github.com/embabel/embabel-agent/compare/fd466c6ea3ac57ff2e4d9557fb7da64f95cbfb7c...ecb9fb58bc493e276832e0384e578cb0aea80cb7). The [correction commit](https://github.com/embabel/embabel-agent/commit/ecb9fb58bc493e276832e0384e578cb0aea80cb7) isolates the response to the first pass.

| Finding | Resolution | Evidence |
| --- | --- | --- |
| A nested state could recover operations its enclosing state had removed. | Carry each class's effective selection into its nested states. Reject a shared state when paths disagree, including on metadata rows or an absent scope. | [Registration and convergence tests](../../embabel-agent-api/src/test/kotlin/com/embabel/agent/api/annotation/support/CodeModeScopeRegistrationTest.kt) |
| A public adapter shortcut could skip the unique Action check. | Remove that shortcut. Construct one checked `CodeModeRequest` from the current context. The caller cannot pass a second independent scope. | [Request construction](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/codemode/CodeModeProvider.kt) and [invalid contexts](../services/examples/environment/DeclaredScopeTest.kt) |
| The main framework build had no tests of the native call. | Run registered Java and Kotlin Actions through a Spring platform with a recording provider. Check the exact Action, effective scope, missing provider and duplicate names. | [Kotlin](../../embabel-agent-api/src/test/kotlin/com/embabel/agent/api/codemode/OperationContextCodeModeTest.kt) and [Java](../../embabel-agent-api/src/test/java/com/embabel/agent/api/codemode/OperationContextCodeModeJavaTest.java) |
| Competing helper names and assessment signatures obscured the public API. | The service adapter uses `ServicePrograms`. Both fluent paths accept the candidate and released calls. Only a typed sandbox assessment also needs its explicit input. | [Framework API](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/codemode/CodeMode.kt) and [adapter](../services/main/api/CodeModeInvocation.kt) |
| A refusal test could pass for an unrelated reason. | Check the missing operation, widening and empty-selection errors. Remove a current write grant and verify no new author request or write. | [Scope tests](../services/examples/environment/DeclaredScopeTest.kt) |
| Reviewers could not reproduce the reported counts. | Pin the code, publish the selections, identify the optional author settings and separate host tests from off-machine runs. | [Reproduction](qualification.md#reproduce-the-native-runs) |

## Findings on the revised API

An independent check identified a compatibility issue for annotated agents with `PlannerType.SUPERVISOR`. The platform registers a synthetic supervisor while its tool and goal methods run as their original Actions. The original identity check refused those calls. The [follow-up](https://github.com/embabel/embabel-agent/commit/34d442515963699b88608753193525b199f5492e) includes the supervisor's direct children in the unique identity check. See [follow-up evidence](qualification.md#supervisor-and-test-context-verification). The [supervisor test](../../embabel-agent-api/src/test/kotlin/com/embabel/agent/api/codemode/OperationContextCodeModeTest.kt) covers two distinct selections, another agent's same-named child and duplicate membership.

| Product question | Decision |
| --- | --- |
| How do I unit-test the one-line call without Spring? | Use the [test context factory](api-review.md#test-a-registered-action) with a registered Action and a recording provider. |
| Does a restriction follow the process into a new state? | The method declaration applies to one Action. Set a state class scope to constrain its Actions. A nested state inherits its enclosing class's upper bound. |
| Can an Action implementation drop the scope? | The annotation reader refuses an unsupported method manager. Supervisor dispatch previously refused the original Action before authoring. It did not grant broader access. A custom replacement that discards metadata is outside this result. |
| Which `CodeMode` do I import? | Native calls require no import for the return type. The older [contract experiment](../sandbox/README.md) retains a different helper with the same simple name. Use a qualified import when comparing both. |
| Is provider interchangeability proved? | The dispatch SPI is exercised with a recording provider and the service implementation. A reusable provider conformance suite remains a release gate. |

## Trust and release boundaries

**Provider authors.** Treat the provider as trusted application code. A request records which Action is running and its declared selection. The provider must enforce it in authoring, linking and host dispatch. Validate permissions at each call. The annotation cannot constrain a replacement provider, an arbitrary Spring bean or standalone application code. The host still needs to vet what each read can disclose.

**Framework maintainers.** Registration for annotated methods currently relies on `MultiTransformationAction`. The identity check explicitly recognizes direct children of the built-in annotated supervisor. Nested wrappers, custom planners and the separate `SupervisorInvocation` API need their own qualification. Decide whether to introduce a shared registration contract when a second supported wrapper needs one. The sandbox examples share outcome and assessment types with the Agent module. The [proposed module split](delivery-and-release.md) remains a release task.

**Application teams.** A write needs a current host grant and an assessed run. A successful transaction cannot promise exactly-once business effects across Action retries. A local JavaScript child process shares host permissions. Choose a worker with independently qualified controls for untrusted workloads.

## Review method

The static review covered the changed framework API, registration, service adapter, examples and guides. Separate product and engineering passes examined user experience, failure handling, concurrency, authorization, compatibility and maintainability. Independent checks challenged the findings against source. The [test evidence](qualification.md#native-action-api-verification) comes from separate executions. These results do not certify every extension point or a production sandbox.
