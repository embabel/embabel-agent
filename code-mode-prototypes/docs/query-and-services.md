# Generated JavaScript uses SQL results to select Spring service calls

The [follow-up Action](../services/examples/scenarios/FollowUp.kt) returns a support
or offer route for each qualifying customer. The model writes one JavaScript
function from the request and the approved method signatures. The worker runs it.
The application executes SQL and invokes the Spring proxies on the caller thread.

## Local replay

From the repository root, use JDK 21 and Maven 3.9 or later. Leave the optional
`CODE_MODE_*` settings unset. The first command installs the matching Agent API.
The tests use synthetic data and saved model responses. They require no API key,
SSH server or Docker installation.

```sh
mvn -Dmaven.gitcommitid.skip=true -pl embabel-agent-api -am -DskipTests install
cd code-mode-prototypes
mvn '-Dtest=FollowUpActionTest#local,FollowUpLoopsTest#recorded' test
```

Both tests should pass with zero skips. The [Action test](../services/examples/scenarios/FollowUpActionTest.kt)
runs the saved program in a local Rhino child JVM with the user's OS permissions.
The [loop test](../services/examples/scenarios/FollowUpLoopsTest.kt) replays the
model decisions through Embabel's default and parallel loops. Both tests call
the services and check the results.

## Action scope

```kotlin
@Action(actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
@AchievesGoal(description = "Return a customer follow-up report")
@CodeModeScope(SalesReports::class, IncidentDesk::class, SupportTeam::class, OfferDesk::class)
fun review(request: UserInput, context: OperationContext): FollowUpReport =
    context.codeMode().createObject<FollowUpReport>(request.content)
```

The application registers the Action and supplies four proxied services.
`@CodeModeScope` limits the service types available to this Action. The
[programming environment](../services/main/api/ProgrammingEnvironment.kt) resolves
the approved methods. The [Spring discovery example](application-lines.md#one-context-one-program-changing-targets)
uses annotated reads and keeps the same proxies as the targets change.

| Operation | Business rule |
| --- | --- |
| `salesReports.sql` | Sum paid order lines minus refunds for each western customer. Include net spend of at least 600 cents. |
| `incidentDesk.active` | Check for an open incident only at 900 cents or more. |
| `supportTeam.owner` | Return the assigned support route for an open incident. |
| `offerDesk.quote` | Return the offer route for every other qualifying customer. |

The [prompt](../services/flows/follow-up/prompt.txt) contains the task, types and
service descriptions. Customer rows and routes stay out of the authoring request.
The recorded prompt predates the current instruction against shadowing service
names. The replay checks the rest of the prompt against the recording.

## Service dispatch

The [generated SQL](../services/flows/follow-up/program.js) aggregates lines and
refunds separately per order before joining them. Joining both detail tables first
would count some amounts more than once. The [SQL service](../services/examples/scenarios/QueryBeans.kt)
binds the region and minimum and returns customer IDs and scores.

```javascript
if (s >= 900 && incidentDesk.active(c)) {
  route = supportTeam.owner(c);
} else {
  route = offerDesk.quote(c);
}
```

```mermaid
sequenceDiagram
    participant A as Embabel Action
    participant M as Model
    participant W as JavaScript worker
    participant H as Application
    A->>M: Request and approved signatures
    M-->>A: JavaScript with SQL
    A->>W: Run program
    W->>H: salesReports.sql
    H-->>W: Customers and scores
    loop Each customer
        opt Score at least 900 cents
            W->>H: incidentDesk.active
            H-->>W: Open or closed
        end
        alt Open incident
            W->>H: supportTeam.owner
        else Closed or below threshold
            W->>H: offerDesk.quote
        end
        H-->>W: Route
    end
    W-->>A: Report rows
```

The [linker](../services/main/spi/ServiceLanguage.kt) exposes JavaScript functions.
Each function sends an operation name and JSON arguments to the host. The host
checks access and calls the Spring proxy. The worker receives the released value.
The program has no reference to the Spring context or the database connection.

## Results on changed data

The [remote recording](../services/flows/follow-up/remote.txt) used one fresh draft
and three explicit replays in separate containers. The source digest stayed the
same. Each [tool loop](../services/flows/follow-up/loops.txt) made fresh model
requests for each case. Response counts include the final report.

| Order and incident state | Result | Service calls per route | New drafts | Default loop responses | Parallel loop responses |
| --- | --- | ---: | ---: | ---: | ---: |
| Original | C17 went to support at 1,000 cents. C24 and C39 received offer routes. | 6 | 1 | 4 | 4 |
| Order O2 pending | C17 fell to 750 cents. The program skipped the incident check and selected an offer. | 5 | 0 | 4 | 4 |
| C17 incident closed | C17 still qualified for the check and received an offer. | 6 | 0 | 4 | 4 |
| No orders | Only the query ran. The report was empty. | 1 | 0 | 2 | 2 |

The test checks each customer ID, score, route and dependent call. An unnecessary
lookup fails the test even if the report is correct. `createObject` checks the
result shape. Applications that require business validation must supply an
[assessment](api-review.md#example-of-an-assessed-write).

## Comparison limits

The [original comparison](../services/examples/scenarios/CombinedLoops.kt) used a
shared text adapter. Both loops could generate SQL and batch independent reads.
They sent the [intermediate replies](../services/flows/follow-up/loop-final-prompt.txt)
back to the model. The program made its decisions in the worker. The loops invoked
the catalog directly and bypassed the worker's authorization and receipt handling.

The original run measured calls. Replay skips generation, so turn counts alone
cannot establish a cost advantage. The [four-way benchmark](four-way-pilot.md#sql-and-dependent-service-calls)
uses fresh requests for every trial, native tool calls and a GraalVM child JVM.
It compares Embabel, Spring AI and LangChain4j on the same model. Its query-only
control replaces the closed-incident case.

The text adapter rejected [a reply with prose before the JSON](../services/flows/follow-up/rejected-response.txt).
The table uses the complete rerun with stricter output instructions.
The [first draft](../services/flows/follow-up/first-draft.js) also
[passed all four cases](../services/flows/follow-up/first-run.txt).
The [verification record](../services/flows/follow-up/verification.txt) covers
a [separate generation](../services/flows/follow-up/verification-draft.js).

## Optional worker and model tests

| Test | Requirements |
| --- | --- |
| [GraalVM service worker](../providers/javascript-isolate/README.md#run-the-worker-checks) | A JDK 25 child and the native isolate image. The host stays on JDK 21. |
| [Remote replay](../services/remote.md#reproduce-on-another-machine) | A Linux Docker host configured through `CODE_MODE_SANDBOX_SSH`. Run `mvn '-Dtest=FollowUpActionTest#remoteReplay' test`. |
| Fresh draft and live loops | The Docker host and a model executable that implements the contract below. Model requests can incur charges. |

The [model adapter](../sandbox/examples/live/LiveAuthor.kt) launches the executable
without arguments in a temporary directory. It reads one prompt from standard input.
It must exit successfully within five minutes and write only the requested JavaScript
or JSON object to standard output, up to 65,536 bytes. Send diagnostics to standard
error. The loops include synthetic service replies in later prompts.

From `code-mode-prototypes`, set the Docker SSH alias and the absolute path to the
executable. The model command runs on the application host by default.

```sh
export CODE_MODE_SANDBOX_SSH=your-docker-host
export CODE_MODE_SCENARIO_AUTHOR=/absolute/path/to/model-command
export CODE_MODE_FOLLOW_UP_LOOPS=1
mvn clean test '-Dtest=FollowUpActionTest,FollowUpLoopsTest'
python3 tools/check-qualification.py follow-up
```

The check requires all five tests to run. Inspect `target/live-follow-up` for the
draft, prompts and responses. A remote worker can read the data the host releases.
The [SQL restrictions](query-beans.md#limits-of-the-result) apply in the application.
Worker isolation cannot enforce database permissions.

### Remote model command

To run the model command over SSH, replace the local executable setting above
with these exports before starting Maven.

```sh
export CODE_MODE_AUTHOR_SSH=your-model-host
export CODE_MODE_REMOTE_AUTHOR=/absolute/path/to/model-command
export CODE_MODE_SCENARIO_AUTHOR="$PWD/tools/ssh-author.sh"
```

The [wrapper](../tools/ssh-author.sh) requires noninteractive SSH authentication
and a command path without spaces or arguments. It forwards the prompt and reads
the response. The remote command supplies its own configuration and credentials.
