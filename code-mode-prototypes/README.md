# Embabel code mode prototype

An Action can ask a model to write a small program against selected application services.
The program runs in a worker. The host checks each call against the current catalog, invokes
the managed receiver, and checks the result before handing a typed value back to the Action.
The module is isolated from the reactor and has installation and deployment disabled.

Start with [the Action API](alternative-g-service-catalog/README.md) or the
[standalone execution contract](alternative-f-typed-sandbox/README.md).
The [renewal comparison](alternative-g-service-catalog/examples/languages/RenewalComparison.kt)
uses a single Action, three read methods and three different requests. The language adapter
supplies author instructions, validates the calling convention and links the worker source.
A [provider](alternative-f-typed-sandbox/main/spi/SandboxProvider.kt) advertises one versioned
language ID. Selecting a different language requires a matching provider.

## Build and run

Use the repository's Maven setup and JDK 25. First build the framework dependencies from
the repository root if the snapshot artifacts are unavailable locally. The prototype POM
also uses the published 1.5.5 skills interfaces. It inherits the build parent from the root POM.

```sh
mvn -pl embabel-agent-api -am -DskipTests install
cd code-mode-prototypes
mvn test
```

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

## Review boundaries

The runtime and adapters are experiments. No production support, artifact publication,
planner changes or default access to Spring beans are implied. The host authorizes only
the current operations. Testing a result against a fixed dataset does not establish that a
new generated program will be correct. The remote Docker host and images are trusted.
