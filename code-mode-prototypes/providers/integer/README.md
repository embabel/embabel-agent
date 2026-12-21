# The local JVM provider evaluates bounded integer formulas

This reference implementation runs a small arithmetic language. It needs no model, Spring context,
container or script engine. Use it for a score or other calculation on one number. An application
that needs service calls or a general-purpose programming language needs a different provider.

## In the calling JVM

```kotlin
import org.example.codemode.integer.IntegerExpressions

val formula = "input 3 * 10 + 0 max 100 min"
val score = IntegerExpressions.evaluate(formula, 12L) // 46
```

The same static method is available from Java. [The evaluator](src/main/kotlin/org/example/codemode/integer/IntegerExpressions.kt) reads
left to right. Each number or `input` pushes a signed 64-bit integer. Each operator takes two
operands and pushes one result. The example multiplies by three, adds ten and clamps the result
to 0 through 100. Only `+`, `-`, `*`, `min` and `max` are available. For subtraction, `input 3 -`
means the input minus three.

* Use one ASCII space between tokens. Integers use canonical decimal notation, such as `0` and
  `-20`. Extra spaces, leading zeros, fractions and exponents fail.
* Each expression has at most 512 ASCII bytes, 63 tokens and 16 live operands. It must finish
  with exactly one operand. A valid program can perform at most 31 binary operations.
* Invalid syntax, an out-of-range literal or a breached limit throws `IllegalArgumentException`.
  Arithmetic overflow at any step throws `ArithmeticException`.

The caller supplies only a string and a primitive integer. There are no guest loops, object
lookups, imports, callbacks, I/O operations or mutable state between calls. This direct method
shares the application JVM. It provides no separate process, timer, policy checks or assessment.
The embedding application must trust the evaluator implementation and decide whether to accept
its result. A valid formula can return the input unchanged.

## Through the standalone sandbox

[LocalIntegerProvider](src/main/kotlin/org/example/codemode/integer/LocalIntegerProvider.kt) runs the same evaluator in a fresh local JVM
to meet the existing [sandbox contract](../../sandbox/README.md). Use a `ProgramContract<Long, Int>`
with `languageId = IntegerExpressions.LANGUAGE_ID` (`integer-postfix/1`), no operations, and a
scope that projects one integer and checks the result. The [complete example](src/test/kotlin/org/example/codemode/integer/LocalIntegerProviderTest.kt)
checks the score range and reruns a retained program on fresh input.

```kotlin
import org.example.codemode.integer.LocalIntegerProvider
import com.embabel.agent.codemode.prototype.sandbox.api.*

val policy = SandboxPolicy(maxSourceBytes = 512, maxValueBytes = 20, maxCalls = 0)
val sandbox = Sandbox(LocalIntegerProvider(), policy = policy)
val program = Program.supplied(scoreContract, "input 3 * 10 + 0 max 100 min")
val outcome = sandbox.run(scoreContract, program, 12L)
```

The provider accepts one canonical signed 64-bit JSON integer and returns one. The child receives
the expression and number over stdin. The host port stays unused. Neither a callback nor a
diagnostic string is a valid worker result. The host still owns policy and assessment. Split
authoring from execution here. The JavaScript author in the sandbox example cannot generate this language.

* A shared provider instance admits one worker at a time. It fails additional attempts while busy.
  Reuse the instance and bound request rates at the application boundary. Cap raw input before
  constructing a program or serializing application data.
* The worker gets an empty environment, a 16 MiB Java heap limit, the `java.base` module and the
  classpath locations of the provider and Kotlin standard library. Use trusted local classes and
  a trusted JDK 25 installation. The heap limit does not bound total process memory.
* The earlier of the attempt deadline and five seconds triggers a stop request. Cancellation and
  timeout can return before OS cleanup finishes. The worker slot stays reserved until cleanup.
* The child runs under the host account. There is no OS restriction on network or file access.
  A contract requiring `NO_NETWORK` is refused. This example provides no production isolation
  guarantee and cannot contain arbitrary Java, Kotlin, JavaScript or bytecode.

## Build the provider independently

This example has its own [Maven build](pom.xml), Kotlin sources and [tests](src/test/kotlin/org/example/codemode/integer/).
It sits outside both the root reactor and the prototype source directories. Only the provider
depends on the prototype. It compiles against the public prototype JAR with `provided` scope and
excludes its transitive dependencies. The host supplies the sandbox API at runtime. The
sandbox integration tests also depend on the matching `embabel-agent-api` for shared
assessment and status types, plus Jackson and Kotlin reflection. The evaluator itself needs
the Kotlin standard library.

The native verification used JDK 21 and Maven 3.9.9. The earlier provider run used JDK 25 and Maven 3.9.11. [Install the matching framework snapshot](../../README.md#build-and-run)
from this checkout before using the offline commands. Run from `code-mode-prototypes/`.
The first Maven command overrides installation only for the prototype in a
temporary repository. The second invocation builds the provider as a separate project and runs
its tests. Neither command deploys artifacts. If your cached dependencies span several local
repositories, set `cache` to their comma-separated paths.

```sh
scratch=$(mktemp -d)
cache="$HOME/.m2/repository"
mvn -o -Dmaven.repo.local="$scratch" -Dmaven.repo.local.tail="$cache" \
    -Dmaven.repo.local.tail.ignoreAvailability=true \
    -Dmaven.install.skip=false -Dmaven.test.skip=true clean install
mvn -o -Dmaven.repo.local="$scratch" -Dmaven.repo.local.tail="$cache" \
    -Dmaven.repo.local.tail.ignoreAvailability=true \
    -f providers/integer/pom.xml clean package
```

The output is `providers/integer/target/integer-provider-0.1-SNAPSHOT.jar`. The prototype
JAR contains no integer provider classes. The provider JAR contains no copy of the sandbox API.
