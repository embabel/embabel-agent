# Code Mode API review

This experimental preview contains contracts only. Applications supply a
[CodeModeToolFactory](../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/codemode/CodeModeToolFactory.kt).
There is no execution provider in this preview.

## One Tool, two places to add a capability

Suppose a program needs to query refunds and then look up the customers it found.
The model can also search the refund policy directly.

```kotlin
val code = factory.create()
    .withToolObject(reports)
    .withTool(customerLookup)

return context.promptRunner()
    .withTool(code)
    .withTool(policySearch)
    .createObject<Report>(request.content)
```

```java
CodeModeTool code = factory.create()
    .withToolObject(reports)
    .withTool(customerLookup);

return context.promptRunner()
    .withTool(code)
    .withTool(policySearch)
    .createObject(request.getContent(), Report.class);
```

The prompt offers two Tools. The program can use the selected report methods and
`customerLookup`. The model can call `policySearch` directly. To offer the same Tool
in both places, add it explicitly to both. No prompt or agent registration changes.

[CodeModeTool](../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/tool/codemode/CodeModeTool.kt)
follows the `withTool`, `withTools`, `withToolObject` and `withToolObjects` conventions. A
[CodeModeContext](../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/tool/codemode/CodeModeContext.kt)
groups contributions for `factory.create(context)` or `code.withContext(context)`.
Starting with `factory.create()` selects no host operations. Each addition returns
a new view subject to the same host policy. Compose related operations before
registering the Tool. Agent resolves duplicate Tool names to the first registration.

## Which methods can a program use?

```kotlin
@CodeModeFunction(description = "Available units for one SKU", readOnly = true, maxCalls = 8)
fun available(@CodeModeFunction.Param("Stock keeping unit") sku: String): Int
```

On a supplied object, only methods marked with
[CodeModeFunction](../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/annotation/CodeModeFunction.kt)
are candidates. Agent's ordinary `@LlmTool` discovery stays independent. For an
existing Tool, pass the registered instance to `withTool` so its guards stay in place.
The read-only Tool must refuse writes and unverified effects. A declaration alone
cannot enforce read-only behavior or grant the caller permission.

## When execution matters

The model can skip the Tool, call it more than once or change a result in its
answer. `PromptRunner.createObject` types that answer. An Action requiring evidence
must check a [host outcome](../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/codemode/CodeModeOutcome.kt)
before accepting a value. The preview supplies [assessment types](../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/codemode/CodeModeAssessment.kt).
It provides no automatic handoff from the Tool to the Action.

[ProgramHost](src/main/kotlin/com/embabel/codemode/sandbox/ProgramHost.kt)
accepts supplied source and input without an authoring model. The application
chooses the result type, which can carry the host decision. A program carries no grants.

[ServiceLanguage](src/main/kotlin/com/embabel/codemode/language/ServiceLanguage.kt)
describes a calling convention and source checks.
[SandboxProvider](src/main/kotlin/com/embabel/codemode/sandbox/SandboxProvider.kt)
covers one admitted execution attempt. The host chooses the required controls.
[ValueEvaluator](src/main/kotlin/com/embabel/codemode/sandbox/ValueEvaluator.kt)
is limited to closed calculations without callbacks.

The standalone module has no Agent or Spring dependency.
