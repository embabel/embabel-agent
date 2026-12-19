# Local code mode with no service authority

**Recommendation for the first release** — Give applications a way to opt into a data-only starter. Keep managed service calls on the worker path. An absent engine or unavailable isolation mode must fail closed. Do not install, select or downgrade an engine based on a model’s output.

## A calculation the model chose

We asked for the number of customers whose order count is strictly below the median. A dedicated [Action](../alternative-f-typed-sandbox/examples/live/LocalMedian.kt) used a live model once. It supplied only a [task and input shape](../alternative-f-typed-sandbox/flows/local-median/prompt.txt). The [draft](../alternative-f-typed-sandbox/flows/local-median/program.js) sorted a copy and averaged the middle pair for an even number of customers. The same program ran in a fresh isolate for each input.

| Order counts | Median | Accepted count |
| --- | ---: | ---: |
| 11, 2, 6, 6, 1 | 6 | 2 |
| 10, 3, 8, 1 | 5.5 | 2 |
| 8, 8, 8 | 8 | 0 |
| 4 | 4 | 0 |

[Recorded results](../alternative-f-typed-sandbox/flows/local-median/results.txt) include the program digest. A second independently generated draft also matched all four answers. The host used integer arithmetic on twice the median as an independent oracle. This deliberately duplicates a small computation to check the demo. For a fixed calculation, use ordinary application code. A more general product needs a domain-specific acceptance check.

## The narrow interface

[ValueEvaluator](../alternative-f-typed-sandbox/main/spi/ValueEvaluator.kt) has one operation. The application selects trusted engine code. It receives a program and projected JSON and returns one JSON value. There is no host port. The [sandbox](../alternative-f-typed-sandbox/main/api/ValueSandbox.kt) checks the binding, byte limits and current admission, parses JSON strictly, calls the host assessment and checks release. The caller owns the language/version identifier and the engine binding. Change the identifier if the semantics change. This standalone value route has no automatic evaluator discovery. The [native service route](api-review.md) resolves a separate `CodeModeProvider` from platform services. Registering a provider there gives this evaluator no service access.

A Kotlin application can bind the JavaScript provider once and use it without a model. The sandbox uses the framework's `com.embabel.agent.api.codemode.Assessment`.

```kotlin
val counts = ValueSandbox<Int>(
    ValueEvaluator { source, input -> JavaScriptIsolate.evaluate(source, input).toString() },
    "js-expression/counts/1",
    "Write an arrow function from an array of order counts to an integer.",
    { input, answer ->
        if (input.isArray && answer.isInt && answer.intValue() in 0..input.size())
            Assessment.Supported(answer.intValue())
        else Assessment.Rejected("Count out of range")
    },
)
val supplied = counts.program("orders => orders.filter(n => n > 3).length")
val outcome = counts.run(supplied, "[5,1,8]")
```

For a generated program, use the same configured sandbox in a tool-free Action.

```kotlin
val draft = ValueCodeMode(context).write(counts, "Count customers with more than three orders")
val outcome = counts.run(draft, projectedJson)
```

The sample range check verifies shape and bounds only. The live demo verifies correctness as well. A Java application can use the same constructors, supply a lambda as the [composition root](../providers/LocalMedianDemo.java) does, and call `program`, `write` and `run` directly.

## Trust and failure boundaries

| Choice | Enforced by this implementation | Limit of the claim |
| --- | --- | --- |
| [Integer formulas](../providers/integer/README.md) | Fixed set of checked arithmetic operations, one signed integer input, bounded ASCII source and stack. | Shares the application VM. No imports, services or arbitrary JavaScript. Its separate worker adapter meets the process requirement but refuses a network-isolation requirement. |
| [JavaScript isolate](../providers/javascript-isolate/README.md) | GraalVM Community 25.6.5.1 with `UNTRUSTED`, one active evaluation per loaded class, fresh guest VM and heap, JavaScript only, no host objects, callbacks or host I/O. A checked Java integer leaves the isolate. | Same process. A platform-specific native runtime, trusted extraction path and correct deployment are required. No guaranteed wall deadline or process-wide memory cap. Tested on Temurin 25, macOS ARM64. |
| [Service sandbox](../alternative-f-typed-sandbox/main/api/ProgramContract.kt) | A distinct contract and digest domain require a separate process, worker timeout and host-mediated calls. The application can require further controls. | An advertised capability is a provider claim. Check the actual deployment. A child process alone does not isolate a user’s files or network. |

The value route caps source at 4 KiB and each JSON document at 8 KiB. Custom policies can lower these ceilings. The JavaScript provider also sets 10,000 statements, two CPU seconds, one thread, a 256 MB isolate cap and a 32 MB soft guest heap limit. The [GraalVM sandbox guide](https://www.graalvm.org/latest/security-guide/sandboxing/) explains resource accounting. Removing the required isolate image caused initialization to refuse execution in a separate check. [Provider tests](../providers/javascript-isolate/src/test/java/org/example/codemode/javascript/JavaScriptIsolateTest.java) and [host tests](../alternative-f-typed-sandbox/examples/ValueSandboxTest.kt) exercise different layers.

Trust the provider implementation like any other application dependency. Authenticate the application caller before choosing the projection. Filter the task and prompt contributors too. An integer can carry sensitive facts. Avoid raw guest diagnostics, apply quotas across callers, protect native dependency updates and retain an external worker option when resource exhaustion or process failure is unacceptable. Keep credentials, raw beans, Spring context and the blackboard out of the value path.

## Reproduce

Use JDK 25 and Maven. The first command alone runs nine independent local checks, without Docker, a model or a framework build. Run from `code-mode-prototypes`.

```sh
mvn -f providers/javascript-isolate/pom.xml test
```

To run the optional live Action, first follow the [framework setup](../README.md#build-and-run). Use a trusted executable that reads the task on stdin and writes only JavaScript to stdout. Set `CODE_MODE_AUTHOR` to its absolute path. A live request can incur charges and produce a different answer. The Python 3 launcher reads module and class paths from the two local Maven test reports. Run it only in a trusted build directory with fresh reports.

```sh
mvn -Dtest=ValueSandboxTest test
python3 tools/local-median.py target/median-run
```

Use a new output directory per run. Inspect prompt.txt, program.js and results.txt. No private service data or author credentials belong in those files. For the independently packaged arithmetic adapter, follow [its build instructions](../providers/integer/README.md#build-the-provider-independently).
