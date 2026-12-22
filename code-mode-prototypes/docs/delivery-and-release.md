# The proposed release separates the Agent API from execution providers

This branch adds an experimental `OperationContext.codeMode()` API and `CodeModeProvider` SPI to [embabel-agent-api](../../embabel-agent-api/). The [service integration](../services/) and [standalone sandbox](../sandbox/) still build outside the reactor, with installation and deployment disabled by default. Neither the native API nor those implementations have been released.

The proposed preview requires explicit opt-in and focuses on read-only service programs. Keep data-only evaluation in the contract tests. Keep the existing Agent starter unchanged. Decide separately whether to support writes.

The [evidence and reproduction guide](qualification.md) covers release checks. The [application walkthrough](api-review.md) shows Java and Kotlin. The [team review](team-review.md) summarizes the decisions.

## Proposed distributions

A developer can ask an Action to compute something the developer did not preprogram, using only an application-defined vocabulary. In a travel agent, that might mean finding accessible venues inside a changing walking limit. The developer should be able to replace the worker without rewriting the Action. A developer with an existing program should be able to use the sandbox without an LLM or Agent process.

| Proposed distribution | First supported job | Boundary |
| --- | --- | --- |
| Data-only tests | Exercise the evaluator contract with a plain JVM application | Keep the integer evaluator as a fixture. A published formula engine requires its own use case and maintainer. |
| Read-only code mode | Generate a program for selected service reads, check it before execution and assess the typed report | Evaluate a limited in-JVM Lisp default for an opt-in installation. Require a redistributable artifact, a patch owner and a clean consumer build. Qualify each external worker separately. |
| Standalone sandbox | Supply or retain an exact program, bind fresh input and authority for each run | No right to reuse an old grant. Recheck language, contract, current policy, limits and result. Changing business semantics requires a new contract version. |
| Later previews | Transactional writes, JavaScript isolates, additional languages | Version and qualify each separately. The JDK 25 [in-process evaluator](../providers/javascript-isolate/README.md) accepts data only. The separate [service worker](../providers/javascript-isolate/README.md#service-worker) supports callbacks. SpEL and SCI have narrower experimental contracts. |

Java and Kotlin Actions call `context.codeMode()` directly. At registration, the framework records the effective `@CodeModeScope` on each Action. A class declaration supplies the default and the maximum. An Action may select a subset or declare its own scope when the class has none. The [opt-in Spring scan](api-review.md#spring-service-discovery) defaults to all annotated reads. With a manual catalog, an undeclared Action must select its operations or call `withAllApproved()`. The Spring scan shares one read catalog. Service authorization runs on each callback. Use a caller-specific provider to restrict which descriptions reach the model. The service provider filters host bindings as well as model instructions. Selecting operations cannot grant a write or execute an Action from the metadata lists. Each provider is trusted application code. Before qualifying another provider, test that its author prompt, linked functions and host callbacks all respect the same selection.

Decisions for the first review

1. Review the [language services API and SPI](language-services.md) alongside the data-only and callback-capable contracts. Require evidence that every installed language profile can reject incompatible drafts and execution targets. Keep remote and optional profiles independent of the first JVM read preview.
2. Keep `createObject` for accepted reads. Require `run` and a host assessment for consequential answers and every write. Preserve the existing narrowing behavior of repeated `withServices` calls, including the grants on selected receivers.
3. Approve the first two consumer fixtures, a plain-JVM Java application and a Kotlin Spring Action. Use the [Tripper scenario](../services/examples/scenarios/TripperTest.kt) as a candidate for a downstream integration test. The fixture alone cannot establish compatibility with the Tripper application.

## Packaging and dependency direction

The branch places the entry point, scope metadata, assessment and receipt types, and provider SPI in `embabel-agent-api`. Agent API has no dependency on a sandbox engine. The example implementations compile into [one prototype JAR](../pom.xml) against the matching Agent API. The packaging below is a proposal. Verify the intended dependency direction in separate Maven builds before designating a public API as stable.

| Proposed deliverable in Agent | Depends on | Owner and responsibility |
| --- | --- | --- |
| `embabel-agent-sandbox-spi` | JDK 21 and minimal language runtime only | Runtime maintainers own shared control types, language identifiers, provider profiles, attempts, host port, handle, terminal outcomes and the separate value evaluator. Exclude Agent, Spring, Jackson, logging fixtures and engines. |
| `embabel-agent-sandbox` | SPI and host codecs | Runtime maintainers own the public program, contracts, policies, outcome, receipts, data projection, call scheduling and result assessment. The provider may request calls. Only the host binds them. |
| `embabel-agent-code-mode` | Sandbox and Agent API | Implement the framework's `CodeModeProvider` SPI. Own runtime authoring, per-invocation programming environments, catalog projection, the language services API and its provider SPI. Keep compiler and LSP dependencies in adapters. Keep the older script adapter in an optional integration to avoid a dependency cycle. |
| `embabel-agent-code-mode-spring`, auto-configuration and dedicated starter | Code mode plus the selected Spring facilities | Spring integration maintainers own proxy discovery, transaction coordination, explicit configuration and application overrides. Follow the [JDBC starter precedent](../../embabel-agent-starters/embabel-agent-starter-jdbc/pom.xml). No automatic selection by classpath order. |
| Sandbox contract tests and Agent test support | Published public APIs and test fixtures | Runtime and provider maintainers share a versioned provider test kit. Keep model stubs, H2, runtime authors and example workers outside production JARs. |

Keep the Docker example as an operator recipe. Operators control images, runtime downloads, egress and patching of their deployments. Any shipped adapter still needs a maintainer and a security update process.

Implementation repositories own each runtime, native dependencies or worker image, transport, packaging, patch policy and operations. A provider must compile against the SPI alone. Pin tested versions in a compatibility matrix. The Agent BOM should manage the framework modules and may recommend compatible provider versions without pulling engines into ordinary apps. The [integer](../providers/integer/pom.xml) and [isolate](../providers/javascript-isolate/pom.xml) projects are independent builds in this checkout. Neither proves a released SPI dependency or a separate repository yet.

### Extraction blockers

- The current [service catalog](../services/main/api/ServiceCatalog.kt) uses Spring even for explicit instances. Split method description from Spring proxy resolution and context discovery. A plain-JVM consumer must start without Spring on its classpath.
- Kotlin `internal` currently connects admission, linking, authoring, guarded dispatch and [Spring completion](../services/main/spring/TransactionalServiceSandbox.kt). Replace those cross-module calls with narrowly scoped composition or keep inseparable host logic in one module. Preserve the last dispatch check and receipts. Do not make arbitrary successful outcomes constructible just to compile.
- Keep `FlowLog`, example worker classes and the pinned Skills 1.5.5 bridge out of the published core. Verify the [architecture rules](../../embabel-agent-api/src/test/kotlin/architecture/ArchitectureRules.kt) deliberately. The [API build](../../embabel-agent-api/pom.xml) excludes architecture checks by default.
- The standalone sandbox currently uses shared assessment and receipt types from Agent API. Before promising a standalone artifact without Agent dependencies, move those shared contracts to an independently consumable module and verify a clean consumer build. Keep the framework entry point distinct from the prototypes' lower-level authoring helpers when naming public classes.

## Delivery sequence

These are proposed review windows beginning after scope approval. Each row can stop independently. Dates move when a gate fails. The current parent is `1.5.6-SNAPSHOT`. No stable release number or owner assignment has been reserved.

| Window | Accountable role and change | Required evidence before proceeding |
| --- | --- | --- |
| Days 1–2 | Agent API lead records API decisions and supported job boundaries. Runtime lead records provider and language versioning. | Signed-off examples in both languages. Agree on status meanings, payload limits, selector rules, version changes, privacy requirements and unsupported contexts. Record who will maintain the first provider. |
| Week 1 | Runtime lead extracts SPI, standalone host and test kit into the [reactor](../../pom.xml) and [BOM](../../embabel-agent-dependencies/pom.xml). | Build with Temurin 21 on Ubuntu and Windows. Compile a provider from a separate project against the staged SPI only. Compile a plain consumer without transitive Agent, Spring, model, engine or test dependencies. Compare public signatures and run an older compiled consumer. |
| Week 2 | Agent and Spring leads package the authoring integration, Spring adapter, starter and documentation. Provider lead tests the candidate read-only runtime separately. | Verify registration, scope inheritance and narrowing, provider isolation and absence, ambiguous configuration, Java records, Kotlin data classes, AOP, authorization, cancellation, retained programs, read-only callers and draft rejection before dispatch. Verify remote parity separately for profiles offering it. |
| Week 3 | Release manager stages an opt-in preview. Two app owners try a calculation and an investigation in sample apps. | Resolve each artifact from the staging repository in an empty Maven cache. Exercise the downstream guide, examples and a Tripper integration. Capture cost, model calls, latency, queue saturation, refusal and unknown-effect rates. Demonstrate disablement and return to the previous BOM. |
| Week 4 or later | Agent, runtime and provider owners review the read-only candidate with the security reviewer. | Publish the supported matrix, migration notes and operational runbook. Require successful mandatory lanes on the exact candidate, a clean upgrade and rollback rehearsal, and an owner for incident response. Defer any provider that fails its own checks. |
| Separate track | Spring and application owners propose write support after a review of the effects model. | Pass the additional write gates below, including a real target database and a crash/restart rehearsal. Do not delay the read-only delivery to include writes. |

### Preview criteria

Use the [scripted renewal test](what-changes.md#scripted-tool-loop-results) to check call sequences.
Use the [four-way benchmark](four-way-pilot.md) to compare fresh model requests. Give each approach the same new requests, reads and result contract.
Count changes to application code, grants and validators separately from initial
setup. A team may reasonably prefer code mode if it supports more new requests
without a deployment at comparable quality and acceptable cost. Give typed
criteria, parallel calls and existing tools full credit where they already do
that. Record which intermediate data reached the model and the worker. First
test at the approved limits. Require an explicit policy change for larger inputs.
Gate any release on authorization, isolation and recovery evidence.

### Provider conformance

Before qualifying a second `CodeModeProvider`, publish a reusable test suite for authoring and dispatch. Use the [service catalog scope tests](../services/examples/environment/DeclaredScopeTest.kt) as a starting point. Check that a narrower Action hides excluded operations from the model and the worker, that the host refuses calls to them, that `withAllApproved()` cannot restore them and that a declared write still needs current approval. Run a deliberately nonconforming provider as a negative control. The recording provider in the framework tests verifies dispatch only.

## Release procedure

1. Pull requests. Extend the existing [Build workflow](../../.github/workflows/maven.yml) with deterministic module tests, a consumer matrix, a dependency check and source/binary compatibility checks. Require ordinary reactor tests and explicit sandbox checks. No remote credentials or live model required in PR jobs. Never run unreviewed PR code in the credentialed lane.
2. Protected integration for a remote provider. On a reviewed revision, provision a disposable worker, pin the image and run the remote and live checks in [the qualification guide](qualification.md). Also test concurrency ceilings, abandoned workers, cleanup, data egress rules and actual OS controls. Archive sanitized evidence with revision, JDK, image digest and provider version. Missing required tests block that lane. A newer draft cannot erase the failure of a previous draft.
3. Snapshots. Gate the [snapshot deployment](../../.github/workflows/deploy-snapshots.yml) on the same tested commit, including manual dispatch. Deployment currently skips tests. Publish framework artifacts first, then build independent providers against the staged SPI. Verify downstream checks explicitly. A dispatch event alone proves no consumer passed.
4. Candidate. Freeze the SPI, tag the reviewed source following project conventions and stage signed artifacts, sources, API docs, checksums, licenses, dependency inventory and release notes. Verify signatures and run the consumer matrix against the staged artifacts. Run the current and previous supported providers against the new host. Test an old retained program under new policy, including explicit refusal for an incompatible version.
5. Promotion. The release maintainer confirms the project's stable publication procedure before using it. Promote the tested artifacts unchanged to the project's release channel. Publish the BOM, supported provider combinations, Java and Kotlin quickstarts and migration notes together. Keep the preview out of the default starter. The stable promotion workflow remains unverified in this checkout.

Keep compatible additions additive. Changing operation meaning, wire shape, effect, language ABI, numeric interpretation or default access must trigger a compatibility review and explicit versioning. Refuse incompatible retained programs and let the application decide whether to re-author. Document deprecations and a replacement before removing any supported method. Include Kotlin default arguments and Java overloads in binary compatibility tests.

## Security and write gates

Before supporting any worker the provider owner must demonstrate the advertised execution location, resource limits, filesystem and network controls, identity separation, cleanup and transport integrity on every supported platform. A profile is a declaration. The prototype trusts the provider and remote operator. Test approved input and output projections, current grants, a changing principal and tenant isolation across pooled runs. Use synthetic fixtures. No automatic access to Spring context, blackboard, tools, model credentials or raw host exceptions.

Before supporting writes require all of the following.

- A trusted operation ID survives Action retries, process restart and redelivery. The service binds it to tenant, caller, operation and payload, enforces uniqueness atomically and can return the previous outcome. Test concurrent duplicates and the same ID with changed arguments. A model-selected ID or a per-run call count cannot supply this guarantee.
- Test a second failed callback, remote loss, revocation while waiting, failed assessment, outer rollback and exceptions on each side of commit. Check durable records and published events independently. Use an application transaction for enlisted data and an outbox or explicit reconciliation for external publication. Test a real database, isolation level, lock deadline and pool pressure. A Spring read-only flag cannot police a mislabelled method.
- Retain per-attempt evidence across Action retries. Use a single-attempt Action where appropriate. On a possible effect without a durable answer, stop automatic retry and reconcile by business ID. Verify that losing the host after commit and before reply can be recovered. The present transaction wrapper cannot cover independent transactions, arbitrary network calls, reactive context switches or background work.

## Rollout and recovery

Start with a single allowlisted application and synthetic data. Enable reviewed read-only services for a small cohort. Expand only after reviewing a normal operating window against the application's latency, resource and error budgets. Track counts by provider, language and status, attempt duration, calls per attempt, pending callbacks, refused grants, transaction duration and outstanding reconciliations. Keep identifiers in restricted traces. Do not log raw prompts, source, arguments or returned records by default.

Stop rollout immediately on unauthorized dispatch or disclosure, unexpected acceptance, cross-request state, an unaccounted write or an unverified provider change. Pause admissions and remove write grants, stop workers with bounded cleanup, retain receipts and reconcile possible effects before replay. Disable the integration or restore the last tested BOM and matching provider. Reject incompatible saved programs. Account for published events and external effects separately. Reopen only after a regression test and an owner-reviewed recovery record.
