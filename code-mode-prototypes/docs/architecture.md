# The Action defines the scope and the provider runs the program

The framework registers an Action and its scope. The application supplies a provider. In this example the [service catalog](../services/README.md) turns approved methods into functions for a program, and the [sandbox](../sandbox/README.md) runs that program. See [the API](api-review.md) for the call site and [alternatives](alternatives.md) for the design decisions.

A developer declares an Embabel Action with typed inputs and outputs. The planner can select that Action as usual. Inside it, the application supplies a task and an approved programming environment. A model writes a program that chooses which functions to call, in what order and how to combine their results. The Action decides what to publish to the agent process. Listing an Action or agent in the guest does not cause the planner to run it.

Use this approach when the computation varies with the request. Prefer an ordinary implementation for a known rule, especially when a complete result is mandatory or the cost of a wrong answer is high.

[Compare the same request across execution paths](what-changes.md).
An ordinary Action can ask a model for a typed answer or run independent calls
in parallel. Code mode changes where the decision about the next call lives.
The worker executes a newly authored branch over prior replies. The host still
decides whether to invoke each service and release its reply.

## Registration and invocation

1. [AgentMetadataReader](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/annotation/support/AgentMetadataReader.kt) binds declarations while it has the target class and the reflective method. A method may supply its own scope or narrow its enclosing declaration. An invalid or wider declaration stops registration. The annotation reader currently binds scoped methods to `MultiTransformationAction`. Other action implementations cannot silently discard the declaration. A nested state inherits its enclosing class's selection, including the allowed metadata rows. A shared state needs the same effective selection on every path. Method scopes apply only to that method.
2. [PlatformServices](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/common/PlatformServices.kt) defaults to no provider. [Spring](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/support/SpringContextPlatformServices.kt) resolves a unique candidate on every call, respecting its bean scope. A missing provider fails when code mode is requested. No worker is auto-installed.
3. The [service adapter](../services/main/api/ProgrammingEnvironment.kt) asks the application for a catalog on each call. The optional [Spring scan](api-review.md#spring-service-discovery) validates one read catalog at startup. A scoped proxy still resolves its current target when called. It projects the catalog to the registered service types and metadata rows before building a fluent invocation. The provider is trusted to enforce this contract. The framework alone cannot constrain an arbitrary provider implementation.
4. Scope follows the Action instance, including custom names. For annotated agents using the built-in [supervisor](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/annotation/support/SupervisorAgentFactory.kt), the registered supervisor owns a snapshot of its tool and goal Actions. The [request](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/codemode/CodeModeProvider.kt) checks unique name and exact identity across the top-level Actions and these direct children. A same-named replacement fails before authoring. A different wrapper, method manager or DSL must preserve registration metadata and needs its own qualification.

## One execution

```mermaid
sequenceDiagram
    participant A as Action
    participant H as Host runtime
    participant M as Model
    participant W as Worker
    participant S as Service proxy

    A->>H: Task, selected environment, result type
    H->>H: Check provider profile and derive contract
    opt Generate fresh source
        H->>H: Preprocess and validate the task once
        H->>M: Task, language guidance and signatures
        M-->>H: Draft source
        opt Check drafts
            H->>H: Check selected calls and application rules
            loop Rejected with repair budget remaining
                H->>H: Recheck authoring permission
                H->>M: Task, prior draft and bounded diagnostic
                M-->>H: Replacement source
                H->>H: Check replacement
            end
            break Still rejected
                H-->>A: Draft failure before execution
            end
        end
    end
    H->>H: Check program compatibility and bind current scope
    H->>W: Linked program, projected input and deadline
    loop Ordered callbacks
        W->>H: Operation and JSON arguments
        H->>H: Check registration, budget, types and permission
        opt Call allowed
            H->>S: Invoke managed receiver
            S-->>H: Value or exception
            H->>H: Check release and record disposition
        end
        H-->>W: Value, withheld, denied or failed
    end
    W-->>H: Candidate result or terminal failure
    H->>H: Check receipts, decode and assess
    opt Supported result with application rules
        H->>H: Sanitize reads and validate detached copies
    end
    H->>H: Finish sandbox transaction if configured
    H->>H: Report invocation metadata to observers
    H-->>A: Outcome
```

The author receives the task and the selected signatures, which include parameter types, descriptions, return types and call budgets. The dedicated authoring path rejects configured tools and prior messages. Descriptions and task text are still information shared with the model. Keep sensitive input out of those fields. A guest can observe any values released to it. A delegated model call during execution is a separate disclosure decision.

The short Action API supplies an empty input object. The standalone API can supply a typed input separately, including when rerunning a retained program without another model request.

## Language and provider responsibilities

The [sandbox](../sandbox/main/api/Sandbox.kt) runs a program against a typed contract. Its [explicit authoring helper](../sandbox/main/api/CodeMode.kt) requests JavaScript with a `main(input, host)` entry point. The service catalog builds on that runtime. [`ServicePrograms.write`](../services/main/api/ServicePrograms.kt) requests a draft in the selected language. The adapter links the service functions when the program runs.

| Component | Responsibility |
| --- | --- |
| [`@EnableCodeModeServices`](../services/main/spring/EnableCodeModeServices.kt) | Import a provider for all annotated reads in one Spring context. Resolve managed receivers per call and honor any narrower scope. Supply a sandbox separately. |
| [`ProgrammingEnvironment`](../services/main/api/ProgrammingEnvironment.kt) | Resolve the maximum approved catalog for the current caller and process on each `codeMode()` request. Use the bound declaration, invocation selectors or an explicit `withAllApproved()` before authoring. |
| [`@CodeModeScope`](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/annotation/CodeModeScope.kt) | [Registration](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/annotation/support/CodeModeScopes.kt) resolves class, method and state declarations into immutable sets of exact service types and metadata names on the actual Action. No program or live grant is cached. |
| [`OperationContext.codeMode()`](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/common/OperationContext.kt) | Require the exact Action instance to be uniquely registered in this process. Ask the platform for its [provider](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/codemode/CodeModeProvider.kt). Construct a single checked `CodeModeRequest` from that context. The SPI has no separate scope argument. |
| [`CodeMode`](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/codemode/CodeMode.kt) | Select operations and metadata, request a transaction, then use a typed read or an assessed run. [Outcomes and receipts](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/codemode/CodeModeOutcome.kt) preserve uncertainty after possible effects. |
| [`ServiceCatalog`](../services/main/api/ServiceCatalog.kt) | Build descriptions from opt-in methods and retain their actual receivers, including Spring proxies. Apply narrower selections before constructing the program contract. |
| [`ServiceEnvironment`](../services/main/api/ServiceEnvironment.kt) | Describe one input and result contract, bind a fresh scope for each execution, track released calls and run the optional domain assessment. |
| [`LanguageServices`](../services/main/api/LanguageServices.kt) | Offer instructions, call signatures, prefix completion and draft checks for one selected schema. |
| [`CodeModePipeline`](../services/main/api/CodeModePipeline.kt) | Preprocess tasks, check drafts, sanitize read results, validate typed answers and report metadata once per invocation. |
| [`ServiceLanguage`](../services/main/spi/ServiceLanguage.kt) | Define a versioned `id`, validate the schema, render instructions and call forms, optionally check drafts and link the source for execution. |
| [`ProgramContract`](../sandbox/main/api/ProgramContract.kt) | Define the language, application version, compatible shapes, operations, required controls, deadline and host binding function. |
| [`Sandbox`](../sandbox/main/api/Sandbox.kt) | Check admission, create one scope and host port, count calls, retain receipts and turn a provider result into a host outcome. |
| [`SandboxProvider`](../sandbox/main/spi/SandboxProvider.kt) | Advertise a profile and execute one attempt in its worker. Supply ordered, synchronous callbacks to the host and report the terminal state. |

### Language adapter

A language adapter owns the guest syntax and mapping to host operations.
[The same order lookup](api-review.md#what-can-the-author-call) has a different
spelling in each language. The Action and the Spring receiver stay the same.

1. After selection, `ServiceEnvironment` builds one `ServiceSchema` with the
   selected function descriptions and input and result shapes. The catalog
   keeps the receivers and authorization predicates. The language adapter
   gets the metadata. Never cache it across callers by language ID alone.
2. One service language validates the schema, describes calls, checks a draft
   and links the accepted program. The optional `ParsedJavaScript` adapter
   checks direct service calls and literal arguments. The basic JavaScript
   binding has no parser. Typed Lisp checks expression types.
   There is no LSP dependency in the host or provider contract.
3. With a positive `DraftChecks.maxRepairs`, the author can send the previous draft and a bounded
   diagnostic back for correction. The authoring policy runs again before
   disclosure. The Spring authoring boundary covers all turns and checks.
   Only a ready result proceeds to execution, once.
4. The sandbox checks the executable program fingerprint, language ID, source
   limit and start policy before `link(source, schema)` prepares the worker
   source. The Lisp runtime checks the program again with the actual input.
   A positive draft check carries no execution authority.

The optional [LSP session](../services/examples/languages/LanguageServerSession.kt)
exposes scoped completion and pull diagnostics over in-process JSON-RPC messages.
It has one virtual document. It can neither author nor run a program.
[Language services](language-services.md) describes the contracts, limitations,
execution tests and measurements.

Supplied and retained programs bypass the author. For that reason `ServiceEnvironment.validate()` checks language compatibility independently of the prompt on generated, supplied and retained paths. The host also validates the name, arguments, permissions and call budget on every guest request. A contract check cannot predict whether a particular program computes the right answer.

The versioned ID identifies the calling convention. The renewal examples hold the service operations constant and vary how the guest can combine their results.

| Profile | Language facilities and result |
| --- | --- |
| [`typed-lisp/1`](typed-lisp-pilot.md) | The opt-in interpreter checks a read-only expression and its result type in the application JVM. |
| `service-js/1` | The JavaScript linker exposes the selected service methods. The guest returns the declared report object. |
| [`renewal-spel/1`](../services/examples/languages/SpelRenewalTest.kt) | One SpEL expression with a restricted evaluation context. Local helpers provide numeric sorting, size and floor. The worker wraps a collection of IDs in the report. |
| [`renewal-spel-locals/1`](../services/examples/languages/SpelRenewalTest.kt) | The same SpEL profile plus a custom `#bind('name', value)` function. It binds a local once for the current evaluation, allowing later expressions to reuse intermediate data. |
| [`renewal-sci/1`](../services/examples/languages/SciRenewalTest.kt) | Babashka hosts a fresh SCI context with selected Clojure operations. The worker realizes the returned sequence of IDs before wrapping it in the report. |

The three renewal-specific adapters enforce the exact read signatures, empty input and report shape during validation. Their workers supply no median or ranking operation. A successful sample establishes feasibility for those inputs. A first draft can fail to parse, exceed a budget or return an incorrect answer.

### Provider lifecycle

1. Compare `Profile.languageId` and the required controls with the current program contract. Worker contracts require host-mediated calls, a separate process and a worker timeout. The opt-in interpreter instead requires host-mediated calls and checked reads. It cannot satisfy a separate-process requirement. A deployment can request additional controls such as `NO_NETWORK`. A profile is a provider declaration. Verify it independently before relying on it.
2. Call `start(attempt, port)`. The attempt carries the language ID, worker source, input JSON and deadline. Keep the application context, service objects and credentials in the host. Return an `AttemptHandle` promptly so the host can request a stop.
3. Use the attempt's `HostPort.call(operation, argumentsJson)` sequentially. The port returns a JSON reply. Budget checks and method selection happen on the host even if the guest omits its convenience bindings.
4. Complete `await()` with a return value, failure, timeout, cancellation or loss. Honor `requestStop()` and release worker resources on `close()`. Stopping a worker cannot retract a host operation already in progress.

The [remote example](../services/examples/remote/RemoteProvider.kt) launches a disposable Docker container over SSH. The host and worker use length-prefixed JSON over the attached process streams. A `start` and `ready` exchange checks the run ID, container identity and digest of the worker source. Sequenced `call` and `reply` frames carry callbacks. A `result` includes a call count. The worker needs no inbound connection to the application. This protocol belongs to the example provider. A matching digest checks consistency and cannot prove a trustworthy execution environment.

## Program identity and reuse

- Generate a program. The fluent API checks provider admission, requests one draft and runs it. `ServicePrograms.write` can instead return the program for inspection before execution.
- Supply a program. `environment.program(source)` binds application-supplied source to the declared contract. This step provides no proof of correctness or provenance.
- Reuse a program. The sandbox compares the original program fingerprint against the current contract before starting. A change to the advertised operations, even an unused one, can invalidate the program. Bump the application version for changes in meaning that leave visible signatures unchanged.

A program digest includes its source and contract fingerprint. The remote transport can have a different source hash after linking. Neither conveys authority. Rebuild bindings for the current caller and repeat all access checks when reusing a program. Reuse can observe different facts, make different calls and produce new effects.

## Acceptance and effects

The host checks the declared [wire shape](../services/main/api/WireType.kt) before constructing a Kotlin data class or Java record. Supported values include non-null strings, booleans, 32-bit integers, finite doubles and lists of supported elements. Extra DTO fields fail validation. An assessment can then compare the candidate with the input and calls whose replies the host released.

| Host status | Meaning for the caller |
| --- | --- |
| `ACCEPTED` | The configured checks passed. Without domain assessment, a structurally valid answer can still be wrong. |
| `PARTIAL` | A supported value has explicit gaps. The application decides whether to use it. |
| `REFUSED` | The host refused admission. A preflight refusal can happen before any model request. |
| `REJECTED` | The candidate failed validation or assessment, or an invalid request prevented acceptance. |
| `AUTHORIZATION_DENIED` | A host authorization check refused the call or release. Read the [timing evidence](method-security.md) in its receipt before deciding what to do next. |
| `FAILED` | The worker or a host call failed. A guest catching a failed callback cannot erase its receipt. |
| `TIMED_OUT`, `CANCELLED`, `INDETERMINATE` | The host has no accepted result. Inspect downstream state before deciding whether to repeat work. |

A receipt records operation, disposition, write classification, whether a write may have run and any authorization denial phase. A release records the host's decision to send a reply. Delivery and durable business commit are separate facts. A withheld reply may leave missing evidence, so the domain assessment must check completeness. Errors during assessment retain receipts and suppress the value. After an observed attempt, a runtime failure during transaction completion returns `INDETERMINATE` with its receipts. Exceptions in authoring, input projection or a later outer commit can propagate. See [the hardening review](hardening.md).

The lower-level `Scope` can withhold a result. The service API supplies an additional `withAccess` predicate for standalone contracts. A rejected release can follow a successful service call. If that call wrote data, reconcile the effect even when the guest received no value.

## Transactions and worker loss

The host invokes a method on the original receiver. Advice applies when that invocation crosses the corresponding proxy. Thread-bound context depends on dispatch. `ServiceSandbox` defaults to the waiting caller. An explicit `CallbackThread.PROVIDER` or the standalone `Sandbox` default uses the provider thread, where the caller's identity, transaction and logging context may be absent. [Caller dispatch](../sandbox/main/api/CallerDispatch.kt) drives the transport on a virtual thread while the waiting caller services each callback. This lets synchronous proxy calls observe the caller's existing context. It also makes every exposed method a potential use of that caller's authority.

The [Spring adapter](../services/main/spring/TransactionalServiceSandbox.kt) runs fluent authoring with `NOT_SUPPORTED` and checks that no Spring transaction is active. Suspending an outer transaction can still leave its connection and locks held. Standalone `ServicePrograms.write` has no transaction manager. With `transactional()`, execution and assessment use `REQUIRED`. A joined transaction's owner decides final commit. A refusal before worker launch leaves the caller's rollback status unchanged. A failed, partial or otherwise unaccepted execution marks the transaction for rollback and suppresses any partial value.

If the worker disappears after a discount insert, the worker result can be indeterminate while the host rolls back the enlisted JDBC writes. An independent transaction, external API call or completed shipment can survive. Use a stable business key and reconcile prior effects before retrying. The prototype offers no automatic retry, compensation or distributed commit. The worker deadline cannot bound a blocking service method.

See the [Spring comparison](../services/spring.md) and [transaction examples](../services/transactions.md). The tests cover [proxy parity](../services/examples/aop/ProxyParityTest.kt), [worker loss](../services/examples/aop/TransactionalRenewalTest.kt) and [lost-reply recovery](../services/examples/writes/RenewalWriteTest.kt).

## Before adopting a provider

Review the isolation and resource limits of the specific runtime, the trust placed in the remote operator, and whether released data may leave the host. Test lost replies, blocked callbacks, malformed values, unsupported languages and revoked authority. Decide which artifacts and receipts may be retained, how to redact them and who can inspect them. The prototype's synthetic examples leave these deployment policies to the application.
