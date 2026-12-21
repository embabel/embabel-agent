# The SCI worker evaluates a Clojure expression for each renewal request

This example evaluates a model-authored Clojure expression with `sci.core/eval-string`.
The trusted outer script runs on [Babashka 1.13.232](https://github.com/babashka/babashka/releases/tag/v1.13.232).
That release references [SCI revision 45cee712](https://github.com/borkdude/sci/tree/45cee71275b6e00609a5b8a206763f8cb312b657).
The generated expression runs in a separate interpreter context inside the disposable worker.

## Stage a worker

From this directory, run `./build.sh "$stage"` with `stage` set to an empty directory
outside the checkout. The script downloads the static Linux x86-64 release, verifies
the pinned SHA-256 and stages just `bb` and `worker.clj`. Transfer the directory to the
Docker host. Mount it read-only at `/worker` with read and traverse permissions for
the container user. Keep the default Docker hostname for the startup handshake.
The worker command inside the container is `/worker/bb --file /worker/worker.clj`.

Use an independent container watchdog, network isolation, a non-root user, a
read-only filesystem, dropped capabilities, and CPU, memory and process limits.
The interpreter allowlist restricts available functions. It cannot guarantee bounded
computation or replace process isolation. For example, a large sort may outlive a
cooperative deadline check.

## Guest contract

The expression returns a sequential collection of customer ID strings. A fresh
interpreter exposes a subset of pure Clojure operations, local bindings and
three functions. Each function invokes a synchronous host callback.

| Guest function | Host operation | Named arguments |
| --- | --- | --- |
| `(renewing)` | `customerService.renewing` | None |
| `(completed id)` | `orderService.completed` | `customerId` |
| `(eligible n)` | `pricingService.eligible` | `completedOrders` |

The worker defines no ranking or median function. Those computations belong to
the guest expression. The host still enforces the service catalog, method budgets,
authorization and result checks. This adapter is specific to the renewal fixture.

## Transport

Standard input and output carry ordered JSON frames prefixed with a four-byte
big-endian length. Each frame is limited to 256 KiB. The worker acknowledges the
source digest, run ID, runtime and container hostname before execution. It limits
callbacks to 64, checks reply sequence numbers and realizes lazy results before
reporting the final call count. It sends up to 4,096 IDs under `customerIds`.
Errors return a short category without the guest expression or exception text.

## Run the comparison

From the prototype module, set `CODE_MODE_SANDBOX_SSH` to the Docker host,
`CODE_MODE_SANDBOX_IMAGE` to a preloaded Linux x86-64 image with `/usr/bin/timeout`,
and `CODE_MODE_SCI_WORKER` to the absolute staged directory on that host.
The provider mounts the directory and selects the command.
For live generation also set `CODE_MODE_RENEWAL_AUTHOR` to a trusted local executable
that reads a prompt from stdin and writes only source to stdout.

```sh
mvn -Dtest=SciRenewalTest test
CODE_MODE_RENEWAL_REPLAY=true mvn -Dtest=SciMedianReplayTest test
```

The first command requests fresh programs. The second requires no model and
runs the [saved expression](../../flows/renewals/clj/median/program.clj)
on seven fixtures. Check for skipped tests when variables are unset.
