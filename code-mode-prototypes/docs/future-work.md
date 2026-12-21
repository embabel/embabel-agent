# Saved programs and execution traces would support repeated requests

Program storage and execution traces would support repeated requests and
review of individual service calls. All seven proposals are outside the
[initial preview](delivery-and-release.md).

## Program storage

Let a user name a program, approve that version for repeat use and run it again
after an application restart. When they ask the same question, offer to run the
saved version with fresh data. Let them change the inputs or revoke approval.

The host ran [one generated program](../services/flows/renewals.remote.js)
on [three remote workers](../services/flows/service-catalog_remote-live.txt).
The application kept the program in memory.

| Run | Minimum drop in usage | Renewals to investigate |
| --- | ---: | --- |
| First request | 20% | R1 and R2 |
| Change the threshold | 30% | R1 |
| Close the incident on R1 and repeat the first request | 20% | R2 |

The model wrote the program once. The services ran each time. Returning the
first answer on the third run would have put R1 back on the list.

## Execution traces

Follow one Action from the model request or saved program through the sandbox,
Spring callbacks and result assessment. In the [follow-up demo](query-and-services.md),
one pending order took a customer's net spend from 1,000 to 750 cents. The program
skipped the incident lookup altogether.

Connect the program version, approval, caller, attempts, timings, cost and
[call receipts](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/codemode/CodeModeOutcome.kt)
to the application's logs, metrics and traces. Keep prompts, source, arguments
and results out of routine logs. Let the application choose which business
details an authorized reviewer can inspect.

## Version comparison

Show the rule, the services it can call and the differences in results on
representative test cases before anyone approves a replacement. Use simulated
services for writes. In the [SQL example](sample-comparison.md), a bad join
could turn 750 cents into 1,500. Both fit the return type. A test with two
line items and two refunds would catch the mistake.

## Sharing and authorization

Publish a reviewed version with typed inputs. The [follow-up program](../services/flows/follow-up/program.js)
embeds the region and two thresholds. The [ranking program](../services/flows/sql-leaders.js)
already takes region and minimum spend as inputs. Check for embedded customer data
and caller-specific assumptions before sharing. Run under each caller's current permissions,
service scope and budget. Sharing the program would never transfer a write grant.

## Scheduled execution

Let an application scheduler run the approved version without another model call.
Keep dated results for comparison where the application permits it. If approval
expires, access changes or the [service contract changes](architecture.md#program-identity-and-reuse),
stop and tell the owner what needs review. Don't silently generate a replacement.

## Read reuse

If two itineraries include the same venue, let the service owner decide whether
the second lookup can reuse the first reply within a run. In [Tripper](../services/workflows.md#tripper-and-an-unverified-entrance),
a later check confirmed that an entrance was step-free. Reusing yesterday's
answer would hide that change. A cached read must still respect current
authorization, including checks normally enforced by the Spring proxy.

## Recovery after interruption

Show the operator what committed, what failed and what remains unknown.
In the [discount example](../services/transactions.md), C41 already had the
discount when the worker disappeared. On a fresh run the application returned
the original receipt for C41 and applied the discount to C73. The application
knew how to check its ledger. A general recovery feature would need that
business evidence before offering to repeat any write.

## Proposed extension points

The [service adapter](api-review.md#program-generation-and-execution) already
separates authoring from execution. In an Action, `createObject` returns the typed
answer and `run` can also return the program and receipts.

The recommended extension points are program review before first execution,
application-owned storage and approval, and tracing by run and attempt.
A saved program should require a fresh scope and authorization check on each run.
