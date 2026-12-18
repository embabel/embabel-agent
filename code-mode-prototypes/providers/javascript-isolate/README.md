# Local JavaScript over JSON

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

## Reproduce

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

## What the boundary covers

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

**Integration decision** — Keep this as a data-only execution option. The
[existing worker contract](../../alternative-f-typed-sandbox/main/api/ProgramContract.kt)
requires a separate process. This experiment cannot satisfy that requirement or execute
an Action that needs live host calls. If a caller requires either, refuse the request.
