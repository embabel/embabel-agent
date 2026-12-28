# Code Mode and sandbox APIs

An Action can offer a model one Tool that accepts a program. The program calls the service methods and Agent Tools your application selects, and can return only the rows the model needs.

> **Draft API and SPI.** These modules define contracts. They ship the `CodeModeToolFactory` interface with no implementation, and no language, sandbox provider or Spring Boot auto-configuration. The examples compile. Running a program requires a host and provider that you supply.

| Task | Entry point | Module |
| --- | --- | --- |
| Offer a program Tool to a model | [CodeModeTool](../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/tool/codemode/CodeModeTool.kt) | `embabel-agent-api` |
| Run source your application already has | [ProgramHost.run](src/main/kotlin/com/embabel/codemode/sandbox/ProgramHost.kt) | `embabel-code-mode-api` |
| Implement a language or sandbox | [Provider contracts](provider-contracts.md) | `embabel-code-mode-api` |

`embabel-code-mode-api` targets Java 21 and has no Agent or Spring dependency. It [skips Maven deployment](pom.xml), so build from the repository root.

```text
mvn -pl embabel-code-mode-api,embabel-agent-api -am package
```

## Refund report

> Across the East and West regions, which three customers received the most refunds on paid orders? Include their account tiers and summarize the refund policy.

The program fetches refunds for both regions, ranks customers on the combined totals and looks up tiers for the top three. The model searches the refund policy directly.

- A request-bound [CodeModeToolFactory](../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/codemode/CodeModeToolFactory.kt) from your host.
- `reports.refunds(region)`, a `customerLookup` Tool and a `policySearch` Tool.
- `RefundQuery(region)`, `RefundTotals(centsByCustomer)` and your `Report` type.

## Host setup

The factory starts with no host operations. Before you register anything, give its policy these facts.

| Check | Required from your host |
| --- | --- |
| Effect | Independently verify that each operation is read-only. `readOnly = true` is a declaration to check. |
| Identity | Recognize the approved Tool instances. Use the guarded instance if one exists. A matching name proves nothing. Identity alone, even of a guarded instance, does not authorize the caller. |
| Result type | Record that `centsByCustomer` maps customer identifiers to integer cents. Specify that `customerLookup` returns a tier string. A Tool definition has no standard output schema. |
| Permission | Check the current caller before invocation and again before releasing the result. |

For the typed form, approve the two instances with `candidate === tool || candidate === customerLookup` in Kotlin or `candidate == tool || candidate == customerLookup` in Java. Refuse any operation whose effect or result type is unknown.

## Report registration

Choose one of the two forms. Both limit `refunds` to two calls per program.

### Existing method

Adapt the method with a typed Tool. Kotlin imports `com.embabel.agent.api.tool.fromFunction`. Java imports `java.util.List`.

```kotlin
val tool = Tool.fromFunction<RefundQuery, RefundTotals>(
    "refunds", "Paid-order refunds by customer, in cents",
) { query -> reports.refunds(query.region) }
val codeMode = CodeModeTool.of(factory, innerTools = listOf(tool), maxCallsPerTool = 2)
```

```java
Tool tool = Tool.fromFunction(
    "refunds", "Paid-order refunds by customer, in cents",
    RefundQuery.class, RefundTotals.class,
    query -> reports.refunds(query.region())
);
CodeModeTool codeMode = CodeModeTool.of(factory, List.of(tool), 2);
```

`CodeModeTool.of` submits candidates to the factory through its `innerTools` argument. The host decides which to admit. `of(factory, innerTools)` allows one call per Tool.

The `innerTools` property on the returned `CodeModeTool` is separate from that argument. It is empty by default and lists only guarded Tools that are safe to inspect and call on their own.

### Annotated method

Put `@CodeModeFunction` on a method of an application object. Here `AnnotatedReports` delegates to `reports`.

```kotlin
@CodeModeFunction(description = "Paid-order refunds by customer, in cents", readOnly = true, maxCalls = 2)
fun refunds(
    @CodeModeFunction.Param(description = "Sales region", name = "region") region: String,
): RefundTotals = reports.refunds(region)
```

```java
@CodeModeFunction(description = "Paid-order refunds by customer, in cents", readOnly = true, maxCalls = 2)
public RefundTotals refunds(
        @CodeModeFunction.Param(description = "Sales region", name = "region") String region) {
    return reports.refunds(region);
}
```

Then pass the object to the factory's Tool. Pass the injected instance if calls must go through its proxy.

```kotlin
val codeMode = factory.create().withToolObject(annotatedReports)
```

```java
CodeModeTool codeMode = factory.create().withToolObject(annotatedReports);
```

`@LlmTool` alone does not make a method qualify. Use `resultDescription` on the annotation to explain what the returned value means. For a typed Tool, put that guidance in the Tool description.

## Prompt

Add the customer lookup to the program and offer policy search to the model. `codeMode` holds the report registration from either form. `withTool` returns a new view and leaves `codeMode` without the lookup, so pass `ranking` to the prompt. In Kotlin, import `com.embabel.agent.api.common.createObject`.

```kotlin
val ranking = codeMode.withTool(customerLookup, maxCalls = 3)
return context.promptRunner()
    .withTool(ranking)
    .withTool(policySearch)
    .createObject<Report>(request.content)
```

```java
CodeModeTool ranking = codeMode.withTool(customerLookup, 3);
return context.promptRunner()
    .withTool(ranking)
    .withTool(policySearch)
    .createObject(request.getContent(), Report.class);
```

This table assumes the Action has no inherited tool groups.

| Operation | Model calls it | Program calls it |
| --- | --- | --- |
| Code Mode | Yes | No |
| `refunds` | No | Up to 2 times |
| `customerLookup` | No | Up to 3 times |
| `policySearch` | Yes | No |

### Inherited tool groups

An Action's prompt runner keeps its tool groups when you add Code Mode. If a group exposes `customerLookup`, the model can call it directly from the first turn, even though the program also has a `customerLookup`. The program uses the instance you supplied. Its three-call limit applies only inside that program.

For program-only access, use an Action without the lookup group and omit the direct registration. If both paths are intentional, enforce any shared budget across both.

## Common failures

| Symptom or risk | Cause and fix |
| --- | --- |
| Nothing executes | The draft ships no runtime. Supply a factory and a compatible provider. |
| An operation is missing from the program | Keep the view returned by `withTool`. Check that the host knows its effect and result type and permits this caller. |
| `IllegalArgumentException` | A call limit is zero or negative. |
| The model calls the report more often than expected | The limit is per program. The model can submit several programs. Enforce request-wide budgets in the host. |
| A revoked caller still receives text | Agent can replay successful text on retry without calling the Tool. No pre-replay check exists. Check access outside the cache or omit the operation. |
| The `Report` has wrong figures | The model can skip the Tool or change a figure. For decisions, require a checked [host outcome](../embabel-agent-docs/src/main/asciidoc/reference/tools/code-mode.adoc). |

## Supplied programs

If your application already has source, call `ProgramHost.run` without an Agent or model. The host binds the allowed operations, input type and result policy. See [standalone execution](provider-contracts.md).

## Reference

- [Code Mode reference](../embabel-agent-docs/src/main/asciidoc/reference/tools/code-mode.adoc) specifies selection, limits, inspection and result checks.
- [Provider contracts](provider-contracts.md) specifies source checks, callbacks, cancellation and lost replies.
- [Design decision](../docs/decisions/0001-code-mode-tool.md) records the choice of the existing Tool integration and the open guarantees.
