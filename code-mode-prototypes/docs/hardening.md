# The host checks each service call and decides whether to accept the result

The host owns permission to run, call a service, send data back to the worker and accept a result. Keep the grant and the identity that issued it on the host. Each decision can change while a program runs.

The [qualification record](qualification.md) covers disconnects during application grants, read-only Spring callers, Java assessment failures, typed value conversion and Action retry behavior.

## Application API

The native [`OperationContext.codeMode()`](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/common/OperationContext.kt) uses the current platform's `CodeModeProvider`. Spring resolves the provider on each call. Register the [`ProgrammingEnvironment`](../services/main/api/ProgrammingEnvironment.kt) below as a bean to supply the example implementation. Without a provider, the framework cannot author or run a program. Ambiguous providers fail lookup.

An agent's `@CodeModeScope` sets a default and an upper bound. An Action declaration may narrow it or stand alone. The framework records the effective selection on the registered Action. The example provider applies it to the current caller's catalog before describing or linking any services. Missing operations fail before authoring. An undeclared Action needs an explicit selection unless the application enabled the [scanned read catalog](api-review.md#spring-service-discovery). Test [scope enforcement](../services/examples/environment/DeclaredScopeTest.kt) separately from [Spring method authorization](method-security.md). Each provider implementation is responsible for honoring the selection.

Configure a [SandboxPolicy](../sandbox/main/api/SandboxPolicy.kt) when constructing the sandbox. The examples assume an application-owned `grant` for one request. A singleton must resolve the current grant correctly every time. Use caller dispatch for thread-bound identity or capture an explicit request-scoped authority.

```kotlin
val policy = SandboxPolicy(maxSourceBytes = 32_768, maxValueBytes = 16_384, maxCalls = 12) {
    boundary -> grant.isCurrent() && grant.permits(boundary)
}
val runtime = SpringServiceSandbox(provider, transactionManager, policy)
val environment = ProgrammingEnvironment(runtime) { context ->
    approvedCatalogFor(context)
}
```

Java can use the same policy for a standalone program.

```java
var policy = new SandboxPolicy(32_768, 16_384, 12,
        boundary -> grant.isCurrent() && grant.permits(boundary));
var sandbox = new Sandbox(provider, null, CallbackThread.CALLER, policy);
var outcome = sandbox.run(contract, program, input);
```

The default predicate allows all phases. The default limits are 256 KiB per UTF-8 source or value and 64 callbacks across all operations. The sandbox checks draft and linked source separately, plus projected input, JSON arguments, successful reply envelopes and candidate output. These checks occur on materialized values. Providers still need independent framing, allocation, computation and lifecycle limits. Individual methods keep their own call budgets.

| Check | When it runs | Failure behavior |
| --- | --- | --- |
| `AUTHOR` | Before the fluent generation path or the sandbox's `generateAndRun` asks for a draft | Refuse before a model call. Direct `ServicePrograms.write` has no sandbox and needs separate authoring policy. |
| `START` | Before binding input and again after projection and linking, including retained source | Refuse before launching a worker. |
| `CALL` | Before invoking a registered host operation within its budget | Reject the request and close callback access. |
| `RELEASE` | After a host operation produces a value, before returning the serialized reply | Suppress the reply and reject a normal guest result. Effects can remain. |
| `ACCEPT` | After successful assessment, before returning a supported value | Reject the candidate, including partial values. |

Checks must tolerate repetition. A throwing predicate fails closed. Use the service catalog and argument-specific predicates to authorize individual operations. The stage check receives only the boundary. It cannot identify a particular operation or principal on its own. Keep policy checks and input projection free of side effects.

## Retry conditions

A denied guest request does not establish whether a write occurred. Consult the [receipt](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/codemode/CodeModeOutcome.kt) and reconcile with the business service. Both service calls below return a denied guest reply.

| Observation | `isWrite` | `writeMayHaveRun` |
| --- | --- | --- |
| The host blocked delivery to a registered write method | true | false |
| The method ran and the grant changed before the reply | true | true |
| The worker stopped during a dispatched write | true | true |
| A read completed | false | false |

A custom scope can return `Reply.NotDispatched` only when it knows the receiver was never invoked. A generic `Reply.Denied` on a write stays conservative. The outcome aggregates this evidence across the attempt. It cannot discover side effects behind a method wrongly declared as a read. It cannot certify a commit, prove rollback or deduplicate across attempts. Use a stable business key and an independent record of committed effects.

Both Spring wrappers refuse a write-capable environment in a read-only caller. The fluent path
checks before generating a draft. The execution path checks again for supplied or retained programs.
Read-only invocations still work. Standalone `ServicePrograms.write` only authors a program. It has no
configured transaction manager or provider to consult.

A Spring transaction includes synchronous participating operations and assessment. A pre-launch refusal does not mark an existing transaction for rollback. Revocation during assessment or a thrown assessment rolls back enlisted writes. The exception case returns a failed outcome with receipts. A runtime exception during transaction completion after an observed attempt produces `INDETERMINATE` and retains its receipts. The tests inject an exception before commit and another after commit. Zero rows survive the first case and one survives the second. The caller remains responsible for any outer transaction it owns. Control the time spent holding connections and locks.

## Provider contract

A provider must start promptly, issue synchronous calls one at a time and stop using the port before reporting completion. The host closes the port at termination. A retained port cannot invoke a service during cleanup. A failed or denied call prevents further dispatch. The host rejects a nominal success with overlapping calls. An unfinished host operation can leave an `IN_FLIGHT` receipt even if the worker reports success.

Both modes wait for the provider's result on a virtual thread. With `PROVIDER`, start runs synchronously on the invoking thread so a host decorator can capture a scoped identity. Start must return promptly. It can block the caller if the provider does not cooperate. A callback can still be running when the caller returns. With `CALLER`, start runs on the transport thread. An already-started application method can outlast the worker deadline and the caller waits for it. The host requests a stop on timeout or cancellation and allows 250 ms for transport cleanup after termination. Providers must make stop and close thread-safe. A returned result cannot prove that a remote process actually stopped.

The remote example expects one matching startup message, strictly typed frames, sequential callbacks, the exact reported callback count and EOF after success. It rejects duplicate JSON fields, trailing data and bad framing. It still trusts the Docker host, worker and image. The local child JVM runs with the launching user's OS authority. Use synthetic inputs. The tests establish application behavior within these fixtures.

## Reproduce

From [the prototype module](../README.md#build-and-run), run `mvn test`. The same tests can exercise an independent Docker machine using the [remote setup](../services/remote.md#reproduce-on-another-machine). Check the skip count.

```sh
mvn -Dtest=SandboxPolicyTest,CallerDispatchLifecycleTest,ServiceEvidenceTest,RemoteFramesTest test
mvn -Dtest=SandboxParityTest,ServicePolicyParityTest,TransactionPolicyTest,RemoteProviderTest test
```

The [standalone tests](../services/examples/remote/SandboxParityTest.kt) cover incorrect argument types, withheld evidence, denied calls, exhausted budgets, invalid results and changed access on reuse. The [service tests](../services/examples/remote/ServicePolicyParityTest.kt) compare denial before dispatch with revocation after a real effect. The [transaction controls](../services/examples/aop/TransactionPolicyTest.kt) inspect actual JDBC state. None requires a live model.

## Compatibility for prototype adopters

Remove the previous delegation clause and per-agent environment constructor argument when adopting the [native API](api-review.md). Register a provider on the platform, migrate the scope as described below and call `context.codeMode()`. Java callers pass the result class. The native `run` assessment receives the candidate and released calls. Import `Assessment`, `ServiceCall`, `Status`, `Receipt`, `Disposition` and `DenialPhase` from `com.embabel.agent.api.codemode`. Recompile against the matching framework build.

Update exhaustive matches for `Reply.NotDispatched`, `Reply.AuthorizationDenied`, `Status.AUTHORIZATION_DENIED` and `Disposition.IN_FLIGHT`. Older traces can show a late reply as released. The current host records a reply withheld by the deadline as `WITHHELD`.

### Migrating service selections

The experimental API has changed. Recompile the API and provider together.
Use the annotations in `com.embabel.agent.api.annotation`. The old script service, read and
parameter annotations are now `@CodeModeService`, `@CodeModeRead` and `@CodeModeParam`.
For a fixed alias, pass `name` explicitly. Descriptions are the first positional argument.

A class in `@CodeModeScope` selects all currently approved methods on that declaring type.
Replacing a single method name with the entire class can therefore widen an Action. For a
single operation, use an interface declaring just that operation or narrow the call with
`withOperations(InventoryService::available)`. Keep the same injected proxy when calling
`withServices`. Java can use `withViews(InventoryLookup.class)` for a dedicated interface.
A Kotlin write grant now takes an unbound method reference. A Java grant takes a registered
view with exactly one eligible write. No scan supplies write grants.

Only enable [application-wide read discovery](api-review.md#spring-service-discovery) when every
unscoped Action should see the descriptions of every annotated read. Spring authorization still
runs on the callback. It cannot retract descriptions already sent to the author.
