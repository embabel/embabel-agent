# Which customers need a call from support?

A customer spent 1,000 cents and has an open incident. Send them to support.
Now mark a 250-cent order pending. The incident is still open. Should we even
ask about it?

**One registered Embabel Action asked a model for a program. Four remote
workers ran that program against four states of the application.** The
model implemented the caller's 900-cent threshold. At 750 the code skipped
the incident check and looked up an offer. Embabel's default and parallel
tool loops returned the same typed reports on these synthetic fixtures.

This is an experiment on the Agent test platform. [Replay it locally](#run-the-demo)
or compare the first report with the two live loops below. We measured turns
and service calls on one business question. For later experiments, see the
[matched token and cost pilot](matched-pilot.md) and [application code for two
business questions](application-lines.md).

[Action and services](../services/examples/scenarios/FollowUp.kt) ·
[Author prompt](../services/flows/follow-up/prompt.txt) ·
[Generated JavaScript](../services/flows/follow-up/program.js) ·
[Remote calls](../services/flows/follow-up/remote.txt) ·
[Tool loop calls](../services/flows/follow-up/loops.txt)

## What did we write?

```kotlin
@Action(actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
@AchievesGoal(description = "Return a customer follow-up report")
@CodeModeScope(SalesReports::class, IncidentDesk::class, SupportTeam::class, OfferDesk::class)
fun review(request: UserInput, context: OperationContext): FollowUpReport =
    context.codeMode().createObject<FollowUpReport>(request.content)
```

This is the current typed declaration. The original recording selected the same four operations by name.
Today the JavaScript author also gets a reminder to keep service names free of local variables.
The replay checks that the rest of the prompt still matches the recording.

The application owns the four reads and `FollowUpReport`, a list of customer IDs,
net cents and routes. The question supplied the business rule. Use paid orders
in the west, include totals of at least 600 cents, check incidents only from
900 cents up and get the support route only for an open incident. Otherwise
look up an offer. Nothing is sent, booked or applied.

The [test](../services/examples/scenarios/FollowUpActionTest.kt) registers the
agent and provider in Spring, reads the Action metadata, runs an Embabel
`AgentProcess` on the test platform and checks its single history entry.
[LiveAuthor](../sandbox/examples/live/LiveAuthor.kt) implements the test
platform's model boundary. During the first Action, it sends the actual
authoring prompt to the configured executable and returns a fresh draft.
The author saw the task, types, relationships and method descriptions. It knew
orders could have several lines and refunds. It saw no fixture rows or routes.

## Who chooses which methods run?

The host registers Spring receivers. [OperationContext.codeMode()](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/common/OperationContext.kt#L78-L83)
asks the provider for an invocation in the current context. The
[environment](../services/main/api/ProgrammingEnvironment.kt) applies the
registered scope. In this test the catalog contains four explicitly supplied
receivers. In the [watchlist example](../services/examples/live/ServiceCodeModeTest.kt#L82-L94)
the application discovers annotated services from Spring. The [trace](../services/flows/service-catalog_remote-live.txt)
shows four available operations and three used. Other [context views](api-review.md#start-with-a-registered-environment)
can expose facts or metadata that the host has approved.

The Action doesn't prescribe the call sequence. Method descriptions and return
types tell the model that a query yields customer IDs and scores and that an
incident check yields a Boolean. The task tells it what to do with those values.
The actual rows and incident replies determine the calls. Both tool loops
can also choose operations. They return intermediate data to the model for its
next choice. The program makes those choices in the worker.

The [blocking Spring AI control](../tools/comparison/ProxyComparison.java#L49-L57)
preselected a particular method and supplied the call. It tested proxy advice.
It tells us nothing about a model's ability to select or combine services in
Spring AI. For that comparison we'd need a live Spring AI tool loop with the
same operations.

## What did the model write?

The [program](../services/flows/follow-up/program.js) sums lines and refunds
separately per order, joins the totals, groups by customer and filters with
`HAVING`. The [SQL service](../services/examples/scenarios/QueryBeans.kt) binds
the region and minimum and runs SQLite on the host. The worker receives three
aggregate rows. Here is its actual decision inside the loop.

```javascript
if (s >= 900 && incidentDesk.active(c)) {
  route = supportTeam.owner(c);
} else {
  route = offerDesk.quote(c);
}
```

C17 and C24 tied at 1,000 cents. Only C17 had an incident. C39 qualified at
600 cents and went straight to offers. The test checks the ordered rows, the
exact service and customer for each lookup, the dependency order and the
returned route. It would fail if the program guessed the right result and
made an unnecessary lookup. Those are test assertions. The Action's
`createObject` checks the type and shape. A production caller that needs to
verify the business answer should supply an [assessment](api-review.md).

## What happened when the data changed?

We made one fresh authoring request for the original case. For each subsequent
case the test supplied that exact draft to the registered Action using a scripted
author. Each case started a fresh remote Linux x64 container. The host checked
the worker's container ID, linked source digest, ordered operations and Spring
advice on the waiting caller thread. The four worker IDs differ. The linked
source hash stays the same. This is deliberate replay. It requires no automatic
cache or retry.

| Change from the original fixture | What happened | Calls on each path | New author requests | Default loop responses | Parallel loop responses |
| --- | --- | ---: | ---: | ---: | ---: |
| Original | C17 to support, C24 and C39 to offers | 6 | 1 | 4 | 4 |
| Order O2 became pending | C17 fell to 750, moved behind C24 and skipped the incident check | 5 | 0 | 4 | 4 |
| C17's incident closed | Same scores. C17 still needed the check but got an offer | 6 | 0 | 4 | 4 |
| No orders | Empty report. Only the query ran | 1 | 0 | 2 | 2 |

These are small synthetic fixtures. The totals include each loop's final
response. Zero means that the host supplied the existing program. For the
first request alone, compare **one draft with four model responses**.
We didn't measure a latency, price or accuracy advantage.

## Did we give the tools a fair shot?

We used the same Claude-2 executable on a fleet machine, business question,
operation descriptions, call limits, fixture data and result checks. Each
approach could write its own SQL. The numerical limits match. The [tool adapter](../services/examples/scenarios/FollowUpLoopsTest.kt)
wraps the same catalog operations under short names, counts calls with an
atomic counter and invokes the catalog directly. It doesn't traverse the
worker's [policy and receipt path](../services/main/api/ServiceEnvironment.kt).
We haven't demonstrated policy parity. Each case has equivalent Spring proxies. Both loops share a fixture per case. The Action runs in its own
application context. The [driver](../services/examples/scenarios/CombinedLoops.kt)
uses Embabel's `ToolLoopFactory` and a text-to-tool-call adapter. Each turn is
a fresh model invocation with the accumulated history. These are real framework
loops with live model decisions at the SPI boundary. We didn't test a vendor's
native tool-calling API or run the loops inside another Action.

The [loop prompt](../services/flows/follow-up/loop-prompt.txt) asks for independent
calls together. Both [default](../services/flows/follow-up/default-original.jsonl)
and [parallel](../services/flows/follow-up/parallel-original.jsonl) requested the
query, then two incident checks and C39's offer together, then the remaining
routes together. The fourth response assembled the report. The parallel loop
could overlap independent calls. The generated program made synchronous
round trips. All three made six proxy calls.

The host ran on macOS ARM64. Docker over SSH started the Linux workers on
a separate x86-64 fleet machine. Node ran with a read-only filesystem, no
network and a watchdog. See the [launch flags](../services/examples/remote/RemoteProvider.kt#L59-L95).
This test registers Spring CGLIB proxies with recording advice. It checks
caller-thread execution. The [method security](method-security.md) and
[transaction](../services/transactions.md) cases are separate tests.

The [last loop prompt](../services/flows/follow-up/loop-final-prompt.txt)
contains customer IDs, amounts, incident flags and routes. The JavaScript
author didn't need those replies. The remote worker did receive them.
The worker ran with container networking disabled and used the existing
[attached stream](../services/remote.md) for host calls. A worker operator
remains inside the data trust boundary. The database was a disposable synthetic
projection with query-only mode, attachment disabled, statement and execution
limits and a ten-row cap. The worker cannot secure SQL executed by the host. A bound region
alone cannot enforce row access. [Review the query limits](query-beans.md#limits-of-the-result).

**A failed attempt matters.** Our initial default-loop run on the pending order
included [prose before the JSON](../services/flows/follow-up/rejected-response.txt).
Our text adapter rejected it before dispatch. This was a format error at the
adapter boundary. We kept the failure, tightened the common
[output instructions](../tools/fleet-author.sh) and reran the comparison from
scratch. The table covers the complete rerun. The [first draft](../services/flows/follow-up/first-draft.js)
also passed [all four remote cases](../services/flows/follow-up/first-run.txt)
using a different SQL strategy. No manual edits or response extraction were
needed for either program. The JSONL files contain the parsed model responses,
one line per turn. Offline replay runs real tools against those saved decisions.

## When would I use this?

If a single query answers the question, start with a [direct-return tool](sample-comparison.md#can-the-model-write-the-query-either-way).
If the business rule is stable, an ordinary Action can batch the reads, avoid a
worker and keep replies out of model context. Here the question itself supplied
a new combination of application operations. We got an executable rule we could
inspect and run against new data. An ordinary tool loop can answer the same
question and adapt its next decision with a model. Which trade is useful depends
on how often the rule changes and where those intermediate results may go.

## Verification on a clean checkout

The [Surefire summary](../services/flows/follow-up/verification.txt) lists all five
demo tests, the Linux worker IDs, the macOS host platform and model turns.
This run used a rebuilt Agent API and a [fresh draft](../services/flows/follow-up/verification-draft.js).
Both loop implementations again took four, four, four and two responses.
The separate default build passed 228 tests and skipped 53 opt-in tests.
All 20 selected framework tests and [39 local comparison cases](../services/flows/comparison-results.txt)
passed. The demo tests also run in the default build where applicable, so the
counts overlap.

## Run the demo

Use JDK 21 and [build the matching framework](../README.md#build-and-run).
From `code-mode-prototypes`, replay both the Action and the tool decisions
locally without a model or Docker.

```sh
mvn -Dtest=FollowUpActionTest#local,FollowUpLoopsTest#recorded test
```

To replay the saved program remotely without a model, configure the
[Docker-over-SSH worker](../services/remote.md#reproduce-on-another-machine)
and run the following command.

```sh
mvn -Dtest=FollowUpActionTest#remoteReplay test
```

For fresh generation use a trusted model command that reads the prompt from
stdin and returns only JavaScript or JSON as requested. The included adapter
requires an SSH alias with an authenticated `claude-2` executable. The model
host may be different from the Docker host. Substitute your own aliases.
The live loops send synthetic service replies to the model and incur model
usage. Inspect the data and the selected worker first.

```sh
export CODE_MODE_SANDBOX_SSH=your-docker-host
export CODE_MODE_FLEET_HOST=your-model-host
export CODE_MODE_SCENARIO_AUTHOR="$PWD/tools/fleet-author.sh"
export CODE_MODE_FOLLOW_UP_LOOPS=1
mvn clean test -Dtest=FollowUpActionTest,FollowUpLoopsTest
python3 tools/check-qualification.py follow-up
```

The last check requires all five tests with no skips. Look under
`target/live-follow-up` for the draft, prompts and model responses. New
generations may take different paths or fail. The recorded run used JDK 21,
Maven 3.9.9 and a preinstalled Node 26.15.0 mounted read-only into a Linux
container. It didn't require network access from JavaScript.
