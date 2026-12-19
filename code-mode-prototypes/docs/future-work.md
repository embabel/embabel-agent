# Seven follow-on features for code mode

If we ship the initial API, what will people ask for next? I'd start with **saving a
program** and **tracing a run**. Both would help us use the examples on this branch
in a real application. All seven are proposals for feedback, outside the
[initial preview](delivery-and-release.md).

## 1. Save a program

*“I ask for this renewal report every week. Can I save it?”*

Let a user name a program, approve that version for repeat use and run it again
after an application restart. When they ask the same question, offer to run the
saved version with fresh data. Let them change the inputs or revoke approval.

We already ran [one generated program](../services/flows/renewals.remote.js)
on [three remote workers](../services/flows/service-catalog_remote-live.txt).
The application kept the program in memory.

| Run | Minimum drop in usage | Renewals to investigate |
| --- | ---: | --- |
| First request | 20% | R1 and R2 |
| Change the threshold | 30% | R1 |
| Close the incident on R1 and repeat the first request | 20% | R2 |

The model wrote the program once. The services ran each time. Returning the
first answer on the third run would have put R1 back on the list.

## 2. Trace a run

*“Why did this customer get an offer today? Yesterday we routed them to support.”*

Follow one Action from the model request or saved program through the sandbox,
Spring callbacks and result assessment. In the [follow-up demo](query-and-services.md),
one pending order took a customer's net spend from 1,000 to 750 cents. The program
skipped the incident lookup altogether.

Connect the program version, approval, caller, attempts, timings, cost and
[call receipts](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/codemode/CodeModeOutcome.kt)
to the application's logs, metrics and traces. Keep prompts, source, arguments
and results out of routine logs. Let the application choose which business
details an authorized reviewer can inspect.

## 3. Preview and compare program versions

*“What would change if we used this version instead?”*

Show the rule, the services it can call and the differences in results on
representative test cases before anyone approves a replacement. Use simulated
services for writes. In the [SQL example](sample-comparison.md), a bad join
could turn 750 cents into 1,500. Both fit the return type. A test with two
line items and two refunds would catch the mistake.

## 4. Share an approved program

*“Can the East team use the report we built for the West team?”*

Publish a reviewed version with typed inputs. The [follow-up program](../services/flows/follow-up/program.js)
embeds the region and two thresholds. The [ranking program](../services/flows/sql-leaders.js)
already takes region and minimum spend as inputs. Check for embedded customer data
and caller-specific assumptions before sharing. Run under each caller's current permissions,
service scope and budget. Sharing the program would never transfer a write grant.

## 5. Schedule a saved program

*“Run the watchlist every Monday and show me what's changed.”*

Let an application scheduler run the approved version without another model call.
Keep dated results for comparison where the application permits it. If approval
expires, access changes or the [service contract changes](architecture.md#program-identity-and-reuse),
stop and tell the owner what needs review. Don't silently generate a replacement.

## 6. Reuse a service read

*“We've already checked this entrance. Do we need to look it up again?”*

If two itineraries include the same venue, let the service owner decide whether
the second lookup can reuse the first reply within a run. In [Tripper](../services/workflows.md#tripper-and-an-unverified-entrance),
a later check confirmed that an entrance was step-free. Reusing yesterday's
answer would hide that change. A cached read must still respect current
authorization, including checks normally enforced by the Spring proxy.

## 7. Recover an interrupted run

*“The worker died. Which discounts still need to be applied?”*

Show the operator what committed, what failed and what remains unknown.
In the [discount example](../services/transactions.md), C41 already had the
discount when the worker disappeared. On a fresh run the application returned
the original receipt for C41 and applied the discount to C73. The application
knew how to check its ledger. A general recovery feature would need that
business evidence before offering to repeat any write.

## What should the initial API leave room for?

The [service adapter](api-review.md#separate-authoring-from-execution) already
separates authoring from execution. In an Action, `createObject` returns the typed
answer and `run` can also return the program and receipts.

- Should an Action be able to ask for a program to review before the first run,
  then execute an approved version later without invoking a model?
- What should Embabel expose so applications can plug in their own storage,
  approvals and tracing while keeping the one-line Action call?
- Which two features would you use first, and in which application?
