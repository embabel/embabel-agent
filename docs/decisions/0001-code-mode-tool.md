# Offer Code Mode through an Agent Tool

**Status** Proposed for design review.

## Context

An application already has a refund report and a customer lookup. A user asks for
a ranking across two regions and the account tiers of the three customers at the
top. The set of lookups depends on the ranking. A model could request both reports
and reason over the rows in its conversation. A program could do the same work
and return only the selected customers.

The second option is useful when the question varies and the host can restrict
both the operations and the data released. It introduces the cost of describing,
checking and executing a program. For a stable question a dedicated method may
be cheaper and easier to verify.

## Decision

Offer a [CodeModeTool](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/tool/codemode/CodeModeTool.kt)
through the existing `PromptRunner.withTool` API. Compose the operations that
belong in one program before registering the Tool. An ordinary Tool added to the
prompt remains available for direct model calls.

The application supplies a factory and selects operations for the request.
An empty selection permits calculation without callbacks. A registered Tool
retains its guards. An object contributes explicitly marked methods through the
supplied receiver. Both paths have per-program limits. The host verifies
read-only behavior and applies the caller's permissions.

`CodeModeTool.of(factory, innerTools, maxCallsPerTool)` asks the request's factory to
consider the supplied Tools, so the host still decides what a program may use. The
`withTool`, `withTools`, `withToolObject`, `withToolObjects` and `withContext` methods
remain.

The names `of` and `withTools` follow [UnfoldingTool](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/tool/progressive/UnfoldingTool.kt).
Its [injection strategy](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/loop/UnfoldingToolInjectionStrategy.kt)
leaves the prompt's Tool list unchanged after a Code Mode call.

`CodeModeTool` is a [NestedTool](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/tool/progressive/NestedTool.kt). Its `innerTools` property is for inspection and is
empty by default. A refund program may be allowed to use the report and
`customerLookup` while the property lists neither. A Tool listed there must be safe to
inspect and call on its own, without an `AgentProcess`, and the host must explicitly
permit that. The list must be fixed, immutable and guarded. Tools that work only within
a program or request stay off it. The property does not set or describe what a program
may use.

Keep [supplied programs and sandbox contracts](../../embabel-code-mode-api/provider-contracts.md)
independent of Agent. The application can require execution of known source
without offering a Tool to a model.

## Use cases

| Need | Application choice |
| --- | --- |
| Let a model decide how to combine approved operations | Offer one composite Tool for the compatible operations. |
| Let a model invoke another operation directly | Add that Tool to the prompt. Include it in the composite separately if both uses are intended. |
| Require a result backed by a particular execution | Check a host decision bound to the request. A typed prompt response is insufficient. |
| Run saved source for a different caller | Supply it to a host that rechecks permissions and contract compatibility. |

## Alternatives rejected

- **A Code Mode builder on every operation context.** The existing Tool registration
  path covers optional execution. A dedicated builder would make program selection
  and scope discovery part of every Action's context.
- **Inherit the prompt's Tools or scan every service.** Direct use and use inside
  a program can have different disclosure and authorization requirements.
  Explicit selection keeps those decisions visible to the application.
- **One Code Mode Tool per service by default.** If a lookup depends on a ranking
  produced in a different environment, the model may have to carry the intermediate
  result across turns. Separate Tools remain useful across incompatible trust
  boundaries or when a person must review the intermediate result.

## Consequences

The model may skip the Tool or call it repeatedly. Registering one composite
guarantees neither one program nor one model call. A required execution needs a
host decision, and a request-wide limit needs accounting across aliases and retries.

The following Agent capabilities would change what a provider can promise.
They are open design questions, outside this preview.

| Current boundary | Potential Agent enhancement |
| --- | --- |
| [Tool definitions](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/tool/Tool.kt) describe inputs. A provider still has to establish a usable output type and permitted effects. | Optional output and effect descriptors preserved by decorators. Treat missing information as unknown. |
| [Loop inspection](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/loop/support/ToolExecutionSupport.kt) observes the composite. Calling a child directly preserves its own wrappers but does not schedule or inspect it independently. | Let composite Tools invoke approved children through request-bound Agent dispatch without publishing the children to the model. |
| [Output transformation](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/support/ToolDecorators.kt) can turn an error or artifact into text. | Keep the result type available to trusted consumers while formatting only the content the model may see. |
| [Retry handling](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/support/CompletedToolCalls.kt) can reuse a successful text reply before the Tool checks current permission again. | Allow a Tool to decline reuse or have the host recheck permission before releasing a cached reply. |

In the meantime, a provider must refuse a capability when it cannot preserve
the required checks. An application requiring evidence can retain it on the
host before formatting the result for the model.
