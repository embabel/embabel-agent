# The Action selects the service scope and the worker executes the program

The [Action API](api-review.md) requests a program from a model. The
[standalone sandbox](../sandbox/README.md) accepts supplied source without an
agent or model. Both service paths use the [catalog](../services/main/api/ServiceCatalog.kt)
to derive signatures and dispatch calls to managed receivers.

## Execution options

| Requirement | Implementation | Constraint |
| --- | --- | --- |
| Known rule | Typed Action, composite service or script | Changes outside the existing operators require application code. |
| Model chooses calls after each reply | [Default or parallel tool loop](what-changes.md#scripted-tool-loop-results) | Intermediate replies enter the model history. |
| A new calculation over approved reads | [Code mode Action](query-and-services.md) | The application must select an execution provider and check the result. |
| Supplied calculation without services | [Value evaluator](local-execution.md) | Only projected input and the checked value cross the evaluator interface. |
| Supplied program with service calls | [Java sandbox example](../sandbox/examples/java/JavaCodeModeTest.java) | Each invocation binds a new scope and checks current permissions. |

## Registration

The framework [resolves the scope during registration](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/annotation/support/CodeModeScopes.kt).
A method can narrow its agent's scope. The provider builds the caller's current
view at invocation. An unscoped Action must select services explicitly unless
the application enables the [Spring read catalog](api-review.md#spring-service-discovery).

`@EnableCodeModeServices` includes all annotated reads by default. Adding a new
read expands every unscoped Action using that provider. Explicit views expose
approved facts or metadata. Listing agents and Actions grants no invocation rights.
[Tool exposure](api-review.md#tool-exposure) and program access are independent.

## Results and recovery

A typed result can contain invented IDs. The [places example](../sandbox/examples/CodeModeUseCasesTest.kt)
accepts three verified references for a request for five places as a partial result.
The host rejects an invented reference.

The [provider](../sandbox/main/spi/SandboxProvider.kt) handles one attempt.
A synchronous callback can wait for a decision. The contract provides no durable
job storage or mechanism to move a suspended program to another worker.

The [replay test](../sandbox/examples/worker/ReplayTest.kt) checks recorded calls
in order. A missing reply can follow a committed write. In the
[shipment test](qualification.md#one-action-history-entry-two-commits), two calls
created two labels under one Action history entry. With a shipment key the
service committed one label across both calls.

## Language support

The [restricted SpEL program](renewal-results.md#median-evaluation-failure) completed
four reads and failed to calculate the median. JavaScript, SCI and SpEL with
local bindings returned C25. The SpEL variants changed both the prompt and the
evaluator. The results cannot isolate either change.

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
