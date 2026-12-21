# The SpEL worker returns customer IDs from a single expression

Each process evaluates one SpEL expression and exits. The expression must return
a collection of string IDs. The worker wraps that collection in the host's
`{customerIds: [...]}` result shape. It does not determine whether those IDs
answer the user's request.

## Build and run

From this directory, use a JDK 21 or newer and the dependencies resolved by
the prototype module. The script checks the local Maven repository, or uses
`CLASSPATH` when supplied. Set `MAVEN_REPO_LOCAL` for a different cache root.

```sh
out=$(mktemp -d)
./build.sh "$out"
```

Transfer the contents of that directory to the isolated worker machine.
Make the files readable by the container user and mount the directory read-only
at `/worker`. The Java command inside the container is

```sh
java -XX:ActiveProcessorCount=1 -XX:+UseSerialGC -Xmx48m \
  -cp '/worker:/worker/*' SpelWorker
```

The host launches a disposable container and speaks the binary protocol over
stdin and stdout. Each JSON object starts with a four-byte big-endian payload
length. The worker checks the start frame, sends its source hash and runtime in
`ready`, then issues numbered `call` frames and waits for the corresponding
`reply`. The terminal frame is either `result` or `failed`. A SpEL error includes
a message code and position when available. The host must also handle EOF and
its own execution deadline.

## Expression contract

| Function | Source | Result |
| --- | --- | --- |
| `#renewing()` | `customerService.renewing` | Customer IDs in report order |
| `#completed(id)` | `orderService.completed` | Integer count |
| `#eligible(count)` | `pricingService.eligible` | Boolean |
| `#sort(list)` | Pure local helper | Ascending copy of a numeric list |
| `#size(list)` | Pure local helper | Integer size |
| `#floor(number)` | Pure local helper | Integer floor |

For example, `#renewing().?[#eligible(#completed(#this))]` selects eligible
IDs. No function computes a median or chooses a winning customer. The host
checks live permissions and per-operation limits for each service call.

The worker uses `SimpleEvaluationContext` with read-only data binding,
assignment disabled, no root object and no instance method resolver. Functions
are explicit method handles. Expressions can use inline lists, indexing,
selection, projection and conditionals. Nested selections and projections
change what `#this` refers to. The default profile supplies no named local
variables.

Limits are 10,000 expression characters, 10,000 SpEL operations, 64 callbacks,
and 262,144 bytes per frame. The process also watches the host-provided
deadline. These limits and the restricted evaluation context supplement the
container boundary. Keep the independent host timeout, isolation, resource
limits and host-side authorization checks in place for generated expressions.

## Optional named values

Append `--locals` after `SpelWorker` to enable the extra function
`#bind('rows', value)`. It returns its argument and stores it as `#rows`
for the rest of this evaluation. This is a worker extension. Ordinary SpEL
assignment stays disabled. A nested selection can read the named value even
when `#this` changes. This hand-written example returns a list containing
`y` and makes no service calls.

```
{#bind('rows', {'x','y'}), {'y','z'}.?[#this == #rows[1]]}[1]
```

At most 16 names can be bound. Names must match `[A-Za-z][A-Za-z0-9_]{0,31}`.
The worker rejects `this`, `root`, existing variables and function names.
It rejects null, method handles and reflective methods as binding values.
The flag is a host launch option. The worker announces the profile with
`+locals` in the runtime field. Include the profile in the program contract
when comparing or reusing drafts.

The initial worker used for the first baseline run predates the flag.
Its SHA-256 hashes were

| Artifact | SHA-256 |
| --- | --- |
| `SpelWorker.java` | `359dc1407806c87f8d79a9161a5b08f259b0ca2166242e7a11815f6616f44d92` |
| `SpelWorker.class` | `3e29b5f087eb5cbc25a25b65980eb4f962c737449e62007e945a6f2e1af50a11` |

## Run the comparison

From the prototype module, set `CODE_MODE_SANDBOX_SSH` to the Docker host and
`CODE_MODE_SANDBOX_IMAGE` to a preloaded Linux image containing a compatible JRE
and `/usr/bin/timeout`. Set `CODE_MODE_SPEL_PLAIN_WORKER` and `CODE_MODE_SPEL_WORKER` to
the absolute staged directory on that host. Both can point to the same build.
The second test adds `--locals`. For live generation set `CODE_MODE_RENEWAL_AUTHOR`
to a trusted local executable that reads a prompt from stdin and writes only
source to stdout.

```sh
mvn -Dtest=SpelRenewalTest test
mvn -Dtest=SpelLocalsRenewalTest test
CODE_MODE_RENEWAL_REPLAY=true mvn -Dtest=SpelLocalsMedianReplayTest test
```

Each live comparison requests fresh programs and fails on an incorrect report.
See the [baseline failure](../../flows/renewals/spel/median/trace.txt).
The last command runs the [saved expression with local bindings](../../flows/renewals/spel-locals/median/program.spel)
on seven fixtures without a model. Check for skipped tests when variables are unset.
