# Code Mode API review

These experimental declarations are for API review. This preview has no execution
provider. Calling `OperationContext.codeMode()` throws `UnsupportedOperationException`.

## Agent callers

The [Agent API](../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/codemode/CodeMode.kt)
distinguishes selecting operations from choosing who controls execution.

| Call | Intent |
| --- | --- |
| `withServices(...)` and `withTools(...)` | Select approved operations available to a program. |
| `withoutOperations()` | Request a calculation with no host calls. |
| `tool()` | Offer the selected environment to a conversation as one ordinary Agent Tool. The model can skip or repeat it. |
| `createObject(...)` | Request a typed read result directly. |
| `run(...)` | Apply application assessment and inspect the [host outcome](../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/codemode/CodeModeOutcome.kt). |

[Declared scope](../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/annotation/CodeModeScope.kt)
limits operations. Selecting a method never grants permission to invoke it.
Unsupported selections must fail explicitly. A typed value alone cannot establish business correctness.

## Standalone callers and providers

[ProgramHost](src/main/kotlin/com/embabel/codemode/sandbox/ProgramHost.kt)
accepts supplied source and input without requiring an authoring model.
The host defines the result or decision type. A program carries no grants.

[ServiceLanguage](src/main/kotlin/com/embabel/codemode/language/ServiceLanguage.kt)
describes a calling convention and the source checks performed.
[SandboxProvider](src/main/kotlin/com/embabel/codemode/sandbox/SandboxProvider.kt)
covers one admitted execution attempt. The host chooses the required controls.
[ValueEvaluator](src/main/kotlin/com/embabel/codemode/sandbox/ValueEvaluator.kt)
is limited to closed calculations without callbacks.

The standalone module has no Agent or Spring dependency.
