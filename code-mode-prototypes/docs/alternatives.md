# How we got to code mode

The question we started with was pretty simple. If I've already written the services that
run my application, why do I need to anticipate every way an agent might want to use them?

Take the [renewal example](../services/examples/languages/RenewalComparison.kt).
I know how to get the list of customers who are renewing. I know how to get their order
counts. I have no idea whether the next request will ask for the top two customers,
the ones who qualify for a discount or everyone below the median. I want to write one
Action and let the model figure out that part at runtime.

Now suppose I like the program it wrote. Can I run it again tomorrow with different data?
Can I supply my own program? Can I do either of those without an agent?

Those questions led to two APIs. An Action can ask the model to write a program with
[`context.codeMode()`](api-review.md). An application with a program can go straight to
[the sandbox](../sandbox/README.md). The service catalog uses that same sandbox.

## What we tried

We used Kotlin stand-ins for the first five designs to compare what application developers
and provider authors would have to implement. They didn't execute model-generated code.
The links below point to examples and tests of the design we kept.

### A. Make everything a run

Submit a request, get back a run ID and look up the result. This is a reasonable API if
the work has to outlive the caller. It also gives us a place to record a refusal before
we start a worker.

Try it with [a formula that takes one number](../providers/integer/README.md).
Who needs the run ID? We were asking every caller to deal with submission, admission,
delivery and result lookup to get an integer back. And knowing that we started a run
tells us very little about whether a write made it to a service.

We kept the checks before execution and the [receipts for individual calls](architecture.md).
We left durable job management out of the basic API.

### B. Make the program a tool

Embabel already knows how to give a model a tool. Why introduce another way to call one?

Give an ordinary Action and a code mode Action the same three renewal reads.
Both can answer a question the developer didn't anticipate. Both can return a
typed report. The [ordinary and parallel loops](what-changes.md#what-happened-when-we-ran-the-tool-loops)
can request all three counts in one response. With code mode, the model can
write a loop that uses each reply to decide whether to call pricing. That
decision runs in the worker, without sending the counts back to the author.

Making the program itself an optional tool would leave the choice of execution
path to the model. We wanted the Action to choose when to request a program,
how to scope it and what evidence to require. A supplied script or composite
tool is still a good choice when we already know the algorithm.

An application can still [wrap a tool as a service](../services/examples/environment/InvestigationViews.kt).
Exposing a method with `@LlmTool` and making it callable by a program are
[separate choices](api-review.md#tool-exposure).

### C. Give the caller a typed program

This was the nicest call site for the standalone case. Give a program some input and
get back a typed answer. The trouble was what we were willing to accept as an answer.

Ask for five quiet places in Ghent. The program can give us three real places and two
invented ones, all perfectly valid instances of the result type. A default success
rule lets that through. Nor should saving a program save yesterday's permission to
read the directory.

We kept the typed [contract](../sandbox/main/api/ProgramContract.kt). The host binds
the current input and decides whether the evidence supports the result. In the
[places example](../sandbox/examples/CodeModeUseCasesTest.kt), three supported places
out of five give us a partial answer. An invented reference fails the assessment.

### D. Let the application step through the program

Stop at each call, hand the request to the application and let it decide when to resume.
I liked this for approvals. We could inspect a payment, wait for a person to approve it
and then pick up where we left off.

That last part was doing a lot of work. The runtimes we tried called the host and
waited for an answer. Keeping a worker alive while it waits doesn't give us a way to
resume it on another machine tomorrow. Every application would also have to drive the loop.

The [provider SPI](../sandbox/main/spi/SandboxProvider.kt) handles one attempt.
The host can refuse a call. A provider doesn't have to serialize a suspended program.

### E. Journal every call and replay the program

This was our next choice. If we can't save the running program, start it again and
play back the answers it received up to the point where it stopped.

Now we have to keep those answers somewhere, possibly including data the caller can
no longer read. We have to know that the new attempt made the same requests in the
same order and used every recorded reply. Two programs can return the same value
after doing very different things. And a missing reply is exactly what we'd expect
if a worker died just after a service committed a write.

We kept [replay as a test](../sandbox/examples/worker/ReplayTest.kt). Making it the
recovery policy for every application would be dangerous. In our
[shipment test](qualification.md#one-action-history-entry-two-commits), Embabel
recorded one Action history entry. We got two shipping labels. Using the shipment
key at the service brought that down to one committed label, even though we still
called the service twice.

## What we kept

**The standalone sandbox (F)** answers “Can I run this program here, and what do I
know about the result?” It checks the provider, binds a fresh scope, mediates calls
and returns an outcome. A [Java caller](../sandbox/examples/java/JavaCodeModeTest.java)
can supply source directly. For a single calculation there are also
[data-only options](local-execution.md) with no services at all.

**The service catalog (G)** answers “What can the program call?” Writing signatures,
argument conversion and dispatch by hand for each service got old quickly. The
[catalog](../services/main/api/ServiceCatalog.kt) derives those from methods the
application exposes. The worker gets functions. The application keeps the receivers,
including Spring proxies, and checks the calls. You can [change where the worker runs](../services/remote.md)
without changing the Action.

### Why did we drop the agent delegate?

An earlier version required `CodeModeSupport by environment.forAgent<Investigator>()`.
We were asking developers to repeat the agent type and wire up a second route to
information Embabel already has when it registers an Action. A Java caller had to
do that work by hand.

The framework now [resolves the scope during registration](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/annotation/support/CodeModeScopes.kt).
The platform supplies a provider. The provider builds the current caller's view
when the Action calls `context.codeMode()`. A method declaration can narrow the
agent's scope. Without a declaration, the caller makes an explicit selection unless the application enabled the [Spring read catalog](api-review.md#let-spring-find-the-reads).

### Why not give the program everything?

An application can now opt into every annotated read with `@EnableCodeModeServices`. Adding a new read expands every unscoped Action using that provider. Passing the entire Spring context or blackboard would also make it
very hard to say what data we just sent to a remote worker. We use explicit views
for facts, tools and knowledge. Listing agents or Actions exposes selected metadata.
It doesn't run them. A developer can still opt into the current approved catalog
with `withAllApproved()` inside the registered scope.

### Why not just use SpEL?

We tried it. The [restricted SpEL draft](renewal-results.md#where-the-median-broke)
made all four calls it needed, then failed computing the median. JavaScript and SCI
returned C25. A second SpEL profile with local bindings also returned C25. We
changed the prompt as well as the evaluator, so that result can't tell us which
change helped.

JavaScript is the general example. SCI and the two SpEL profiles remain experiments.
The language adapter and worker have to agree on how to run the program. An Action
doesn't have to know which syntax the model used.

## Running an older example

The package names and settings below belong to the prototype. The native Embabel API
keeps its existing packages. Run `mvn clean test` in `code-mode-prototypes/` after switching
revisions so Maven can't pick up an old worker or test class.

| Earlier checkout | Current checkout |
| --- | --- |
| F, the typed sandbox | [`sandbox/`](../sandbox/README.md), package suffix `prototype.sandbox` |
| G, the service catalog | [`services/`](../services/README.md), package suffix `prototype.services` |
| `G_SANDBOX_SSH`, `G_RENEWAL_AUTHOR` and other `G_*` settings | Use `CODE_MODE_` in place of `G_`, e.g. `CODE_MODE_SANDBOX_SSH` and `CODE_MODE_RENEWAL_AUTHOR` |
| `G_CODE_MODE_AUTHOR` | `CODE_MODE_CATALOG_AUTHOR`. The standalone example still uses `CODE_MODE_AUTHOR`. |

Recorded traces and the [test results](native-test-results.csv) retain the names from the
runs that produced them. New runs write files under `target/`. If you pin a historical
revision, follow the instructions from that revision.
