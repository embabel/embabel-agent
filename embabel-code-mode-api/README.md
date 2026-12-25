# Code Mode and sandbox APIs

Code Mode lets a model write a program that calls operations selected by the application.
For example, a program can rank customers by refund amount and look up the account
tier of just the three customers at the top of the list.

> **Experimental API preview.** This branch defines contracts. It includes no execution
> provider, default language, Spring Boot auto-configuration or sandbox. You can compile
> the examples against the branch. Running a program requires a compatible provider.

| I want to… | Entry point | Module |
| --- | --- | --- |
| Let the model choose when to use a program | [CodeModeTool](../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/tool/codemode/CodeModeTool.kt) on a `PromptRunner` | `embabel-agent-api` |
| Run source my application already has | [ProgramHost.run](src/main/kotlin/com/embabel/codemode/sandbox/ProgramHost.kt) | `embabel-code-mode-api` |
| Support a language or execution environment | [Provider contracts](provider-contracts.md) | `embabel-code-mode-api` |

The standalone module has no Agent or Spring dependency. It targets Java 21.
The preview [skips Maven deployment](pom.xml). Build from the repository root with
`mvn -pl embabel-code-mode-api,embabel-agent-api -am package`.

## Choose what the program can call

Consider this request.

> Across the East and West regions, which three customers received the most refunds
> on paid orders? Include their account tiers and summarize the refund policy.

The application has a report service, a customer lookup Tool and a policy search Tool.
The program needs the first two. The model can use the third directly to explain the policy.
One program can compare both regions before making any customer lookups.

The following examples are alternative ways to expose the same service method.
Both assume the application supplies a [CodeModeToolFactory](../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/codemode/CodeModeToolFactory.kt)
and the original service instance, including any Spring proxy.

### Register a typed function

Use this form when the service belongs to another library or you prefer explicit
configuration. `RefundQuery` has one string property, `region`. `RefundTotals` holds
the totals in cents by customer. The lambda calls the existing method.

Create the Tool once in application configuration. Before calling `factory.create()`,
supply that same `refunds` instance and `customerLookup` to the application's
read-only policy behind the factory. For instance, after verifying both operations
are reads, the host can recognize them with `candidate === refunds || candidate === customerLookup`
in Kotlin or `candidate == refunds || candidate == customerLookup` in Java.
Use the guarded instance for this check when a Tool has a wrapper. The examples
assume that wiring. The factory still has to check the current caller's permission.

The compiler checks the call to `reports.refunds`. An Agent `Tool.Definition`
describes the inputs and has no standard field for the result type. Before
registration, tell the host that `RefundTotals.centsByCustomer` maps customer
identifiers to integer amounts in cents. Supply the result type for
`customerLookup` as well. Each host defines how to register this information.
Refuse an operation if its result type is unknown.

**Java** · Import `java.util.List`.

```java
Tool refunds = Tool.fromFunction(
    "refunds", "Paid-order refunds by customer, in cents",
    RefundQuery.class, RefundTotals.class,
    query -> reports.refunds(query.region()));

CodeModeTool code = CodeModeTool.of(factory, List.of(refunds), 2)
    .withTool(customerLookup, 3);
```

**Kotlin** · Import `com.embabel.agent.api.tool.fromFunction`.

```kotlin
val refunds = Tool.fromFunction<RefundQuery, RefundTotals>(
    "refunds", "Paid-order refunds by customer, in cents"
) { query -> reports.refunds(query.region) }

val code = CodeModeTool.of(factory, innerTools = listOf(refunds), maxCallsPerTool = 2)
    .withTool(customerLookup, maxCalls = 3)
```

`CodeModeTool.of` asks your factory to consider the Tools you pass, so the host still
decides what the program may use. The two-argument form, `of(factory, innerTools)`,
allows one call per Tool.

The names `of` and `withTools` follow `UnfoldingTool`. Calling the Code Mode Tool
keeps `refunds` and `customerLookup` inside the program. To offer either one for
direct model calls as well, register it separately with `PromptRunner`.

`CodeModeTool` is also a `NestedTool`, with an `innerTools` property for inspection.
It is empty by default. The program can use `refunds` and `customerLookup`, if allowed,
even when the property lists neither. A Tool listed there must be safe to inspect and
call on its own, without an `AgentProcess`, and the host must explicitly permit that.
The list must be fixed, immutable and guarded. Tools that work only within a program
or request stay off it. The property does not set or describe what a program may use.

The name `refunds` identifies the operation in the program. The compiler resolves
the method call. If you already have a guarded Tool, pass that instance to
`withTool` so the call goes through its guards.

### Register an annotated object

When you own the service, you can put the description and limit on the method.
Use the following registration **instead of** registering the typed function above.

**Java**

```java
@CodeModeFunction(description = "Paid-order refunds by customer, in cents",
        readOnly = true, maxCalls = 2)
public RefundTotals refunds(
        @CodeModeFunction.Param(name = "region", description = "Sales region") String region) {
    return ledger.refunds(region);
}
```

```java
CodeModeTool code = factory.create()
    .withToolObject(reports)
    .withTool(customerLookup, 3);
```

**Kotlin**

```kotlin
@CodeModeFunction(
    description = "Paid-order refunds by customer, in cents",
    readOnly = true,
    maxCalls = 2,
)
fun refunds(
    @CodeModeFunction.Param("Sales region") region: String,
): RefundTotals = ledger.refunds(region)
```

```kotlin
val code = factory.create()
    .withToolObject(reports)
    .withTool(customerLookup, maxCalls = 3)
```

The annotation applies only to an explicitly supplied object. It can describe
individual parameters and the return value. In the typed form, the input class
supplies the parameter names and types. Put any additional guidance in the Tool
description. In both cases the host must verify the operation is read-only.

## Offer the Tool to the model

Use the `code` value from either registration in your Action.

**Java**

```java
return context.promptRunner()
    .withTool(code)
    .withTool(policySearch)
    .createObject(request.getContent(), Report.class);
```

**Kotlin** · Import `com.embabel.agent.api.common.createObject`.

```kotlin
return context.promptRunner()
    .withTool(code)
    .withTool(policySearch)
    .createObject<Report>(request.content)
```

| Operation | The model can call it directly | The program can call it |
| --- | --- | --- |
| Code Mode | Yes | No |
| `refunds` | No | Up to twice |
| `customerLookup` | No | Up to three times |
| `policySearch` | Yes | No |

These are upper bounds for one program. Aliases share the lowest applicable limit.
The host can impose stricter limits.
A second program can start a new per-program allowance. If the application needs
a limit for the entire request, the host must enforce it across starts and retries.

Agent may reuse successful text on retry without invoking the Tool. If access can
change, require a permission check outside the replay cache or omit the operation.

## Decide which result to trust

`createObject<Report>` converts the model's answer to a `Report`. The model can
skip the Tool, call it repeatedly or change a number when writing its response.
For an exploratory report, that may be acceptable. For an amount used to issue a
refund, require a checked result from the host and keep the payment decision in
application code.

- [Agent reference](../embabel-agent-docs/src/main/asciidoc/reference/tools/code-mode.adoc) covers scope, call limits, result assessment and failure handling.
- [Standalone execution and provider contracts](provider-contracts.md) covers supplied programs, source checks, callbacks, cancellation and lost replies.
- [Design decision](../docs/decisions/0001-code-mode-tool.md) explains why Code Mode uses the existing Tool integration and which guarantees need additional work.
