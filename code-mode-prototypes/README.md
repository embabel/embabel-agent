# Embabel code mode prototype

**Release review** · [Native API findings and follow-up](docs/native-review.md) · [Delivery plan and decision gates](docs/delivery-and-release.md) · [Test evidence and reproduction](docs/qualification.md)

**Team review** · [Start here — decisions, security and demos](docs/team-review.md) · [Kotlin and Java API](docs/api-review.md) · [Runtime and SPIs](docs/architecture.md) · [Remote renewal results](docs/renewal-results.md)

**Hardening review** · [Policy boundaries, write evidence and local/remote tests](docs/hardening.md) · [Spring method, argument and result authorization](docs/method-security.md)

**Query example** · [Model-written SQL and Cypher through Spring beans](docs/query-beans.md)

**Local calculation** · [Run JavaScript in an isolated guest VM or use bounded integer formulas](docs/local-execution.md)

An Action can ask a model to write a small program against selected application services.
The program runs in a worker. The host checks each call against the current catalog, invokes
the managed receiver, and checks the result before handing a typed value back to the Action.
The [framework API](../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/codemode) now builds in the reactor. The example adapters and workers in this directory still build separately with deployment disabled.

Start with [the Action API](alternative-g-service-catalog/README.md) or the
[standalone execution contract](alternative-f-typed-sandbox/README.md).
The [renewal comparison](alternative-g-service-catalog/examples/languages/RenewalComparison.kt)
uses a single Action, three read methods and three different requests. The language adapter
supplies author instructions, validates the calling convention and links the worker source.
A [provider](alternative-f-typed-sandbox/main/spi/SandboxProvider.kt) advertises one versioned
language ID. Selecting a different language requires a matching provider.

## What to review

1. **Application API**. [Declare the scope](docs/api-review.md#declare-a-scope-once) on the agent or Action, or select it per invocation. Writes require an explicit grant and a business check.
2. **Provider API** — Can `ServiceLanguage` and `SandboxProvider` evolve independently? Try the same Action with a different worker. The sandbox also supports supplied and retained programs without a model.
3. **Evidence** — Compare the [failed SpEL median](alternative-g-service-catalog/flows/renewals/spel/median/) with [SCI](alternative-g-service-catalog/flows/renewals/clj/median/) and [SpEL with local bindings](alternative-g-service-catalog/flows/renewals/spel-locals/median/). All reached the same host services.

This branch combines the three experiments. Review the [shared runtime and JavaScript](https://github.com/embabel/embabel-agent/tree/james/feat/code-mode-runtime/code-mode-prototypes) first.
The [SpEL change](https://github.com/embabel/embabel-agent/compare/james/feat/code-mode-runtime...james/feat/code-mode-spel)
and [SCI change](https://github.com/embabel/embabel-agent/compare/james/feat/code-mode-runtime...james/feat/code-mode-sci)
each build on that earlier base. For native integration use this branch and its matching Agent API.

## Build and run

Use the repository's Maven setup and JDK 21 or 25. The optional JavaScript isolate needs JDK 25. First build the framework dependencies from
the repository root on this branch, even if you have an earlier snapshot with the same version. The prototype POM
also uses the published 1.5.5 skills interfaces. It inherits the build parent from the root POM.

```sh
mvn -pl embabel-agent-api -am -DskipTests install
mvn -pl embabel-agent-api -Dtest=CodeModeScopeRegistrationTest,SpringCodeModeProviderTest,OperationContextCodeModeTest,OperationContextCodeModeJavaTest test
cd code-mode-prototypes
mvn test
```

If Maven reports missing `CodeModeRequest` or `Receipt`, check the installed `embabel-agent-api` JAR for `com/embabel/agent/spi/codemode/CodeModeRequest.class` and `com/embabel/agent/api/codemode/Receipt.class`. Rebuild the framework and examples in the same local Maven repository. A snapshot version alone cannot identify the revision.

The default suite needs no model, remote machine or credentials. Some tests run JavaScript
in a local child JVM with the host account's permissions. Use synthetic fixtures. Remote
and live tests skip unless explicitly enabled. See [remote Docker setup](alternative-g-service-catalog/README.md#reproduce-on-another-machine).

## Reproduce the JavaScript comparison

From this directory, configure the remote host and a preinstalled compatible Node image.
Set `G_RENEWAL_AUTHOR` to the absolute path of a trusted executable. The test starts it in
an empty directory, writes one synthetic prompt to stdin, and reads only source from stdout.
A nonzero exit, malformed reply or incorrect report fails the case. The three tests use fresh
model calls, so a new run can produce different code or fail. A model provider may charge for usage.

```sh
mvn -Dtest=JavaScriptRenewalTest test
```

Inspect `target/renewals/js/` for the new prompts, source and host observations.
Compare with [the recorded drafts](alternative-g-service-catalog/flows/renewals/js/).
Use `G_RENEWAL_REPLAY=true mvn -Dtest=JavaScriptMedianReplayTest test` to run the saved
median program against seven synthetic datasets on the remote worker without a model request.
A test runner retry would regenerate a draft, so the module turns off inherited Surefire reruns.

The [SpEL worker](alternative-g-service-catalog/workers/spel/README.md) and
[SCI worker](alternative-g-service-catalog/workers/sci/README.md) have separate staging
instructions and test selectors. Their current adapters support the renewal contract only.

## Review boundaries

The runtime and adapters are experiments. No production support, artifact publication,
planner changes or default access to Spring beans are implied. The host authorizes only
the current operations. Testing a result against a fixed dataset does not establish that a
new generated program will be correct. The remote Docker host and images are trusted.
