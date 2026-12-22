# Code mode adds a scoped program request to an Embabel Action

The experimental API lives in `embabel-agent-api`. The sandbox, service adapters
and workers build in `code-mode-prototypes`. The application selects a provider.
The planner sees a registered Action. The generated program selects the service calls.

The [JVM pilot](typed-lisp-pilot.md) also tests an optional typed Lisp default
for read-only services when the application has no sandbox bean. The normal
build instructions below require no interpreter.

## Source

| Component | Implementation |
| --- | --- |
| Action | [Follow-up report](../services/examples/scenarios/FollowUp.kt) and [local replay](query-and-services.md#local-replay) |
| Registration | [Service annotations](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/annotation/CodeModeService.kt), [scope](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/annotation/CodeModeScope.kt) and [scope resolution](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/annotation/support/CodeModeScopes.kt) |
| Invocation | [CodeMode](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/codemode/CodeMode.kt), [selection](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/codemode/CodeModeSelection.kt) and [outcomes](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/codemode/CodeModeOutcome.kt) |
| Provider | [Provider contract](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/codemode/CodeModeProvider.kt) and [Spring discovery](../services/main/spring/EnableCodeModeServices.kt) |
| Draft checks | [Language services, client rules and correction costs](language-services.md), [API](../services/main/api/LanguageServices.kt) and [provider SPI](../services/main/spi/ServiceLanguage.kt) |
| Execution | [Standalone sandbox](../sandbox/README.md), [GraalVM service worker](../providers/javascript-isolate/README.md#service-worker) and [remote worker](../services/remote.md) |

The [branch comparison](https://github.com/embabel/embabel-agent/compare/main...james/feat/code-mode)
shows the changes relative to `main`. The [qualification report](qualification.md)
records the earlier test runs and their scope.

## Build order

Run from the repository root with JDK 21 and Maven 3.9 or later. The JavaScript isolate needs JDK 25. Use a fresh shell without the optional `CODE_MODE_*`
author and Docker settings so the build skips model and remote tests.

```sh
mvn -Dmaven.gitcommitid.skip=true -pl embabel-agent-api -am -DskipTests install
mvn -Dmaven.gitcommitid.skip=true -pl embabel-agent-api -Dtest=CodeModeScopeRegistrationTest,SpringCodeModeProviderTest,OperationContextCodeModeTest,OperationContextCodeModeJavaTest test
cd code-mode-prototypes
mvn clean test
python3 tools/check-qualification.py local
```

Build the framework first. The prototypes depend on the snapshot you just installed. The checker
reads only Surefire XML, so run it right after a successful `mvn clean test`.

## Execution requirements

- Some default tests run JavaScript in a child JVM with your OS permissions. Use synthetic data.
- `CODE_MODE_SANDBOX_SSH` starts Docker workers on a host you name. The worker operator receives the replies the program requests. `CODE_MODE_RENEWAL_REPLAY` also needs it.
- `CODE_MODE_RENEWAL_AUTHOR`, `CODE_MODE_SCENARIO_AUTHOR` and `CODE_MODE_FOLLOW_UP_LOOPS` run a model command and can incur charges.
- `CODE_MODE_MATCHED_PILOT=1`, `CODE_MODE_QUEUE_DRAFTS=1`, `CODE_MODE_CHANGE_PILOT=1` and `CODE_MODE_RECOVERY_PREFETCH=1` enable paid API tests. Leave all four unset for offline runs.
- Writes need an explicit grant. A reported failure can follow a committed effect, so reconcile by business key before a retry.

Read the [security review](hardening.md) before choosing a worker.

## Verification

Run these commands from `code-mode-prototypes`. Leave paid and remote tests disabled.
Run the qualification check before any focused Maven tests replace the reports.

| Check | Command | Evidence |
| --- | --- | --- |
| Access and transactions | `python3 tools/check-qualification.py local` immediately after the full clean test | [Method security](method-security.md), [transaction tests](../services/transactions.md) and [test coverage](qualification.md) |
| Registered Action and two tool loops | `mvn '-Dtest=FollowUpActionTest#local,FollowUpLoopsTest#recorded' test` | [Saved program and call counts](query-and-services.md#results-on-changed-data) |
| Live usage figures | `python3 tools/check-four-way.py` and `python3 tools/test_summarize_pilot.py` | [Four-way benchmark](four-way-pilot.md). These commands read saved records. |
| Application code | `mvn -Dtest=ApplicationLinesTest test` and `python3 tools/count-application-lines.py` | [Service exposure and line counts](application-lines.md) |

## Open questions

| Decision | Recommendation | Evidence |
| --- | --- | --- |
| Provider packaging | Keep runtime dependencies outside the Agent API. | [Dependency direction](delivery-and-release.md) |
| Read scope | Require explicit selection or opt-in Spring discovery. Verify that a method can only narrow an enclosing scope. | [API review](api-review.md) |
| Write support | Limit the first preview to reads. Require reconciliation and idempotency before enabling retries on writes. | [Two commits from one Action](qualification.md#one-action-history-entry-two-commits) |
| Additional capabilities | Evaluate program retention and tracing against an application that requires both. | [Proposals](future-work.md) |
