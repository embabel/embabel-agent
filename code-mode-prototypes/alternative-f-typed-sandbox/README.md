# F. One contract for code mode and standalone execution

This guide covers the explicit `com.embabel.agent.codemode.prototype.f.api.CodeMode` helper and the standalone sandbox. For a service catalog selected by an agent or Action, use the [native `context.codeMode()` entry point](../docs/api-review.md). The sandbox and framework now share [assessment, receipt and status types](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/codemode/) in `com.embabel.agent.api.codemode`. Build both from the same revision.

**Which import to use.** Native Actions need no `CodeMode` import to call `context.codeMode()`. If an application needs both types, use `import com.embabel.agent.codemode.prototype.f.api.CodeMode as ContractAuthor` in Kotlin or the fully qualified prototype name in Java. Avoid wildcard imports across the two packages. The explicit helper does not apply `@CodeModeScope`.

Use **CodeMode** when a model should write a program for the task. Use **Sandbox** when you already have the program. Both run the same checks and return an `Outcome<O>`. The application decides which facts it will accept. The program decides how to find them.

Start with the [live Action](examples/live/LiveCodeModeTest.kt), [prompt](flows/action-live.prompt.txt), [generated JavaScript](flows/action-live.js) and [recorded flow](flows/F.typed-sandbox_action-live.txt). These files capture one example. The live test never reads them.

## Kotlin

Inside a dedicated Action, `context` is its `OperationContext`. Inject the sandbox. The sample contract supplies host operations and the acceptance rule.

```kotlin
val ranking = Contracts.ranking()
val first = CodeMode(context, sandbox).generateAndRun(ranking, task, ghent)
if (first.status == Status.PARTIAL) println(first.gaps)

// A separate decision to retain the source and run it with fresh grants.
val saved = requireNotNull(first.program)
val later = sandbox.run(ranking, saved, antwerp)
```

Standalone use requires no Action, planner or model. Here `source` is application-maintained JavaScript.

```kotlin
val access = Contracts.access()
val program = Program.supplied(access, source)
val report = Sandbox(provider).run(access, program, listOf("rec-1", "rec-2"))
```

## Java

```java
var ranking = Contracts.ranking();
var first = new CodeMode(context, sandbox).generateAndRun(ranking, task, ghent);
if (first.getStatus() == Status.PARTIAL) System.out.println(first.getGaps());

var saved = Objects.requireNonNull(first.getProgram());
var later = sandbox.run(ranking, saved, antwerp);
```

```java
var access = Contracts.access();
var program = Program.supplied(access, source);
var report = new Sandbox(provider).run(access, program, List.of("rec-1", "rec-2"));
```

The examples assume the application has decided to keep a supported partial program. A preflight refusal has no program. In real code branch on status before using a value or retaining source. See the [Kotlin tests](examples/CodeModeUseCasesTest.kt) and [compiled Java tests](examples/java/JavaCodeModeTest.java), including a contract written entirely in Java.

## What the model writes

The host asks for one synchronous `main(input, host)`. It supplies a task, entry and result descriptions, operation signatures and call limits. The author receives no rows or city values in this example. The guest receives only the projected input and these functions via `host.call`.

```javascript
var reply = host.call("places.search", {category: input.interests[0]})
if (reply.kind === "ok") {
  // Only references returned from this run are meaningful to the host.
  var rows = reply.value
}
```

A reply can also be `withheld`, `denied` or `failed`. The program can submit references to unlabelled rows for one bounded classification call. The host chooses the descriptions and the classifier. The program returns `{refs: [...]}`. The host reconstructs domain IDs, derives evidence and checks membership, uniqueness, order, nearest eligible distances, coverage and quantity. A plausible claim with an invented reference fails. A missed search leaves a gap even when there are enough places.

| Case | What actually runs | What the host decides |
|---|---|---|
| [A](flows/F.typed-sandbox_use-case-A.txt) | Three category searches and one restricted batch label in Ghent | Three quiet places support a partial assessment. The live Action puts a `ResearchAssessment` on the blackboard and leaves `PlaceShortlist` absent. |
| [B](flows/F.typed-sandbox_use-case-B.txt) | Same source in Antwerp, two searches, no classification or authoring | Two places accepted. Removing a required operation refuses the saved artifact before starting a worker. |
| [C](flows/F.typed-sandbox_use-case-C.txt) | Supplied code asks for two records and returns nothing | One release and one withheld read produce an incomplete report. A change in access takes effect on the next run. |
| [D](flows/F.typed-sandbox_use-case-D.txt) | Pure scoring with zero operations | An unmet isolation requirement stops authoring. Weights are input. Changing the formula requires a new draft. The judge checks row coverage and finite scores and derives ties. It cannot certify an arbitrary formula. |

The offline cases use fixed drafts where needed. **Only the opt-in Action calls a live author.** The directory, vault and classifier are the shared sample services in both runs. The classifier is deterministic. No second model is involved.

## Responsibilities and wiring

The five names a caller encounters are `CodeMode`, `Sandbox`, `ProgramContract<I,O>`, `Program` and `Outcome<O>`, plus status values. A contract author also defines operations, requirements, a per-input `Scope<O>`, replies and assessments. [Contracts.kt](examples/Contracts.kt) shows that cost.

```text
Action + OperationContext -> CodeMode -> PromptRunner.createObject -> Draft
                                      -> Sandbox.run <- supplied or retained Program
                                           |-- ProgramContract.bind(input) -> fresh Scope
                                           |-- SandboxProvider.start(Attempt, HostPort) -> AttemptHandle
                                           |       guest -> HostPort -> Scope.read -> release decision
                                           |-- Scope.judge(returned JSON) -> Assessment
                                           +-- Outcome with program, value, gaps and receipts
```

For a known permission refusal, the host's `Scope` returns `Reply.AuthorizationDenied(DenialPhase.BEFORE_INVOCATION)` or `Reply.AuthorizationDenied(DenialPhase.AFTER_INVOCATION)`. Use `Reply.AuthorizationDenied()` when timing is unknown. This is a host decision. The provider passes the generic denied response to the worker and reports how execution ended. A worker error alone cannot produce `Status.AUTHORIZATION_DENIED`. [The SPI tests](examples/worker/ProviderFailureTest.kt) cover a second refusal after an earlier write and transport loss.

Inspect `receipt.denialPhase` per operation and `outcome.writeMayHaveRun` across the entire attempt. A denied result can follow a committed write. The [Spring comparison](../docs/method-security.md) shows the same refusal with and without an enclosing transaction.

A Spring wiring sketch with a provider chosen by the application follows. The test provider exists only in test scope.

```kotlin
@Configuration(proxyBeanMethods = false)
class ExecutionConfiguration {
    @Bean
    fun sandbox(provider: SandboxProvider) = Sandbox(provider)

    @Bean
    fun ranking(directory: PlaceDirectory, labeller: AmbienceLabeller) =
        Contracts.ranking(directory, labeller)
}
```

Inject `Sandbox` and the contract into the agent. Construct `CodeMode(context, sandbox)` inside the Action. Keep the Action free of tools and sensitive prompt contributors. F checks visible groups, tool objects, messages and images. The live adapter also checks the resolved interaction. A custom context or platform could still introduce tools or text. The prompt is an instruction, never an authorization decision.

Each execution binds a new scope. The digest covers exact source and a fingerprint of the entry convention, contract version, input and result descriptions, operation names, signatures and budgets. It carries no authority. Bump the version if semantics change invisibly. `Program.supplied` binds new source to the declaration the application chose. Retain the original `Program` for compatibility checks. The sample keeps it in memory. It has no durable artifact registry or signature verification.

## What a provider can support

| Need | Covered by this slice | Where to extend it |
|---|---|---|
| Source and reusable targets | Fresh JavaScript runs and the same immutable program on new inputs | Add a prepared target and pinned generation alongside source, with provider-owned load, unload and cache. |
| Admission and limits | Required controls, operation budgets, frame cap and worker timeout | Verify the effective profile at startup. Add measured limits, enforcement levels, workspace and dependency policies. |
| Host operations | Ordered synchronous JSON calls and per-run projections, grants and evidence | A contextual dispatcher can own schemas, principal, budget and release policy. Keep subscriptions and delivery above the sandbox. |
| Lifecycle and placement | The SPI returns a handle before completion. Tests request cancellation and time out a loop with no calls. | Expose asynchronous start if needed. A remote provider needs authenticated framing, correlation, fencing and observed stop. The port stays on the host. |
| Evidence and recovery | Typed assessments, redacted call dispositions and an in-memory test replay | Add protected records, exact environment identity, durable intake and reconciliation. Keep writes, approval and workspace publication separate. |

The current source-only, synchronous interface cannot express every prepared target, suspension or stream. Keep the caller methods stable and extend the SPI before committing it to binary compatibility. The guest has no write operation in these examples. Application callbacks are trusted and can have effects. Lost contact yields `INDETERMINATE`. No automatic retry runs.

## Where callbacks run

`Sandbox(provider)` leaves host dispatch on the provider's thread. For synchronous
callers that need thread-bound state, opt in at construction with
`Sandbox(provider, callbacks = CallbackThread.CALLER)` or, in Java,
`new Sandbox(provider, null, CallbackThread.CALLER)`. This does not change the
provider SPI, the program or the guest protocol.

The [dispatcher](main/api/CallerDispatch.kt) lets the waiting thread handle one
request at a time. Transport work runs on a separate virtual thread. The provider
must return a handle promptly, respect the synchronous port, respond to
`requestStop()` and finish cleanup. The host waits for a running caller-thread
method to finish. Apply independent limits to those methods. Both dispatch modes
allow a 250 ms grace period for transport cleanup after termination. Cleanup
can outlive the call. A provider-thread callback still running at return leaves
an `IN_FLIGHT` receipt. See [policy and lifecycle](../docs/hardening.md).

[Lifecycle tests](examples/worker/CallerDispatchTest.kt) cover start and await,
stop, late replies, host errors and cleanup failures. See also
[G's remote Spring comparison](../alternative-g-service-catalog/README.md#what-crosses-the-spring-proxy).

## Run the proof

From `code-mode-prototypes/` with the cached dependencies described in the [module README](../README.md), run the full suite or opt into a live author.

```sh
mvn -o test
CODE_MODE_AUTHOR="/absolute/path/to/author" mvn -o -Dtest=LiveCodeModeTest test
```

The trusted executable reads a prompt from stdin in a temporary directory and writes raw JavaScript to stdout. It can use a configured model service. Maven's offline flag applies only to dependency resolution. The external author can use the network. The test records the prompt and unedited stdout under `target/live/` and fails on errors, timeout or empty output. A successful command proves a model call only when its implementation and provenance are known.

The isolated platform runs a real annotated Action once with retries disabled. It uses a test `LlmOperations` adapter for generation. A separate worker runs the exact draft. The [replay test](examples/worker/ReplayTest.kt) re-executes the same input using only recorded replies, checks each operation and argument string in order, consumes every turn and compares the terminal output. It detects changed requests, unused calls and changed output. The Antwerp run uses live sample services with a fresh scope. Replay and reuse answer different questions.

**Test boundary.** Rhino runs interpreted JavaScript in a fresh child JVM with a cleared environment, a 32 MiB Java heap, restricted bindings, bounded frames and a timer. The process still runs under the host account. This is a test fixture with no OS filesystem or network isolation. It refuses `NO_NETWORK`. A timeout requests worker termination and interrupts the bridge. It gives no guarantee that a host callback stopped or an effect was undone. Use only synthetic inputs and trusted test services. No remote server, durable recovery, production sandbox or Spring auto-configuration was exercised.
