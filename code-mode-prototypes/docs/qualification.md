# The qualification tests cover Action registration, service access and recovery

Release recommendation. Start the read-only preview work in the [delivery plan](delivery-and-release.md). Keep general write access off. The most important failure survived a successful transaction and an accepted result.

The tables report historical runs. The commands and file links use the current checkout.
Older logs and the CSV retain the original package and trace names. When reproducing
an exact revision, use its [original settings](alternatives.md#running-an-older-example)
and build its matching framework snapshot.

## Language services

The [language service checks](language-services.md#reproduce) cover the Java
and Kotlin APIs, JavaScript and Lisp execution, the in-process LSP example,
transaction rollback and native tool recovery. The `languages` gate requires
both the literal argument check and dynamic host denial. TypeScript and
paid model generation have independent opt-ins. The [results checker](../tools/summarize-language-services.py)
handles both the earlier four-route data and the current three-route panel.

The local `typed-lisp` build with the Graal worker and reference programs
passed 308 tests across 92 suites and skipped 69 optional cases. The
`languages` selection within that run passed 36 tests across nine suites.
The three optional TypeScript tests and paid model run were disabled in
that selection. A separate default build without Lisp passed 31 focused
tests. All 27 Python tests passed.

The [separate live run](language-services.md#what-it-cost) captured 48
model turns across 18 trials. JavaScript ran in a local worker. This
comparison did not qualify an off-machine provider.

## Typed scopes and Spring discovery

The [stock example](api-review.md#method-selection-from-descriptions) asks the same question
twice. The second prompt moved today's stock description to the other method. The live author chose the matching
method both times. The [recorded callbacks](../services/flows/service-intent/trace.txt) came
from two remote Linux workers. Each made one call and the Action returned 17 units in both cases.
A repeat with startup catalog validation used fresh drafts and workers.
The prompts matched the recordings byte for byte. The new programs differed in whitespace
and made the same two choices.

The typed API passed 22 focused framework tests. A clean local prototype run passed 239 tests
across 71 suites with 54 optional cases skipped. The [comparison probes](../tools/comparison/check.py)
reproduced all 39 [recorded results](../services/flows/comparison-results.txt). The [Spring tests](../services/examples/environment/ServiceScanTest.kt)
cover startup validation, both proxy styles, changing scoped targets and the narrower catalog
seen by the author and program. The remote example exercises read selection. It does not
establish that every description will produce the intended program.

## Query and service comparison

[Follow the registered Action and both tool loops](query-and-services.md).
[All five tests passed](../services/flows/follow-up/verification.txt) on the
rebuilt API. The default suite replays the saved program and model responses. Use
`python3 tools/check-qualification.py follow-up` after a clean run of both
follow-up suites with all the demo options enabled. It requires all five tests,
including live model calls and remote workers. The broader live lane doesn't
turn on the extra loop requests.

## Native Action API verification

The live-model tests used JDK 21 and Maven 3.9.9 before the [supervisor fix](#supervisor-and-test-context-verification). The [per-suite results](native-test-results.csv) record the tested revisions and Surefire counts. They omit empty suite containers. Pass counts exclude skips. The runs overlap.

| Run | Passed | Skipped | What ran |
| --- | ---: | ---: | --- |
| Framework integration | 140 | 6 | Selected [metadata](../../embabel-agent-api/src/test/kotlin/com/embabel/agent/api/annotation/support/CodeModeScopeRegistrationTest.kt), [Kotlin](../../embabel-agent-api/src/test/kotlin/com/embabel/agent/api/codemode/OperationContextCodeModeTest.kt), [Java](../../embabel-agent-api/src/test/java/com/embabel/agent/api/codemode/OperationContextCodeModeJavaTest.java), [provider](../../embabel-agent-api/src/test/kotlin/com/embabel/agent/spi/support/SpringCodeModeProviderTest.kt), context and routing tests |
| Local prototype | 226 | 50 | Clean build, 66 suites, local qualification gate. Optional workers and model-backed cases were disabled. |
| Remote-enabled selection | 95 | 0 | 22 suites. Twelve cases use the remote worker. The other cases run on the host or use local workers. |
| Independent integer provider | 10 | 0 | Packaged separately against the updated contract |

Five fresh model drafts ran on off-machine Linux workers. See the [captured JavaScript](native-review.md#remote-tests).

- The [agent default](../services/examples/environment/InvestigationTest.kt) used seven functions. The delegated classifier used a scripted response.
- [Triage](../services/examples/environment/ScopedInvestigationTest.kt) ran twice. The annotation and per-call selection produced byte-identical prompts. The drafts differed only in semicolons. Separate workers made the same five host calls in order and returned the same tier, status and support handoff.
- The [transactional Action](../services/examples/environment/FluentTransactionTest.kt) generated JavaScript outside the transaction. Both calls went through host Spring proxies. Rolling back the outer transaction left zero discount, ledger and marker rows. [Worker-loss controls](../services/examples/aop/TransactionalRenewalTest.kt) test the adapter separately.
- [Refund SQL](../services/examples/scenarios/RefundInvestigationTest.kt) returned C17 with 150 cents and C39 with 100 cents in that order. The local recorded control returned the same result.

### Supervisor and test context verification

The [identity check](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/codemode/CodeModeProvider.kt) now includes the built-in annotated supervisor's direct children. The table reports tests run after that change.

| Run | Passed | Skipped | Evidence |
| --- | ---: | ---: | --- |
| Framework follow-up | 162 | 6 | Includes [10 registration tests](../../embabel-agent-api/src/test/kotlin/com/embabel/agent/api/annotation/support/CodeModeScopeRegistrationTest.kt), [four Kotlin entry-point tests](../../embabel-agent-api/src/test/kotlin/com/embabel/agent/api/codemode/OperationContextCodeModeTest.kt), [two Java tests](../../embabel-agent-api/src/test/java/com/embabel/agent/api/codemode/OperationContextCodeModeJavaTest.java) and three existing supervisor suites. |
| Native follow-up | 39 | 0 | Seven prototype suites against the updated framework JAR, including five off-machine cases with scripted drafts. |

The supervisor test used a scripted planner and a recording provider. It observed `catalog.find` on the tool Action and `catalog.check` on the goal. A different agent's same-named child and a duplicate membership were both refused. The Java fixture called a registered Action without Spring. The separate remote controls exercised ordinary Actions against the Spring service provider. They did not run the supervisor remotely.

To rerun the follow-up, use the matching checkout and dependencies. From the repository root, with the [remote worker configured](../services/remote.md#reproduce-on-another-machine) and the author variables unset, run the following commands. The recorded run reused the compiled prototype classes with `surefire:test`. Use `test` below for a fresh checkout.

```sh
mvn -f embabel-agent-api/pom.xml \
  '-Dtest=CodeModeScopeRegistrationTest,SpringCodeModeProviderTest,AgentMetadataReader*Test,OperationContextTest,DefaultActionMethodManagerTest,SpringContextPlatformServicesTest,MultiTransformationActionTest,StateActionMethodManagerTest,ActionMethodArgumentResolverTest,AgentMetadataReader*Tests,*AgentMetadata*Test,FromClassAndMethodMethodDefinedOperationNameGeneratorTest,RoutingVia*Test,TriggerAnnotationTest,IsStateTypeTest,OperationContextCodeModeTest,OperationContextCodeModeJavaTest,SupervisorToolProgressionTest,SupervisorWith2Test,TypedSupervisorExampleTest' \
  -Dspotbugs.skip=true -Djacoco.skip=true install
mvn -f code-mode-prototypes/pom.xml '-Dtest=InvestigationTest,ScopedInvestigationTest,FluentTransactionTest,DeclaredScopeTest,JavaInvocationTest,CallerActionTest,ProgrammingEnvironmentPolicyTest' test
```

### Reproduce the native runs

The [per-suite results](native-test-results.csv) retain the original test names. The commands below use the current example names. They include the original framework entry-point tests and enable the live refund case alongside the other remote examples. The CSV marks remote cases by the worker that each test exercised. A test may also contain local controls. The column counts test cases. Each case can launch multiple workers.

Use JDK 21 and Maven 3.9. Run the [framework build](../README.md#build-and-run) from the same checkout first. The examples below omit the local cache settings. The recorded runs used an isolated Maven repository backed by a prefilled dependency cache. Set `-Dmaven.gitcommitid.skip=true` if the build cannot read Git metadata.

From the repository root, run the selected framework tests and the local prototype. Leave the optional author and worker variables unset. Each module writes its own `target/surefire-reports/TEST-*.xml`. Keep the local reports before rerunning a subset.

```sh
mvn -f embabel-agent-api/pom.xml \
  '-Dtest=CodeModeScopeRegistrationTest,SpringCodeModeProviderTest,AgentMetadataReader*Test,OperationContextTest,DefaultActionMethodManagerTest,SpringContextPlatformServicesTest,MultiTransformationActionTest,StateActionMethodManagerTest,ActionMethodArgumentResolverTest,AgentMetadataReader*Tests,*AgentMetadata*Test,FromClassAndMethodMethodDefinedOperationNameGeneratorTest,RoutingVia*Test,TriggerAnnotationTest,IsStateTypeTest,OperationContextCodeModeTest,OperationContextCodeModeJavaTest' \
  -Dspotbugs.skip=true -Djacoco.skip=true install
cd code-mode-prototypes
mvn clean test
python3 tools/check-qualification.py local
```

For the remote selection, use the [Docker worker instructions](../services/remote.md#reproduce-on-another-machine). Set `CODE_MODE_SANDBOX_SSH` and the worker image. Set `CODE_MODE_ENV_AUTHOR` and `CODE_MODE_SCENARIO_AUTHOR` to trusted executables that read the prompt from stdin and return JavaScript on stdout. Keep model credentials on the author host. With the local build above still in place, run from `code-mode-prototypes/`.

```sh
mvn '-Dtest=CallerActionTest,ScopedInvestigationTest,InvestigationTest,FluentTransactionTest,ProgrammingEnvironmentPolicyTest,JavaInvocationTest,ServiceCatalogTest,ServiceOptInTest,InvocationTest,WriteGrantTest,LanguageAdmissionTest,ArgumentSecurityTest,ResultSecurityTest,WriteAuthorizationTest,ServicePolicyParityTest,QueryBeanTest,CallerDispatchTest,CallerDispatchLifecycleTest,TransactionalRenewalTest,MethodSecurityIntegrationTest,DeclaredScopeTest,RefundInvestigationTest' surefire:test
cmp target/live-triage/prompt.txt target/live-declared-triage/prompt.txt
```

Compare the adjacent `program.js` files and the host assertions in [ScopedInvestigationTest](../services/examples/environment/ScopedInvestigationTest.kt). A new model run can produce different programs or fail an assertion. These fixtures use synthetic data. They do not measure general model accuracy. The [independent provider build](../providers/integer/README.md#build-the-provider-independently) writes results to `providers/integer/target/surefire-reports/`. The provider compiles against the prototype JAR with transitive dependencies excluded. Its test host also needs the matching Agent API.

## Earlier sandbox evidence

The results below predate the [native Action API](api-review.md). They describe the revisions listed in [Builds and scope](#builds-and-scope). Treat the Agent 1.5.5 run as historical evidence. The new examples require the matching `embabel-agent-api` from this branch.

## One Action history entry, two commits

[ShipmentRetryTest](../services/examples/aop/ShipmentRetryTest.kt) runs a real annotated Action through Embabel's test platform. A scripted author supplies the same JavaScript twice. The Action calls a write-only label service through a Spring transaction with a one-call budget. After the first call commits, the Action throws a transient preview error. The framework retries the Action. The experiment does not enable a sandbox retry.

| Result measured on the host | Insert every time | Unique shipment key and prior-result lookup |
| --- | ---: | ---: |
| Author calls | 2 | 2 |
| Service dispatches | 2 | 2 |
| Label numbers returned | 1, 2 | 1, 1 |
| Committed rows | 2 | 1 |
| Action history entries | 1 | 1 |

The same assertions passed in a local child JVM and across two distinct remote workers per variant. [The Action retry template surrounds execution](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/core/support/AbstractAgentProcess.kt#L635-L668) and records history afterward. A receipt covers a single attempt. `maxCalls = 1` cannot protect a later attempt. This experiment covers sequential retries. Concurrent contenders, restart, payload conflicts and duplicate event publication remain open.

Use [single-attempt Action policy](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/annotation/support/DefaultActionQosProvider.kt#L46-L68) where automatic repeats are inappropriate. Preserve an application operation key outside the program. On ambiguous completion, reconcile it with the system of record before repeating an effect.

## Three fresh programs, eleven remote workers

One invocation of a [test author adapter](../sandbox/examples/live/LiveAuthor.kt) per scenario sent a synthetic task and signatures to a model at test time. The adapter invoked the configured executable through stdin, captured JavaScript from stdout and allowed a single draft. Each retained program then ran in fresh Docker containers on a separate Linux x64 host over SSH. The [scenario harness](../services/examples/scenarios/ScenarioProof.kt) checks distinct worker IDs, linked source hashes, Spring proxy calls and host receipts. The programs did not receive Spring objects. Worker IDs in the traces are ephemeral.

| Application request | Observed behavior | Review artifacts |
| --- | --- | --- |
| [Allocate a payout](../services/examples/scenarios/SplitPayoutTest.kt) | Four workers handled a rounding tie, insufficient funds, a zero share and an exception after two updates. | [Prompt](../services/flows/payout.prompt.txt) · [Generated source](../services/flows/qualification/payout.js) · [Trace](../services/flows/qualification/payout.txt) |
| [Find step-free venues](../services/examples/scenarios/TripperTest.kt) | An unknown entrance yielded a partial result. Fresh evidence produced a complete result. A tighter limit produced an empty set. A failed lookup yielded no result. | [Prompt](../services/flows/tripper.prompt.txt) · [Generated source](../services/flows/qualification/tripper.js) · [Trace](../services/flows/qualification/tripper.txt) |
| [Hold stock and book shipment](../services/examples/scenarios/FulfillmentTest.kt) | Three simulated carrier outcomes. A verified decline was a valid result. A failed reply left a booking and a stock hold. Host lookup recovered the booking when it became available. | [Prompt](../services/flows/fulfillment.prompt.txt) · [Generated source](../services/flows/fulfillment.js) · [Trace](../services/flows/qualification/fulfillment.txt) |

The payout service uses H2 on the host. Each case starts with 800 cents in the pool and zero for each recipient. Calls enter a Spring AOP proxy. The host checks the proposed shares and ordered postings against the request before accepting the result.

| Request in cents | Posting attempts | Final pool | East | West | Outcome |
| --- | ---: | ---: | ---: | ---: | --- |
| 537 at 50% east | 3 | 263 | 269 | 268 | Accepted |
| 901 at 70% east | 0 | 800 | 0 | 0 | Accepted, insufficient funds |
| 101 at 0% east | 2 | 699 | 0 | 101 | Accepted |
| 537 at 50%, throw after east update | 2 | 800 | 0 | 0 | Failed, both updates rolled back |

An [earlier independent draft](../services/flows/payout.js) produced [the same balances](../services/flows/payout_remote-live.txt) and is the offline fixture. It had a different source hash. The fulfillment author returned the same bytes as the existing fixture. Matching a few examples does not establish general correctness or exactly-once behavior.

## Failures and fixes

| Observed failure or missing case | Behavior on the review branch | Regression evidence |
| --- | --- | --- |
| The fluent and saved paths allowed stock to fall from 10 to 9 inside a Spring read-only caller. | A writable environment is refused before fluent generation and again on execution. Read paths still work. Java cannot change the lazy wrapper's required controls by mutating its argument array. | [Read-only caller](../services/examples/aop/ReadOnlyHostTest.kt) · [Java controls](../services/examples/java/SpringControlSnapshotTest.java) |
| A terminated worker could still trigger a write when the application grant returned. A cancelled transport future could lose evidence. | The host closes pending checks, tests liveness immediately before proxy dispatch and releases pending replies before provider cleanup. A lost transport leaves an indeterminate result. Work that has entered the service may continue. | [Service grant race](../services/examples/ServiceDisconnectTest.kt) · [Provider lifecycle](../sandbox/examples/worker/ProviderFailureTest.kt) |
| A packing constructor changed three units to six. A JSON decimal could round before the host compared it to a Double. | The host validates reconstructed fields before dispatch, preserves numeric values during parsing and distinguishes input refusal from errors after entering the receiver. A Java assessment returning null now fails the attempt. | [Inventory batches](../services/examples/InventoryBatchTest.kt) · [Java projection and decisions](../services/examples/java/JavaProjectionFailureTest.java) |
| Mutable inputs changed assessment evidence. Unsupported nested Java nullability could be advertised. | Assessment sees a reconstruction of the declared projection. Java records and Kotlin DTOs must have pure constructors and accessors. Wire conversion cannot recover precision lost inside JavaScript. | [Java invoices](../services/examples/java/JavaInvoiceTest.java) · [Conversion](../services/main/api/WireType.kt) |
| A write-only receiver needed a dummy read. | `ServiceCatalog.of(printer)` exposes zero functions. A specific grant enables the annotated write. The host still requires an assessment. | [Opt-in rules](../services/examples/ServiceOptInTest.kt) · [Label Action](../services/examples/aop/ShipmentRetryTest.kt) |
| Exact settlement lost cents, invalid text reached an evaluator and missing Java decisions escaped. | Optional versioned `ValueProjection` checks the projected JSON before evaluation. Host parsing preserves decimal scale. Input checks receive a private copy. The evaluator owns numeric behavior and resource controls. | [Decimal settlement](../sandbox/examples/ValueReconciliationTest.kt) · [Java replenishment](../sandbox/examples/java/JavaValueSandboxTest.java) |

## Builds and scope

These runs used the Agent snapshot before the native Action API. The API and its required upstream modules were installed into a scratch Maven repository with their tests skipped. Prototype tests were run separately with automatic Surefire reruns disabled. The snapshot build still uses Skills 1.5.5 for the experimental script bridge. The host was macOS ARM64. The live author was a separate model process in an empty directory for each synthetic request. These are overlapping runs. Do not sum their counts.

| Build and test selection | Passed | Skipped | What ran |
| --- | ---: | ---: | --- |
| JDK 21, initial snapshot | 209 | 20 | Clean full prototype suite including remote parity, Spring advice, transaction failures, retries and the three live scenarios above. |
| JDK 25, same snapshot | 190 | 39 | Clean local prototype suite. Separately the JavaScript isolate passed 9 of 9. A fresh model-written median ran on four datasets and returned 2, 2, 0 and 0. |
| JDK 21, same source with [Agent 1.5.5](https://github.com/embabel/embabel-agent/tree/v1.5.5) | 190 | 39 | Scratch build with the tagged root POM and prototype parent set to 1.5.5. The test classpath used the released API and Skills JARs. |
| JDK 21, binary compatibility | 45 | 6 | Thirteen test classes compiled against an earlier API ran with the replacement JAR. The initial snapshot produced one `NoSuchMethodError` on Kotlin's internal catalog default method. Restoring the overload fixed the same precompiled tests. |
| JDK 21, snapshot after the overload fix | 190 | 39 | Clean local prototype suite after the overload fix. |
| JDK 21, focused integration check | 41 | 0 | Eight suites covering the service grant race, Java decisions, opt-in rules, payout with a new live draft, service parity, transactions, environment selection and remote worker loss. |
| JDK 21, separate integer build | 10 | 0 | Four evaluator tests and six worker tests using an installed prototype JAR. The production SPI still needs extraction. |

All successful runs had zero errors and failures. The live lane's 20 skips were separately gated renewal-language, replay and other author experiments, including SpEL and SCI. Local runs also skipped remote tests. The runs excluded the full framework suite, Windows CI, external security review, production databases and artifact promotion.

## Reproduce and reject incomplete evidence

Start with JDK 21 and the project's Maven repositories. Build the framework from the same checkout, even if another snapshot with the same version is already installed. The prototype report checker reads only the prototype's Surefire reports. Run the framework tests separately to check registration and [Spring provider selection](../../embabel-agent-api/src/test/kotlin/com/embabel/agent/spi/support/SpringCodeModeProviderTest.kt). Use a scratch Maven repository for staging and `-Dmaven.gitcommitid.skip=true` when the metadata plugin cannot read Git metadata.

```sh
mvn -pl embabel-agent-api -am -DskipTests install
cd code-mode-prototypes
mvn clean test && python3 tools/check-qualification.py local
```

For an approved remote host, follow [the Docker setup](../services/remote.md#reproduce-on-another-machine). Set `CODE_MODE_SANDBOX_SSH` and the required image or runtime settings in the test environment. Leave author variables unset for recorded programs. The live lane also needs `CODE_MODE_SCENARIO_AUTHOR` pointing to a trusted executable accepting a prompt on stdin and emitting JavaScript source on stdout.

```sh
mvn clean test && python3 tools/check-qualification.py remote
# With CODE_MODE_SCENARIO_AUTHOR configured, run a fresh qualification.
mvn clean test && python3 tools/check-qualification.py live
```

For a focused check of the current native call path, run the following cases. `CODE_MODE_SANDBOX_SSH` enables the remote cases. `CODE_MODE_ENV_AUTHOR` selects a live author for the remote environment examples. Without that executable the same examples use scripted drafts.

```sh
mvn -Dtest=JavaInvocationTest,DeclaredScopeTest,InvestigationTest,ScopedInvestigationTest,FluentTransactionTest test
```

The earlier focused integration run used this selection with `CODE_MODE_SANDBOX_SSH` and `CODE_MODE_SCENARIO_AUTHOR` set.

```sh
mvn clean -Dtest=ServiceDisconnectTest,JavaProjectionFailureTest,ServiceOptInTest,SplitPayoutTest,ServicePolicyParityTest,TransactionPolicyTest,ProgrammingEnvironmentPolicyTest,RemoteProviderTest test
```

The [report checker](../tools/check-qualification.py) is a companion to a successful clean Maven run. It verifies required suite counts, skipped cases, failures and reruns. It rejected local-only reports when asked to qualify remote execution. It cannot attest to worker placement or authenticate a model. Review the linked source, provider configuration, trace and host assertions together. Reproduce the [separate integer provider](../providers/integer/README.md) and [JDK 25 isolate](local-execution.md#reproduce) in their own builds.
