# Code Mode in Embabel Agent

**Design review, 23 December 2026.** This is the working recommendation for the next API review. The other pages describe the prototype at the time of each experiment. The [public API and SPI preview](https://github.com/embabel/embabel-agent/blob/6feb0093954a01ef15f8a8a9935cb5948389006b/embabel-code-mode-api/README.md) contains declarations only. It does not run programs.

## Recommendation

Use one programming environment for the work a program can legitimately do together. Give a conversation one composite Tool by default. Let a registered Action require a program and take responsibility for the answer. Let an application run an existing program with fresh inputs and permissions, without asking a model for source.

The application controls which operations are available. The model can decide how to combine them. This is most useful when the question changes enough that the developer could not predict the sequence of calls.

| What the application needs | Who chooses the work | Who accepts the result |
| --- | --- | --- |
| A conversation that can use code | The model may call a composite Tool, use another allowed Tool or answer directly. | The host controls each release. The model can use the reply in its final answer. |
| A report that must come from a program | An existing Action requests a typed result or an assessed outcome. | The Action uses the host's decision and can withhold a report. |
| A supplied or approved calculation | The application supplies the source and inputs. | The host checks today's permissions and the program's compatibility. No authoring turn is needed. |

Offer the same underlying execution facility in all three cases. Keep existing prompts, tool loops and the planner unchanged for applications that do not opt in.

## How to read the API preview

The [Agent surface](https://github.com/embabel/embabel-agent/blob/6feb0093954a01ef15f8a8a9935cb5948389006b/embabel-agent-api/src/main/kotlin/com/embabel/agent/api/codemode/CodeMode.kt) separates what the program can call from how the caller uses the result.

| Declaration | Meaning |
| --- | --- |
| `withServices(...)`, `withTools(...)` | Select existing, approved operations for the same program. |
| `withoutOperations()` | Explicitly exclude all host operations, including defaults. |
| `tool()` | Offer the selected view as one optional conversational Tool. |
| `createObject(...)`, `run(...)` | Request a typed read or require an assessed host decision. |
| [`ProgramHost.run(...)`](https://github.com/embabel/embabel-agent/blob/6feb0093954a01ef15f8a8a9935cb5948389006b/embabel-code-mode-api/src/main/kotlin/com/embabel/codemode/sandbox/ProgramHost.kt) | Run supplied source with an application-defined input and result, independently of Agent. |

The preview keeps `transactional()` for compatibility and deprecates it in favor of host configuration. The new optional methods fail explicitly on providers that do not support them. These are review targets. The experiments below tested the underlying choices separately.

## Why keep a direct call?

The [customer investigation](query-and-services.md) uses SQL to rank customers and the results to choose between Spring services. One composite Tool can do that entire job. There is no need for separate Code Mode Tools for querying, support and pricing.

We compared the Action API with an ordinary application call and Agent's existing `TypedTool.typedCall`. The same local JavaScript and SQLite fixture returned the same three rows and rejected a one-cent mutation under the same assessment. Six service calls reached managed receivers in each run. Supplied source also worked without an authoring prompt.

In a second set of controls, the scripted model returned an empty report claiming success regardless of the Tool result. An Action that trusted the final answer accepted that claim even when the program had been rejected. An Action that used the recorded host decision withheld the rejected report. Both behaviors are possible with a Tool. The public API should make the choice apparent.

Keep the short `context.codeMode()` call experimental. The reason to retain it is automatic scope enforcement and simple Java and Kotlin use. Existing Agent APIs can express a direct call when the application supplies a bounded view itself. Before stabilizing a new builder, compare both paths with inherited scopes, ambiguous registrations and supervised Actions.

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
| The application can enable [Spring discovery](../services/examples/environment/ServiceScanTest.kt) once. | An agent or Action can set a maximum scope. An invocation can narrow it. An explicit empty scope stays empty. Adding a read to a scanned default can expand future unscoped uses. |
| A Tool description may omit its result type. Tool replies can also signal errors or produce artifacts. | Require a usable mapping before exposing a typed operation. Preserve the original guards and distinguish host outcomes before formatting for the model. |
| Two programs in one request each consumed a one-call allowance on the same method. | Define per-program and request-wide limits separately. Include aliases, retries and multiple Tools in request accounting. |
| A model retry reused a previous result when arguments matched. A space inside the script led to two synthetic Tool body executions. | Count starts across attempts. Recheck current permission at release. A retry after a possible write needs independent reconciliation. |
| The checked SQL report could still return a real offer for a customer who needed support. | Verify business invariants the application actually knows. Expose unverified analysis as such. A type and a genuine reply alone establish very little about the route chosen. |
| [Spring authorization](method-security.md) can refuse a call before invocation or withhold a reply after a write. [Worker loss](../services/transactions.md) can leave different committed rows under different transaction policies. | Retain managed receiver behavior. Make the host responsible for caller context and multi-call transactions. Separate authoring from transactional execution. Treat uncertain effects conservatively. |

## What to keep out of the first release

Start with explicitly enabled reads. The application chooses the required isolation. A checked JVM interpreter is a candidate for limited workloads. A request requiring a separate worker must fail when that worker is unavailable. Treat language checks, execution controls and result assessment as separate responsibilities.

Keep compiler integrations, transport choices, session sharing, file staging, artifact delivery and program persistence independently testable. A saved program conveys no permission to reuse a session, cached data or earlier grants. Defer new planner behavior, generated clients and writes until a real consumer and recovery evidence justify them.

## Evidence and remaining work

The follow-up review used 82 controlled cases across call counts, retries, report assessment and entry points. It ran with scripted model responses and local test fixtures on an integrated build. The ordinary Action paths had an explicitly bounded service set. These results do not establish parity with inherited scopes, remote operation or production security. The fixtures for this follow-up are separate from this snapshot.

The [matched model study](four-way-pilot.md) found an advantage on dependent SQL work. Other workloads and output costs changed the result. The [optional-use study](language-comparison.md) also found small reports where ordinary tools answered every question without a program. Measure correctness, disclosure, repairs, actual model usage, latency and cost per correct result against a good conventional or batch implementation.

**Next decision.** Exercise one query, a decorated Agent Tool and a managed Spring method in one program. Compare conversational, required and supplied execution with a permission change between calls. Check the caller, invocation count, data released and final decision before stabilizing the contracts.
