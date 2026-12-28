# Offer Code Mode through an Agent Tool

**Status** Proposed for design review.

## Context

A user asks which three customers received the most refunds across two regions,
and what account tier each one has. The application already has a refund report
and a customer lookup. Which customers to look up depends on the ranking.

A model can request both reports and rank the rows in its conversation. A program
can rank them, look up three customers and return only those results. A program
helps when the question varies and the host can restrict both the operations and
the data released. It also has to be described, checked and executed. For a stable
question, a dedicated method may be cheaper and easier to verify.

## Decision

Offer a [CodeModeTool](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/tool/codemode/CodeModeTool.kt)
through the existing `PromptRunner.withTool` API. Add every operation that belongs
in one program before registering the Tool. An ordinary Tool added to the prompt
remains available for direct model calls.

[ActionContext.promptRunner()](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/common/ActionContext.kt)
also inherits the Action's tool groups. A group can make a lookup available
directly from the first turn, outside the program's call limit. The host binds
the program to the selected instance even when a group supplies the same name.
An Action that requires program-only access must omit that direct path before
the first model call. Changing the tool list after execution would be too late.

```mermaid
flowchart LR
    M[Model] -->|program| C[CodeModeTool]
    M -->|direct call| P[policySearch]
    C --> H[Host checks]
    H --> R[refunds]
    H --> L[customerLookup]
```

The host supplies a request-bound `CodeModeToolFactory`, and the application selects
the operations. An empty selection permits calculation without callbacks. A
registered Tool keeps its guards. An object contributes only its
`@CodeModeFunction` methods, and only when passed to `withToolObject` or a related
method. `@LlmTool` does not select a method for a program.

`CodeModeTool.of(factory, innerTools, maxCallsPerTool)` offers candidate Tools to
the factory. The `withTool`, `withTools`, `withToolObject`, `withToolObjects` and
`withContext` methods add to the selection.

A signature names an operation and its input types. It grants no access. Before
advertising an operation, the host verifies that it is read-only, establishes its
result type and sets its limit. The host checks the caller's permission at
invocation and again before releasing the result.

The names `of` and `withTools` follow [UnfoldingTool](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/tool/progressive/UnfoldingTool.kt).
The [injection strategy](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/loop/UnfoldingToolInjectionStrategy.kt)
leaves the prompt's Tool list unchanged after a Code Mode call.

`CodeModeTool.of` keeps the parameter name `innerTools` from `UnfoldingTool.of`.
Callers get the same construction vocabulary, including in Kotlin named calls.
The `NestedTool.innerTools` property must still not expose request-only capabilities.

`CodeModeTool` is a [NestedTool](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/tool/progressive/NestedTool.kt).
Its `innerTools` property lists only guarded Tools that the host has permitted to
be inspected and called on their own, without an `AgentProcess`. The list is fixed
and immutable, and empty by default. Tools that work only within a program or
request stay off it, so private references cannot escape. The property does not
set or describe what a program may use. A program may call `refunds` and
`customerLookup` while the property lists neither.

[Supplied programs and sandbox contracts](../../embabel-code-mode-api/provider-contracts.md)
are independent of Agent. An application can run known source without offering a
Tool to a model.

This is a draft API and SPI. It includes no production host or provider.

## Use cases

| Need | Application choice |
| --- | --- |
| Let a model decide how to combine approved operations | Offer one composite Tool for the compatible operations. |
| Let a model invoke another operation directly | Add that Tool to the prompt. Include it in the composite separately if both uses are intended. |
| Require a result backed by a particular execution | Check a host decision bound to the request. A typed prompt response is insufficient. |
| Run saved source for a different caller | Supply it to a host that rechecks permissions and contract compatibility. |

## Alternatives rejected

- **A Code Mode builder on every operation context.** Tool registration already
  covers optional execution. A dedicated builder would add program selection and
  scope discovery to every Action's context.
- **Inherit the prompt's Tools or scan every service.** Direct use and use inside
  a program can have different disclosure and authorization requirements.
  Explicit selection keeps those decisions visible to the application.
- **One Code Mode Tool per service by default.** When a lookup in one Tool depends
  on a ranking from another, the model has to carry the intermediate result across
  turns. Separate Tools remain useful across incompatible trust boundaries or when
  a person must review the intermediate result.

## Consequences

The model may skip the Tool or call it repeatedly. Registering one composite
guarantees neither one program nor one model call. A required execution needs a
host decision. A request-wide limit needs accounting across aliases and retries.

The following Agent capabilities would change what a provider can promise.
They are open design questions, outside this draft.

| Current behavior | Potential Agent enhancement |
| --- | --- |
| [Tool definitions](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/tool/Tool.kt) describe inputs. A provider still has to establish a usable output type and permitted effects. | Optional output and effect descriptors preserved by decorators. Treat missing information as unknown. |
| [Loop inspection](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/loop/support/ToolExecutionSupport.kt) observes the composite. Calling a child directly preserves its own wrappers but does not schedule or inspect it independently. | Let composite Tools invoke approved children through request-bound Agent dispatch without publishing the children to the model. |
| [Output transformation](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/support/ToolDecorators.kt) can turn an error or artifact into text. | Keep the result type available to trusted consumers while formatting only the content the model may see. |
| [Retry handling](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/support/CompletedToolCalls.kt) can reuse a successful text reply before the Tool checks current permission again. | Allow a Tool to decline reuse or have the host recheck permission before releasing a cached reply. |

Until then, a provider must refuse a capability when it cannot preserve the
required checks. An application that requires evidence can retain it on the host
before formatting the result for the model.
