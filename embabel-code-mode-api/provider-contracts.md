# A host runs supplied source without an Agent

Use [ProgramHost](src/main/kotlin/com/embabel/codemode/sandbox/ProgramHost.kt) when your
application already has a program's source. The host binds the allowed operations, input
type and result policy. No Agent, model call or Spring context is required.

This is a draft API and SPI. Your application supplies the implementations and defines
the meaning of language IDs, contract IDs and profile names.

## Standalone execution

This method runs a stored regional report against an application-supplied host.

**Java**

```java
Report runReport(ProgramHost<String, Report> host, String languageId,
                 String contractId, String source, String region) {
    var program = new ProgramSource(languageId, contractId, source);
    return host.run(program, region);
}
```

**Kotlin**

```kotlin
fun runReport(
    host: ProgramHost<String, Report>,
    languageId: String,
    contractId: String,
    source: String,
    region: String,
): Report = host.run(ProgramSource(languageId, contractId, source), region)
```

Import `ProgramHost` and `ProgramSource` from `com.embabel.codemode.sandbox`.
All three source fields must be nonblank. For a program with no input, bind a
nullable input type and pass `null`. The result type must be non-null. `Report` is
your type. Use a decision type if you need to represent partial results or uncertain
completion.

On every run, check compatibility and the caller's current permissions, and reject
unsupported requirements before starting. The contract ID identifies the application
contract the source expects. A report that expects cents, for example, is incompatible
with an operation that now returns decimal amounts. Stored source restores no earlier
permission and does not make a retry safe.

In Java, `AttemptHandle.await()` and `ValueEvaluator.evaluate()` can throw
`InterruptedException`, which `ProgramHost.run` does not declare.

A host in any language that translates an `InterruptedException` into a failure
decision or unchecked exception must attempt to stop execution and close any
attempt handles. It must restore the interrupt status on the interrupted thread,
with `Thread.currentThread().interrupt()`, before it returns or throws. Never
report success, retry or imply that cancellation succeeded.

## Contracts

| Contract | Caller and operation | Effect |
| --- | --- | --- |
| [ProgramHost](src/main/kotlin/com/embabel/codemode/sandbox/ProgramHost.kt) | An application calls `run` with source and input. | Returns the application's checked result or decision. |
| [ValueEvaluator](src/main/kotlin/com/embabel/codemode/sandbox/ValueEvaluator.kt) | A host calls `evaluate` for a closed calculation. | Returns one JSON value without callbacks. |
| [ServiceLanguage](src/main/kotlin/com/embabel/codemode/language/ServiceLanguage.kt) | A host asks a language to describe, check and link source. | Produces the source for an attempt. |
| [SandboxProvider](src/main/kotlin/com/embabel/codemode/sandbox/SandboxProvider.kt) | A host calls `start` after admitting an attempt. | Returns a handle for completion and cleanup. |

Use only the contracts your execution needs. A closed calculation needs no `HostPort`.

## Service schema

`ServiceSchema` holds the selected operations and the input and result type strings.
It contains no service instances, grants or credentials. Never pass a service object
or grant to a worker.

An ungrouped operation is called `name`. A grouped one is called `service.name`.
Names must be unique. `ServiceLanguage.validate` rejects incompatible types and any
name collisions the language introduces. Its default does nothing. `instructions`
supplies authoring guidance, and `callForm` shows how source calls one function.

| `ServiceFunction` property | Meaning |
| --- | --- |
| `returns` | The result's type string, used to describe and check calls. |
| `resultDescription` | Guidance about the returned value, such as its currency unit. It does not define the type. Empty by default. |
| `maxCalls` | A positive call limit that the host enforces. |
| `isWrite` | The host's effect classification. Omit operations whose effects are unknown. |

## Source checks and linking

`check` inspects a draft without executing it.

| `SourceCheck` | What the host can conclude |
| --- | --- |
| `Unavailable` | No check ran. This is the default. Refuse execution if policy requires a check. |
| `SyntaxChecked` | The draft passed a syntax check. |
| `CallsChecked` | Direct calls were checked. Run-time values can still have the wrong type. |
| `TypeChecked` | The draft passed the language's type checks. |
| `Compiled` | The compiler supplied executable source, which may differ from the draft. |
| `Rejected` | Correct the draft. Line and column, when present, start at one. |

Give `link` the compiler output for `Compiled` and the admitted draft otherwise.
The host's policy decides whether an unchecked draft is admitted. Never link a
rejected draft. Pass the linked text unchanged as `Attempt.source`.

A successful check grants no permission and does not prove the business result.

## Admission

`ServiceLanguage.id`, `Profile.languageId` and `Attempt.languageId` must identify
the same language and calling convention. `ServiceLanguage.execution` selects the
minimum controls. The host can require more.

| Execution | Required controls | Restriction |
| --- | --- | --- |
| `WORKER` (default) | `HOST_CALLS_ONLY`, `SEPARATE_PROCESS`, `WORKER_TIMEOUT` | The guest runs outside the host process. The provider enforces the timeout without guest cooperation. |
| `CHECKED_INTERPRETER` | `HOST_CALLS_ONLY`, `CHECKED_READS` | The schema must be read-only. Before evaluation, reject any program whose host calls cannot all be verified as declared reads. No process boundary is implied. |

`HOST_CALLS_ONLY` limits access to application operations to the supplied `HostPort`.
It does not block the network. Require `NO_NETWORK` to stop the guest opening
connections. The provider can still use a private control channel. A separate process
alone limits no resources. Require `WORKER_TIMEOUT` when either mode needs a hard
execution limit.

For `CHECKED_INTERPRETER`, the host must bind its trusted schema to the provider for
the attempt. A host-controlled linker can, for example, package the schema with the
program. The provider must distinguish those declarations from submitted code. Refuse
the attempt if it cannot. Never accept declarations from the program.

Decline an attempt if any required control is missing. A profile is the provider's
claim. The operator must verify deployment settings and enforcement. An application
can configure a `DefaultServiceRuntime` to supply a provider. This module does not
discover one automatically.

Call `SandboxProvider.start(attempt, port)` only after admission. `Attempt` carries
source, input JSON, `timeout` and a language ID. `Attempt.timeout` is a positive
relative `Duration`. Keep credentials and application objects on the host. The host
also enforces any request limits that span attempts.

The caller owns a returned handle and must close it, even if waiting fails. If `start`
throws, the caller receives no handle. Before propagating the failure, the provider
must stop admitting callbacks, request worker shutdown and perform the cleanup that
`close` requires. A failed start does not rule out earlier host effects.

## Callbacks

The provider may make only one synchronous `HostPort.call` at a time, while the
attempt admits callbacks. Pass the operation name and one JSON object of named
arguments, for example `{"region":"west"}`. The host checks the caller's permission
before invocation and again before releasing the result. Never reuse a port.

| Reply | Provider behavior |
| --- | --- |
| `Released(valueJson)` | Give the program exactly one JSON value. `null` is a value. Do not encode it again. |
| `Withheld` | The program may continue without the value. Do not turn it into zero or an empty list. |
| `Denied` | Stop calling. The method may already have run. |
| `Failed` | Stop calling. Never retry automatically. |
| `IOException` | The host may have executed the operation. Treat it as uncertain and do not retry. |

A report missing a withheld region's total is incomplete, even if its JSON is valid.

## Completion and cancellation

`AttemptHandle.await()` returns the provider's terminal observation. No host calls
are permitted after the attempt is terminal. If `await` throws `InterruptedException`,
request a stop and close the handle. Interruption does not confirm that the worker stopped.

| `AttemptEnd` | Meaning |
| --- | --- |
| `Returned(json)` | The program returned JSON. This establishes neither acceptance nor commit. |
| `Failed(reason)` | The provider reports failure. The host decides what to disclose. |
| `TimedOut` | The attempt exceeded `Attempt.timeout`. Inspect host records before another run. |
| `Cancelled` | Worker cancellation is confirmed. Earlier host calls may have completed. |
| `Lost` | Completion cannot be confirmed. Reconcile possible effects before retrying. |

A transport exception or a cancelled local future leaves worker completion uncertain.
`requestStop` must signal cancellation promptly and tolerate repeated or concurrent
calls, including during `close`.

`close` is idempotent. It must revoke port access before returning or throwing, even
if worker shutdown fails. No new `HostPort.call` can start afterwards. A call already
in progress can finish later. The host retains its resources until then and records
its effects. The provider discards the late reply. Cancellation and transport loss
do not roll back a transaction.

## Value evaluation

`ValueEvaluator.evaluate(source, inputJson)` is synchronous. The engine must be
trusted. The host checks input JSON syntax and byte limits. The engine enforces the
language, numeric semantics and resource limits. The host cannot impose a deadline
on this call.

The evaluator must not expose host objects, invoke services or switch engines.
Return exactly one JSON value. A missing Java return or an exception is a failure.
Propagate `InterruptedException`.
