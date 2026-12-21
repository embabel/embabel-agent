# Two ways to run JavaScript with GraalVM

For an Embabel Action that calls Spring beans, see the [service worker](#service-worker).
For arithmetic over projected data, use the smaller evaluator below.

## Local JavaScript over JSON

This standalone experiment runs a JavaScript calculation inside a stock JDK 25 application.
GraalVM executes each request in a fresh Native Image isolate with its own VM and heap
**inside the application's OS process**. The only input is JSON. The only result the
caller can receive is a signed 32-bit integer. No service, tool, credential, Java receiver
or application callback is bound to the guest.

```java
int eligible = JavaScriptIsolate.evaluate(
        "rows => rows.filter(row => row.count >= 3).length",
        "[{\"count\":4},{\"count\":1},{\"count\":6}]");
// 2
```

The host supplies a function expression and the data separately. The
[evaluator](src/main/java/org/example/codemode/javascript/JavaScriptIsolate.java)
parses the data in the isolate before evaluating the source. An application can supply
its own function, request a draft elsewhere or reuse the same source with fresh input.
The application still has to decide which data may enter and whether the answer is valid.
Even an integer can disclose information.

### Reproduce the calculation

From this directory, use JDK 25 and Maven. The first build resolves dependencies from
Maven Central. No model, API key, Docker daemon, GraalVM JDK or Embabel build is required.

```sh
mvn test
```

The [tests](src/test/java/org/example/codemode/javascript/JavaScriptIsolateTest.java)
check the count below the median on two datasets, fresh guest state, malformed input,
size and result checks, suppressed guest errors, unavailable Java and Node globals,
resource exhaustion and refusal of a configuration that would permit native access.
On macOS ARM64 with Temurin 25.0.5.1 and Maven 3.9.11 all nine tests passed with no
skips. A separate run of the example above returned 2. With the native image JARs
omitted from the module path, the same call failed at context construction before
evaluating any JavaScript. Other platforms have not been tested here.

The [POM](pom.xml) pins Polyglot and
[the Community JavaScript isolate](https://repo.maven.apache.org/maven2/org/graalvm/polyglot/js-isolate-community/25.6.5.1/js-isolate-community-25.6.5.1.pom)
to 25.6.5.1. The aggregate dependency includes native images for four platforms.
Surefire explicitly grants native access to the host module `org.graalvm.truffle` and
places the extracted runtime under `target/graal`. Deployment needs a trusted location
from which the host can load the matching image. See [GraalVM's embedding guide](https://www.graalvm.org/latest/reference-manual/embed-languages/#polyglot-isolates)
for platform-specific artifacts and runtime requirements. JDK 25 reported a deprecation
warning for Truffle's use of `sun.misc.Unsafe`.

### What the evaluator covers

| Control | Setting in this fixture |
| --- | --- |
| Admission | At most 4,096 UTF-8 source bytes and 8,192 input bytes. One active evaluation per loaded evaluator class. A second concurrent request is refused. |
| Execution | Explicit `SandboxPolicy.UNTRUSTED`, internal isolate, JavaScript only, no host class lookup or file/socket access. Empty stdin, zero bytes of stdout and stderr. |
| Resources | 256 MB isolate heap cap, 32 MB soft guest heap limit, two seconds of CPU, 10,000 statements, one guest thread, 64 stack frames and AST depth 64. |
| Result | A numeric value that fits a Java `int`. Guest exceptions are replaced by fixed host messages. No automatic retry, provider change or policy downgrade. |

GraalVM's [sandbox guide](https://www.graalvm.org/latest/security-guide/sandboxing/)
explains the distinction between CPU time and wall time and the limits of heap accounting.
The CPU budget cannot guarantee a return deadline. The heap settings do not cap total
process memory. The 60-second Surefire timeout protects the test runner only. Review
native dependencies, resource pressure and deployment controls before enabling this
for untrusted workloads.

Use `JavaScriptIsolate.evaluate` for **data-only execution**. The
[existing worker contract](../../sandbox/main/api/ProgramContract.kt)
requires a separate process. The in-process evaluator cannot satisfy that requirement.
The following example launches a dedicated worker using the same sandbox settings.

## Service worker

The [registered Action](../../services/examples/scenarios/FollowUp.kt) builds a support queue.
Its [saved JavaScript](../../services/flows/follow-up/queue-drafts.jsonl) for `REFUNDS` sums
refunds on paid orders by customer in SQL. For each match it asks whether an incident is
open. Only then does it ask the support service for the current owner. Escalation at the
30-minute deadline remains business logic inside that service.

The application supplies `GraalProvider()` as its `SandboxProvider` bean. The existing
[Spring configuration](../../services/examples/scenarios/QueueApplications.kt) builds
`ServiceSandbox` from it. The Agent build needs no new dependencies.

1. The [linker](../../services/main/spi/ServiceLanguage.kt) supplies ordinary JavaScript
   functions such as `salesReports.sql` and `supportTeam.owner` for the Action's catalog.
2. The [provider](../../sandbox/examples/worker/GraalProvider.kt) starts a fresh child JVM
   with a cleared environment. Its [worker](src/main/java/org/example/codemode/javascript/ServiceWorker.java)
   creates one `UNTRUSTED` isolate and gives the program a synchronous JSON call bridge.
   Only operation names and JSON cross that bridge. Spring objects remain in the parent.
3. The [host](../../services/main/api/ServiceSandbox.kt) checks calls and dispatches to
   the Spring proxies on the caller thread. The [test](../../services/examples/scenarios/ApplicationLinesTest.kt)
   keeps the same ApplicationContext and proxies, ends the simulated scope between requests
   and checks which targets Spring actually creates.

| Same draft and customer | Typed result for C17 | New support target |
| --- | --- | --- |
| Incident open at 29 minutes | 150 cents, team-violet | Yes |
| Still unacknowledged at 30 minutes | 150 cents, duty-manager | Yes |
| Incident closed | Empty queue | No |

This is offline replay through the registered Action with a scripted author. No model
request was made. These results establish runtime dispatch and scoped bean selection.
They add no token, cost or performance observations to the earlier benchmarks.

### Run the worker checks

Install the [matching framework snapshot](../../README.md#build-and-run) first.
From `code-mode-prototypes`, use a shell with JDK 21 selected and set
`CODE_MODE_GRAAL_HOME` to the absolute home of a JDK 25 installation. The subshell
builds only the worker with JDK 25. Use a Maven launcher that honors `JAVA_HOME`.
If a version manager overrides it, put Maven's actual bin directory first on the
path (for mise, run `export PATH="$(dirname "$(mise which mvn)"):$PATH"`).
Run these commands in a trusted checkout.

```sh
export CODE_MODE_GRAAL_HOME="${CODE_MODE_GRAAL_HOME:?Set the JDK 25 home first}"
(
  export JAVA_HOME="$CODE_MODE_GRAAL_HOME"
  export PATH="$JAVA_HOME/bin:$PATH"
  mvn -V -f providers/javascript-isolate/pom.xml clean test dependency:build-classpath \
    -DincludeScope=runtime -Dmdep.outputFile=target/runtime-path.txt
) &&
mvn '-Dtest=GraalProviderTest,ApplicationLinesTest#graalFollowsCurrentSpringTargets' test
```

On macOS ARM64 with Temurin 21.0.13.1 (host), Temurin 25.0.5.1 (child) and Maven
3.10.3, the clean prototype run passed 257 tests across 79 suites with 61 optional
tests skipped. This includes the seven worker and integration tests. The standalone
build passed nine additional evaluator tests. Check for zero skips in both focused
selections above. Without `CODE_MODE_GRAAL_HOME` the worker tests skip.
The worker loads the compiled classes, runtime list and native cache from the provider's
`target` directory. Protect all three as executable code.

### What the example enforces

The worker uses the evaluator's GraalVM limits above and disables the JavaScript load
builtin. The service path has its own admission and result rules. The shared
[transport](../../sandbox/examples/worker/WorkerHandle.kt) caps each frame at 65,535
modified UTF-8 bytes including its prefix, allows at most 64 calls and starts a wall
timer before launching the process. The contract defaults to five seconds. The child
has a 64 MiB JVM heap limit in addition to the native isolate allocation. Neither
setting caps total resident memory.

The [worker tests](../../sandbox/examples/worker/GraalProviderTest.kt) exercise guest
resource exhaustion, oversized output, cancellation, deadline expiry, missing native
images, restricted globals, late calls during result serialization and a caught denial
after a grant changes. Missing images fail the attempt. There is no fallback engine.

The child runs with the launching user's OS privileges. A requirement for
`NO_NETWORK` is refused. A host callback can use privileges the guest lacks. Review
each operation and its data release, especially SQL. Killing the worker cannot undo
a dispatched effect or stop an already running Spring method. Before enabling other
workloads, restrict process permissions, set aggregate memory and concurrency budgets,
review native updates and test each supported platform. See the
[GraalVM sandbox guide](https://www.graalvm.org/latest/security-guide/sandboxing/)
and the [host security review](../../docs/hardening.md).
