# Code Mode in Embabel Agent

**Design review, 24 December 2026.** See [draft PR #2398](https://github.com/embabel/embabel-agent/pull/2398). The API proposal is on `james/feat/code-mode-framework` at `b4c1cd3c3031e5f7adf9b9df52892354644841a6`. Start with `embabel-code-mode-api/README.md`. That revision contains contracts only. The examples and measurements elsewhere in this branch describe the earlier prototype.

## Recommendation

Give the model one Code Mode Tool for the work a single program can legitimately do together. Configure that Tool the way we configure other composite Tools in Agent. The prompt already knows how to offer it. There is no reason to teach the prompt, the agent scanner or the operation context how to build a programming environment.

```kotlin
val code = factory.create()
    .withToolObject(reports)
    .withTool(customerLookup)

return context.promptRunner()
    .withTool(code)
    .withTool(policySearch)
    .createObject<Report>(request.content)
```

The model can write a program that queries refunds and calls `customerLookup` for the customers it found. It can ask `policySearch` a question separately. Moving `policySearch` inside the first chain lets the program use it. Adding it to both chains makes both routes available and requires the host to account for both.

The distinction matters even when the same object backs both routes. The author of an Action chooses which capabilities a program can combine, which the model can call directly and where the final answer must come from.

| What the application needs | Who chooses the work | Who accepts the result |
| --- | --- | --- |
| A conversation that can use code | The model may call the Tool, use another allowed Tool or answer directly. | The host controls each release. The model can use the reply in its final answer. |
| A report that must come from a program | The Action requires a host decision tied to this request and program. | The Action can withhold the report. The conversational contract alone cannot supply this guarantee. |
| A supplied or approved calculation | The application supplies source and inputs to `ProgramHost.run`. | The host checks current authority and compatibility. No authoring turn is needed. |

## Changes from the previous preview

The [previous API](https://github.com/embabel/embabel-agent/blob/6feb0093954a01ef15f8a8a9935cb5948389006b/embabel-code-mode-api/README.md) could already compose services and Tools. The change is who owns that composition. This is a source and binary break for the experimental preview.

| Previous preview | Revised contract |
| --- | --- |
| `context.codeMode().…tool()` | Supply a `CodeModeTool` or use `CodeModeToolFactory.create()`. Register it with the existing `PromptRunner.withTool`. |
| `@CodeModeScope`, selection at agent or Action registration | Pass an explicit `CodeModeContext` to the factory or compose it with `withContext`. Start empty. Build a fresh view for the request. No inherited ceiling. |
| `withServices`, service views and method selectors | Use `withToolObject` or `withToolObjects` on the Tool. Supply a narrow receiver or a filtered `ToolObject`. There is no automatic class scan or direct method-reference overload in this preview. |
| `@CodeModeRead`, `@CodeModeWrite`, `@CodeModeParam` | `@CodeModeFunction` requires an explicit `readOnly` choice. Use `@CodeModeFunction.Param` for guidance. The conversational Tool refuses writes. Check each call allowance when migrating. It defaults to one. |
| `withTools` on the builder | `withTool` and `withTools` on the composite accept existing registered Tools. Passing a Tool to the prompt alone leaves it outside the program. |
| `createObject` and assessed `run` on the builder | Use ordinary `PromptRunner.createObject` for a conversational answer. For required execution the host must return evidence. `CodeModeOutcome` and `CodeModeAssessment` describe that evidence and assessment. The preview has no automatic bridge. |
| `transactional()` | The host owns transaction boundaries. Retain the original receiver and any existing proxy advice. |

A `CodeModeContext` groups candidates for the program. Its `tools` use Agent's `ToolSpec`. A contributor can supply registered Tools without Spring or reflection. An object contributor can supply a managed receiver. This design still requires a Tool or object adapter for other kinds of capability. An arbitrary description, a class on the classpath and a name in the prompt grant nothing.

An Agent Tool can have a string result, return an error or carry an artifact. Neither its input schema nor its name tells us whether the result has a usable program type or whether it can write. Reject an unsupported mapping before showing it to the model. Use the actual registered wrapper for calls. Ordinary `@LlmTool` discovery and program-only methods remain independent.

## Why keep a direct call?

The [customer investigation](query-and-services.md) uses SQL to rank customers and the results to choose between Spring services. One composite Tool can do that entire job. There is no need for separate Code Mode Tools for querying, support and pricing.

We compared the Action API with an ordinary application call and Agent's existing `TypedTool.typedCall`. The same local JavaScript and SQLite fixture returned the same three rows and rejected a one-cent mutation under the same assessment. Six service calls reached managed receivers in each run. Supplied source also worked without an authoring prompt.

In a second set of controls, the scripted model returned an empty report claiming success regardless of the Tool result. An Action that trusted the final answer accepted that claim even when the program had been rejected. An Action that used the recorded host decision withheld the rejected report. Both behaviors are possible with a Tool. The public API should make the choice apparent.

Keep the host decision when execution is mandatory. The existing Action can use a request-local artifact sink or call the application host directly. A conversation alone cannot guarantee a start, an authorized release or a correct final answer. The API preview removes the extra builder. An application that depended on its inherited scope must explicitly supply an equivalent policy.

## What would improve with Agent changes?

These are follow-ups for Agent as a whole. The first preview can use the existing Tool integration with a deliberately limited set of supported operations.

| Desired behavior | What we verified | Possible enhancement |
| --- | --- | --- |
| Describe arbitrary Tools to a program | `Tool.Definition` exposes input schema and application metadata. A host still has to know the result representation and whether an operation can write. | Give producers a standard way to describe output and effects. Preserve unknown as unknown across decorators. |
| Observe each child like a direct Tool | We ran the same Spring proxy and supplied guard directly and through a composite. Both ran once per route. The loop inspector saw only the composite on the nested route. | Offer composite Tools a request-bound way to invoke approved children under the same configured Agent policies. Keep the children off the direct prompt list. |
| Retain a checked value through display formatting | The inner artifact sink received 6,300. The scripted model answered 999. Without decoration the inspector saw an artifact or error. Default decoration made both text. | Preserve structured outcomes for trusted consumers separately from text released to the model. Require a decision tied to this request before publishing. |
| Recheck release after a change in permission | A completed text result replayed on a later attempt without entering the Tool. Calling the uncached control after the change refused. An artifact result executed twice across two attempts. | Support a per-Tool veto or recheck on replay. Keep a host start limit across aliases, concurrent attempts and retries. |

The new checks used the packaged Agent API, a scripted sender, a forwarding test Tool, real Spring proxy advice and a separate fixture for Agent’s retry guard. They exercise the framework boundaries. They do not exercise a generated program, a remote sandbox, Spring Security or transaction propagation. See the [PR description](https://github.com/embabel/embabel-agent/pull/2398) for source links.

## What happens when the prompt has two Code Mode Tools?

Each Tool retains its own view. In an ordinary prompt nothing automatically combines those views. For a managed job, let integrations contribute to one approved view before authoring. Reject an incompatible combination. Separate jobs are appropriate for different trust boundaries, runtime requirements or a deliberate review step.

In a restocking example the service reported three units. Pricing needed the quantity to buy, seven. Both successful routes made the same two service calls and returned 6,300 cents.

| Route | Last Tool returns directly | Model writes a final response |
| --- | ---: | ---: |
| One program can use both services | 1 turn | 2 turns |
| Inventory and pricing are separate and the model carries the quantity | 2 turns | 3 turns |

These are scripted sender counts. Overlapping views allowed either plan. One Tool used twice also allowed a split. Independent calls fit in one response. Returning directly from both Tools stopped at seven units without a price. A promise of one program must be enforced across the request. It cannot be inferred from how many Tools were registered.

## What the contract must preserve

| Finding | Consequence |
| --- | --- |
| [An operation may be eligible for direct calls, program calls or both](api-review.md). | Preserve explicit opt-in. Combine approved Tools and business methods using their registered identities. Never grant access just because an object exists in a container. |
| The older prototype supported [Spring discovery](../services/examples/environment/ServiceScanTest.kt). | The revised contract starts empty. A host can use an approved catalog, but must enforce its own maximum scope across contributions. Adding an empty context cannot clear an earlier selection. |
| A Tool description may omit its result type. Tool replies can also signal errors or produce artifacts. | Require a usable mapping before exposing a typed operation. Preserve the original guards and distinguish host outcomes before formatting for the model. |
| Two programs in one request each consumed a one-call allowance on the same method. | Define per-program and request-wide limits separately. Include aliases, retries and multiple Tools in request accounting. |
| A model retry reused a previous result when arguments matched. A space inside the script led to two synthetic Tool body executions. | Count starts across attempts. Recheck current permission at release. A retry after a possible write needs independent reconciliation. |
| The checked SQL report could still return a real offer for a customer who needed support. | Verify business invariants the application actually knows. Expose unverified analysis as such. A type and a genuine reply alone establish very little about the route chosen. |
| [Spring authorization](method-security.md) can refuse a call before invocation or withhold a reply after a write. [Worker loss](../services/transactions.md) can leave different committed rows under different transaction policies. | Retain managed receiver behavior. Make the host responsible for caller context and multi-call transactions. Separate authoring from transactional execution. Treat uncertain effects conservatively. |

## What to keep out of the first release

Start with explicitly enabled reads. The application chooses the required isolation. A checked JVM interpreter is a candidate for limited workloads. A request requiring a separate worker must fail when that worker is unavailable. Treat language checks, execution controls and result assessment as separate responsibilities.

Keep compiler integrations, transport choices, session sharing, file staging, artifact delivery and program persistence independently testable. A saved program conveys no permission to reuse a session, cached data or earlier grants. Defer new planner behavior, generated clients and writes until a real consumer and recovery evidence justify them.

## Evidence and remaining work

The earlier prototype review used 82 controlled cases across call counts, retries, report assessment and entry points. It ran with scripted model responses and local test fixtures on an integrated build. The ordinary Action paths had an explicitly bounded service set. These results do not establish parity with inherited scopes, remote operation or production security. The fixtures for this follow-up are separate from this snapshot.

The [matched model study](four-way-pilot.md) found an advantage on dependent SQL work. Other workloads and output costs changed the result. The [optional-use study](language-comparison.md) also found small reports where ordinary tools answered every question without a program. Measure correctness, disclosure, repairs, actual model usage, latency and cost per correct result against a good conventional or batch implementation.

**Next experiment.** Exercise one query, a decorated Agent Tool and a managed Spring method in one program. Compare conversational, required and supplied execution with a permission change between calls. Check the caller, invocation count, data released and final decision before stabilizing the contracts.
