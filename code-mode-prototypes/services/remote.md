# Running code mode on a remote worker

How does the program get back to a Spring bean when the container has networking
disabled? It uses the same stream the host opened to start the worker. The
application never opens a callback endpoint.

The [native investigation Action](examples/environment/InvestigationTest.kt)
calls `context.codeMode()` with either worker. The [lower-level example](examples/live/ServiceCodeModeTest.kt)
separates `ServicePrograms(context).write(environment, task)` from
`sandbox.run(environment, program, policy)` so we can reuse the draft.
Both choose the provider when wiring the sandbox.

## Follow a call from the worker to Spring

1. The application on an ARM64 Mac used the [same prompt](flows/renewals.prompt.txt) to
   request [fresh JavaScript](flows/renewals.remote.js) once. It kept the three Spring
   proxies and the business check in the host JVM.
2. The [test provider](examples/remote/RemoteProvider.kt) opened a Docker attach stream over
   SSH to a different Linux x86-64 machine. Each run started a new container. The host sent
   the draft with the JavaScript service bindings, the projected input and a time limit.
3. The [worker](examples/remote/worker.cjs) returned the attempt ID, its container hostname
   and the SHA-256 of the source it received. The host checked these against the attempt,
   Docker's container ID and the locally computed hash before serving any requests.
4. A call such as `incidents.open("R1")` sent an operation and arguments back over the
   same stream. The host checked the call, invoked the Spring proxy and replied with JSON.
   JavaScript continued with that value. No application listener, reverse tunnel, container
   network connection or Spring object was required.

The [trace](flows/service-catalog_remote-live.txt) distinguishes the program digest
(which includes the contract), the model's exact source hash and the hash after linking
the JavaScript bindings. Each run matched the ordered requests, host receipts and Spring advice.

| Run | Input | Host data | Accepted watchlist |
|---|---|---|---|
| Action | 20% | Original incidents | R1, R2 |
| Standalone | 30% | Original incidents | R1 |
| Standalone | 20% | Host resolved R1 | R2 |

The third run changed only the host service's answer relative to the first run. No rows or
incident data went into the authoring prompt. The data for each read did cross the machine
boundary. Each synchronous call costs a round trip.

The [other remote tests](examples/remote/RemoteProviderTest.kt) check that a local and a
remote execution of the same saved program agree, that a caught denial is still rejected,
and that a computation with no calls times out. Killing the transport after a proxy read
returns `INDETERMINATE` with one receipt and no retry. A release receipt records the host's
decision. It cannot establish delivery to the worker.

## Reproduce on another machine

The remote tests are opt-in. Set `CODE_MODE_SANDBOX_SSH` to a trusted, configured SSH alias for a
Linux Docker host. The Docker client must already be able to use that alias without prompts.
The example uses an existing image with Node 26 and `/usr/bin/timeout`. It never pulls an
image. To use another preloaded image, set `CODE_MODE_SANDBOX_IMAGE` to its name or ID. For the
recorded run, the image provided Linux libraries and the watchdog. The host supplied its
installed Node binary and libatomic through two read-only file mounts. The optional
`CODE_MODE_SANDBOX_NODE` and `CODE_MODE_SANDBOX_LIBATOMIC` variables take absolute paths on the remote
machine. Leave both unset when the image includes the runtime.

```sh
export CODE_MODE_SANDBOX_SSH=your-worker-alias
export CODE_MODE_SANDBOX_IMAGE=node:26-trixie
mvn -o -Dtest=RemoteProviderTest,InventoryTransactionTest test
CODE_MODE_SERVICES_AUTHOR="/absolute/path/to/author" mvn -o -Dtest=DiscountActionTest test
CODE_MODE_WRITE_AUTHOR="/absolute/path/to/author" mvn -o -Dtest=RenewalWriteTest test
CODE_MODE_SCENARIO_AUTHOR="/absolute/path/to/author" mvn -o -Dtest=TripperTest,FulfillmentTest,SplitPayoutTest test
CODE_MODE_AOP_AUTHOR="/absolute/path/to/author" mvn -o -Dtest=ProxyParityTest test
CODE_MODE_TX_AUTHOR="/absolute/path/to/author" mvn -o -Dtest=TransactionalRenewalTest,TransactionPolicyTest test
CODE_MODE_ENV_AUTHOR="/absolute/path/to/author" mvn -o -Dtest=InvestigationTest,ScopedInvestigationTest,FluentTransactionTest,ProgrammingEnvironmentPolicyTest,DeclaredScopeTest,JavaInvocationTest test
CODE_MODE_REMOTE_AUTHOR="/absolute/path/to/author" mvn -o -Dtest=ServiceCodeModeTest test
```

The remote author follows the same stdin/stdout contract as the local author. Its files
go to `target/live-discount/` for the short form, `target/live-write/` for the
lost reply experiment, `target/live-tripper/` and `target/live-fulfillment/` for
the extra workflows or `target/live-catalog-remote/` for the separate authoring and execution
example. The remote tests have no local fallback. Check the test
counts since unset variables skip the corresponding tests.

This is a transport and behavior test with synthetic data. The container runs as a non-root
user with networking disabled, a read-only root filesystem, dropped capabilities, CPU,
memory and process limits, and a six-second watchdog. The five-second host deadline includes
startup and callbacks. A blocked host operation may outlive the deadline. The service view,
host admission and application assessment still matter. The worker and Docker host are
trusted in this test. The hash check verifies consistency. It cannot attest to the remote runtime.

[Calling services](README.md) · [Security and failure handling](../docs/hardening.md)
