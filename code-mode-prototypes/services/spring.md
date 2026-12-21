# The callback thread determines which Spring transaction a service joins

Calling through a proxy and running on the caller’s thread are separate decisions. The tests vary the receiver and dispatch thread independently.

One model-written JavaScript program ran in 16 fresh Linux containers over Docker SSH.
Each worker asked the same Spring CGLIB proxy in the host JVM to apply a $10 renewal
discount. An Embabel Action authored the [program](flows/aop.js) once from the
[service descriptions](flows/aop.prompt.txt), before opening a transaction. The
[comparison](examples/aop/ProxyParityTest.kt) reused it through the standalone sandbox.
All cases used the same H2 database, cleared before each invocation.

Choose the dispatch policy when wiring the sandbox. Application code keeps using
`context.codeMode().withServices(...)`. The provider supplies any explicit write grants.

```kotlin
val sandbox = ServiceSandbox(provider)
```

```java
var sandbox = new ServiceSandbox(provider);
```

Service calls run on the waiting caller thread by default for all receiver types.
`ServiceSandbox(provider, CallbackThread.PROVIDER)` opts into provider dispatch.
Standalone `Sandbox` still defaults to provider dispatch.
[Method security and denied writes](../docs/method-security.md) covers the effect on callers and receipts.

With `CALLER`, the sandbox
[dispatcher](../sandbox/main/api/CallerDispatch.kt) runs the
transport on a helper virtual thread. A synchronous call posts the operation and JSON
arguments to a one-slot queue for this run. The thread inside `Sandbox.run` handles it
and returns the reply. This covers access checks, argument validation, grants, proxy
invocation and release checks. No Spring context, token, MDC map or JDBC holder travels
to the guest. The host service has the caller's ambient authority, so keep the method
selection and write grants narrow. Reuse of thread state also means a service can
change that state. A method should restore any temporary changes as it would on a direct call.

## Test results

[SecuredPricing](examples/aop/SecuredPricing.kt) combines `@CodeModeWrite`,
`@PreAuthorize("hasAuthority('renewal:apply')")` and `@Transactional` with an
outermost custom `@Around` aspect. The test checked proxy identity even for denials.
It compared the actual thread, security context, authentication token and Spring JDBC
resource by reference, checked the MDC tenant value, observed transaction completion
and queried committed rows. The virtual caller established its scopes before calling the service sandbox.

| Observation | Direct | Remote explicit provider | Remote with identity adapter | Remote Spring default, platform or virtual |
|---|---|---|---|---|
| Aspect ran on caller | Yes | No | No | Yes |
| Security at proxy | Original | Missing | Rebuilt token | Original |
| MDC tenant | tenant-blue | Missing | Missing | tenant-blue |
| Authorized caller, no outer transaction | $10 committed | Denied before SQL | $10 committed | $10 committed |
| Viewer | Denied | Untested | Denied | Denied |
| Exception after SQL insert | Rolled back | Untested | Rolled back | Rolled back |
| Caller rolls back after success | $0 remains | Untested | $10 remains | $0 remains |
| Caller tries to commit after service exception | Unexpected rollback | Untested | Caller marker commits | Unexpected rollback |

Earlier traces used `DEFAULT` for what is now explicit provider dispatch. [Remote trace](flows/aop_remote-live.txt) · [Local child JVM](flows/aop_local.txt) ·
[Test-only identity adapter](examples/aop/CallerIdentityProvider.kt)

The explicit provider callback saw no authentication. The adapter reconstructed a synthetic
identity for the duration of each call. It left the caller's transaction and MDC behind.
Both caller-thread variants joined the existing transaction under Spring's default
`REQUIRED` propagation. The test observed a separate caller marker and the discount
disappear together. A joined service exception marked the transaction rollback-only
even though the sandbox translated that exception to `FAILED`. Attempting to commit raised
`UnexpectedRollbackException`. The host aspect distinguished missing credentials,
insufficient authority and a method failure. The current host reports
`AUTHORIZATION_DENIED` for missing authentication or insufficient authority and
`FAILED` for the application exception.

## Where rollback stops

The [failure experiments](examples/aop/CallerEffectsTest.kt) used supplied JavaScript
with the same proxy. [Remote evidence](flows/effects_remote-js.txt) and
[local evidence](flows/effects_rhino-worker.txt) show the difference between the
program's outcome and the transaction's outcome.

- A JavaScript exception after the service returned produced `FAILED`. Spring still
  allowed commit. Ignoring the outcome committed the row. Explicitly marking the outer
  transaction rollback-only removed it.
- A simulated worker exit before receiving the reply yielded `INDETERMINATE`. The
  application marked its transaction rollback-only and the row disappeared.
- Without an outer transaction, the service paused for 5.4 seconds after inserting.
  The five-second worker deadline expired. The owner finished the call without
  interruption, recorded a receipt and observed one committed row before returning
  `TIMED_OUT`. The explicit provider path retains its earlier race.

The [Spring adapter](transactions.md#one-transaction-for-a-generated-program) leaves the caller’s rollback status unchanged on a preflight refusal. Once execution starts, it marks an unsuccessful run for rollback.
Here is the rollback decision in a manual transaction around a caller-thread sandbox.

```kotlin
val program = ServicePrograms(context).write(environment, task)
val outcome = transactions.execute { tx ->
    val result = sandbox.run(environment, program, input)
    if (result.status != Status.REFUSED && result.status != Status.ACCEPTED) tx.setRollbackOnly()
    result
}
```

This manual example only shows when to request rollback. The adapter also checks the transaction status and suppresses uncommittable values. Waiting holds the connection and may hold locks
through startup and round trips. Bound database operations separately. Run on a
blocking-capable thread. An indefinitely blocked method can still block the caller.
`ACCEPTED` precedes outer commit, and `RELEASED` records a host decision about a
reply. Neither proves delivery or durable commit. Independent transactions, external
effects, post-call revocation, idempotency, self-invocation and asynchronous handoffs
need separate treatment. The queue makes no exactly-once or isolation guarantee.

## Agent context and concurrency controls

- A [real Action with a scripted draft](examples/aop/CallerActionTest.kt) sampled
  `AgentProcess.get()` directly and through two ordered service calls. The
  [remote run](flows/process_remote-js.txt) and [local run](flows/process_rhino-worker.txt)
  saw the same process object both times in caller mode. Both explicit provider callbacks saw null.
  Only counts crossed the wire.
- The [JDK 25 preview control](../tools/StructuredCallerProbe.java) forked a
  `StructuredTaskScope` child. It inherited the scoped request ID. A direct call in
  the child lacked authentication, MDC and JDBC state. The owner serviced the queued
  request before joining, and both owner writes rolled back. This was a
  [local control](flows/structured-caller.txt). The normal runtime uses Java 21 APIs.
- A [local coroutine and Reactor control](examples/aop/ContextBoundaryTest.kt)
  observed the [uncommitted marker](flows/context-hops.txt) after suspension on the
  same virtual caller. A fresh virtual thread, `Dispatchers.Default` and Reactor
  `publishOn` saw zero rows and no imperative security context or MDC. The subscriber
  retained its explicitly supplied identity and tenant. Reactive transactions and
  automatic propagation hooks were outside the test.

## Run the comparison

From the prototype module with dependencies cached, run
`mvn -o -Dtest=ProxyParityTest,CallerDispatchTest,CallerActionTest,CallerEffectsTest,ContextBoundaryTest test`.
Set the [remote Docker settings](remote.md#reproduce-on-another-machine) to include remote tests.
Without `CODE_MODE_AOP_AUTHOR` the remote comparison uses supplied JavaScript. Set it to the
absolute path of a trusted author to generate a fresh program. Inspect
`target/live-aop/` and `target/flows/aop_remote-live.txt` for the prompt, source,
request count and host observations.

To reproduce the separate structured concurrency control, run the following on JDK 25
after the comparison. Preview features stay confined to this command.

```sh
CP=$(python3 - <<'PY'
from pathlib import Path
import xml.etree.ElementTree as ET
report = next(Path("target/surefire-reports").glob("TEST-*ProxyParityTest.xml"))
print(ET.parse(report).find(".//property[@name='java.class.path']").attrib["value"])
PY
)
java --enable-preview --source 25 -cp "$CP" tools/StructuredCallerProbe.java
```

[Calling services](README.md) · [Security and failure handling](../docs/hardening.md)
