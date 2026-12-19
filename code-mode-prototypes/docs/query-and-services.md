# Which customers need a call from support?

A customer spent 1,000 cents and has an open incident. Send them to support.
Now mark a 250-cent order pending. The incident is still open. Should we even
ask about it?

**The same JavaScript skipped the incident check and looked up an offer.**
The model wrote the program inside a registered Embabel Action. A worker on
another machine ran it. Each service call went through a Spring proxy in the
application. We gave the same question to Embabel's default and parallel tool
loops. All three returned the same typed reports.

[Action and services](../services/examples/scenarios/FollowUp.kt) ·
[Author prompt](../services/flows/follow-up/prompt.txt) ·
[Generated JavaScript](../services/flows/follow-up/program.js) ·
[Remote calls](../services/flows/follow-up/remote.txt) ·
[Tool loop calls](../services/flows/follow-up/loops.txt)

## What did we write?

```kotlin
@Action(actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
@AchievesGoal(description = "Return a customer follow-up report")
@CodeModeScope("salesReports.sql", "incidentDesk.active", "supportTeam.owner", "offerDesk.quote")
fun review(request: UserInput, context: OperationContext): FollowUpReport =
    context.codeMode().createObject<FollowUpReport>(request.content)
```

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
approach could write its own SQL. The [tool adapter](../services/examples/scenarios/FollowUpLoopsTest.kt)
wraps the same catalog operations under short names. Each case has equivalent
Spring proxies. Both loops share a fixture per case. The Action runs in its own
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

The [last loop prompt](../services/flows/follow-up/loop-final-prompt.txt)
contains customer IDs, amounts, incident flags and routes. The JavaScript
author didn't need those replies. The remote worker did receive them.
The worker ran with container networking disabled and used the existing
[attached stream](../services/remote.md) for host calls. A worker operator
remains inside the data trust boundary. The database was a disposable synthetic
projection. The worker cannot secure SQL executed by the host. A bound region
alone cannot enforce row access. [Review the query limits](query-beans.md#limits-of-the-result).

**A failed attempt matters.** Our initial default-loop run on the pending order
included [prose before the JSON](../services/flows/follow-up/rejected-response.txt).
The text adapter rejected it. We kept the failure, tightened the common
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
