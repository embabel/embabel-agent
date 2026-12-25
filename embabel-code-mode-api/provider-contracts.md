# Standalone execution and provider contracts

Use [ProgramHost](src/main/kotlin/com/embabel/codemode/sandbox/ProgramHost.kt) when the
application already has source. The host binds the allowed operations, the input type
and the result policy. No Agent, model call or Spring context is required.

This module defines interfaces. Your application supplies their implementations.
There is no built-in meaning for a language ID, a contract ID or a profile name.

## Run a supplied program

Suppose an application has saved a program that compares the refunds for a region.
The application already knows which language and version of the reporting contract
the program expects. It supplies the region for this run. Here the host returns an
application-defined `Report`. A host that must represent partial results or uncertain
completion can choose a decision type instead.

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
nullable input type and pass `null`. The result type must be non-null.

In Java, `AttemptHandle.await()` and `ValueEvaluator.evaluate()` can throw
`InterruptedException`, which `ProgramHost.run` does not declare. If your host
catches it and turns it into a failure decision or unchecked exception, first stop
execution where possible and close any attempt handle. Call
`Thread.currentThread().interrupt()` on the interrupted thread before you return
or throw. Never report success, retry or assume cancellation has completed.

The contract ID lets the application detect an incompatible program. For example,
a stored report that expects cents may be incompatible with an operation that now
returns decimal currency amounts. Check compatibility and the current caller's
permissions on every run. Retaining source grants no right to reuse data, a prior
authorization or a previous execution session.

## Choose the integration point

| Contract | Use it when | Responsibility |
| --- | --- | --- |
| [ProgramHost](src/main/kotlin/com/embabel/codemode/sandbox/ProgramHost.kt) | An application has source and a typed input. | Decide whether to run it and what result the application can accept. |
| [ValueEvaluator](src/main/kotlin/com/embabel/codemode/sandbox/ValueEvaluator.kt) | A trusted engine evaluates a closed calculation. | Evaluate source over JSON without callbacks. The engine enforces its own limits. |
| [ServiceLanguage](src/main/kotlin/com/embabel/codemode/language/ServiceLanguage.kt) | A provider supports another language. | Describe callable operations, check drafts and prepare source for the runtime. |
| [SandboxProvider](src/main/kotlin/com/embabel/codemode/sandbox/SandboxProvider.kt) | A host has admitted an execution attempt. | Start the attempt, report its terminal state and clean up its resources. |

The interfaces do not prescribe a fixed chain. A closed calculation, for example,
has no reason to create a callback port.

## Describe and check a program

`ServiceSchema` describes the selected operations and the input and result types.
It contains no service instances or credentials. An ungrouped operation has the
name `name`. A grouped operation has the name `service.name`. Names must be unique
in the schema. A language that maps two distinct names to the same identifier must
reject that mapping.

A `ServiceLanguage` supplies authoring instructions and a call form for each
function. Its `validate` method can reject unsupported types or names. The default
does nothing. `check` examines a draft without executing it. `link` prepares source
for the runtime.

| `SourceCheck` | What the host can conclude |
| --- | --- |
| `Unavailable` | No check was performed. This is the default. Refuse execution if policy requires a check. |
| `SyntaxChecked` | The draft passed a syntax check. |
| `CallsChecked` | The checker examined direct calls. Values computed at run time still need validation. |
| `TypeChecked` | The draft passed the language's type checks. Business correctness remains open. |
| `Compiled` | The compiler supplied executable source, which may differ from the draft. |
| `Rejected` | Correct the draft before execution. Line and column, when present, start at one. |

When a draft passes, give `link` the compiler output for `Compiled` and the
original draft for other successful checks. If the check is unavailable, the
host must decide whether its policy permits the unchecked draft. Never link a
rejected draft. Pass the result of `link` unchanged as `Attempt.source`.
An operation's `maxCalls` must be positive. The host declares `isWrite` for
each operation after checking its effects. Omit operations whose effects are unknown.

For `CHECKED_INTERPRETER`, bind the trusted schema to the provider for this
attempt. For example, a host-controlled linker can package the schema alongside
the program in its output. The provider must be able to distinguish the host's
declarations from the submitted code. If it cannot establish the binding, refuse
the attempt. Do not accept declarations supplied by the program itself.

A successful check cannot authorize an operation. The host must still check
which operations the caller may use and which data it may release.

## Admit one attempt

Match `ServiceLanguage.id`, `Profile.languageId` and `Attempt.languageId` using
the same language and calling convention. Use `ServiceLanguage.execution` to
select the minimum requirements. A matching language alone is insufficient.

| Execution | Required controls | Additional restriction |
| --- | --- | --- |
| `WORKER` (default) | `HOST_CALLS_ONLY`, `SEPARATE_PROCESS`, `WORKER_TIMEOUT` | The guest runs outside the host process. The provider must enforce the deadline even if the guest does not cooperate. |
| `CHECKED_INTERPRETER` | `HOST_CALLS_ONLY`, `CHECKED_READS` | Allow only a read-only schema. Before evaluation, reject a program unless all its host calls can be verified against those reads. This profile can run in the host process. |

In both cases the program can reach application operations only through the
supplied `HostPort`. The host can require more. For example, require `NO_NETWORK`
to prevent the guest from opening network connections. The provider can still
use a private channel for host calls. Require `WORKER_TIMEOUT` in either mode
when a hard execution deadline matters. Read checks alone cannot bound execution.

Decline the attempt if any required control is missing. A profile states a
provider's claims. Verifying deployment settings and enforcement remains the
operator's responsibility. An application can supply a `DefaultServiceRuntime`
through its own configuration. There is no automatic lookup in this module.

Call `SandboxProvider.start(attempt, port)` only after admission. An `Attempt`
carries source, input JSON, a strictly positive deadline expressed as a duration and a language ID.
Keep credentials and application objects on the host. The caller owns the returned
handle and must close it, including when waiting fails.

If `start()` throws, ownership never transfers. Before propagating the failure,
the provider must stop admitting callbacks, request worker shutdown and apply
the same cleanup rules as `close()`. A callback might already have reached the
host. Retain its resources until it finishes, record any effects and discard
the late reply. Reconcile those effects before considering another attempt.

## Handle a callback

A provider may issue one synchronous `HostPort.call` at a time during the attempt.
Pass the operation name and one JSON object of named arguments, for example
`{"region":"west"}`. The host checks authority before invocation and before release.
The provider must never reuse the port for another attempt.

| Reply | Provider behavior |
| --- | --- |
| `Released(valueJson)` | Supply exactly one JSON value to the program. JSON `null` is a value. Do not quote the JSON again. |
| `Withheld` | The program may continue without the value. Preserve the distinction from a returned zero or empty list. |
| `Denied` | Stop making callbacks. A denial can occur after a method ran. |
| `Failed` | Stop making callbacks. Do not automatically repeat the operation. |
| `IOException` | Treat the missing reply as uncertain. The host may already have executed the operation. Do not retry it. |

If the host withholds one region, a report that totals only the other region is
incomplete. This remains true even if its JSON is valid.

## Finish or cancel

`AttemptHandle.await()` reports what the provider observed. Once the attempt is
terminal, no more host calls are permitted. A caller interrupted during
`await()` receives `InterruptedException`. Request a stop and close the handle.
Interruption alone leaves worker completion uncertain.

| `AttemptEnd` | Interpretation |
| --- | --- |
| `Returned(json)` | The program returned JSON. The application still has to assess it. |
| `Failed(reason)` | The provider reports failure. The host decides which diagnostics may be disclosed. |
| `TimedOut` | The attempt exceeded its deadline. Inspect host records before considering another run. |
| `Cancelled` | Worker cancellation was confirmed. Earlier host calls may have completed. |
| `Lost` | Completion could not be confirmed. Reconcile any possible effects before retrying. |

`requestStop()` signals cancellation and must tolerate concurrent calls and
closure. Cancelling a local future does not establish that the worker stopped.
Call `close()` even if waiting was interrupted. Closing is idempotent and must
stop admission of new callbacks. No new `HostPort.call` can start after
`close()` returns or throws, even if the worker is still running. A call already in progress
can finish later. Retain its host resources until it finishes, record its
disposition and discard the late reply. Neither cancellation nor transport
loss rolls back a transaction.

For a closed calculation, `ValueEvaluator.evaluate` is synchronous. The host
checks JSON syntax and byte limits. The engine owns numeric semantics, resource
limits and interruption handling. The interface supplies no host-enforced
deadline. A missing Java return or an exception is a failure. Propagate
interruption as `InterruptedException` and never switch engines implicitly.
