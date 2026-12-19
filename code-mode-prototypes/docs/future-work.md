# What happens the second time someone asks?

“Save this renewal report and run it for me every Monday.” That's a reasonable
next request after someone gets a useful answer from code mode.

**We're looking for feedback on the initial API.** These are possible extensions.
The [preview plan](delivery-and-release.md) can proceed without choosing a store,
an approval workflow or a logging backend.

## What works today

In the [renewal example](../services/examples/live/ServiceCodeModeTest.kt), the
model wrote [one program](../services/flows/renewals.remote.js). We kept it in
memory and ran it on [three remote workers](../services/flows/service-catalog_remote-live.txt).

| What changed | Minimum drop in usage | Renewals to investigate |
| --- | ---: | --- |
| First run | 20% | R1 and R2 |
| Raised the threshold | 30% | R1 |
| Closed the incident on R1 and restored the original threshold | 20% | R2 |

We skipped two model calls. The services still ran each time. Returning the first
answer on the third run would have put R1 back on the list.

The [service adapter](api-review.md#separate-authoring-from-execution) lets an
application inspect a program before running it. The short Action call,
`createObject`, returns the typed answer. `run` can also return the source, digest
and [call receipts](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/codemode/CodeModeOutcome.kt).
Neither call saves a program for the next session or records anyone's approval.

## What would we want to save?

- **My report.** Let me name the program, approve it for repeat use, find it after
  a restart and revoke that approval. If I ask the same question tomorrow, should
  the application offer my saved version or run it automatically?
- **A useful preview.** What could I review if I don't read JavaScript? Show me
  the renewal rule, the services it can call and sample results at 20% and 30%.
  One successful run only shows the branches it took.
- **A report my team can use.** Let an owner review and publish a specific version.
  Check the source for private data and assumptions about the original caller.
  The [query example](../services/flows/follow-up/program.js) embeds the region
  `west` and two thresholds. Which should become typed inputs before sharing?
  Each run would use the current caller's data, permissions and budget, even
  for the original author. Sharing a program would never transfer a write grant.
- **A change to an approved report.** Show what changed before asking for approval
  again. The [compatibility check](architecture.md#program-identity-and-reuse)
  can reject a program when an unused service is added. A change in the meaning
  of a service can also leave its signature intact. Which changes should retire
  a saved version? Who decides whether to generate a replacement?

## What else could we reuse?

| Request | Decision we still need |
| --- | --- |
| “You already looked up that customer.” | Could a service opt into reusing a read within one run? Would it be stale after a write? A cache hit could skip Spring advice, including authorization. |
| “Show me yesterday's report.” | Should the application keep a dated result? Who can still see it if access to the underlying records changes? |
| “The worker died. Finish applying the discounts.” | Which writes committed? [A lost reply can leave a write behind](../services/transactions.md). We need a way to reconcile it before repeating any work. Approval to reuse a program alone cannot answer that question. |

## What should an operator be able to see?

The examples have [traces](../services/flows/follow-up/remote.txt) and the host
has receipts. We'd like to follow one Action through generation or reuse, worker
execution, host callbacks and result assessment, even when no answer comes back.

- Which program version ran, who approved it and who ran it? Was the source
  generated, supplied or retrieved? Did a retry start another attempt?
- Where did the time and cost go? How many calls ran, were denied or used a
  saved reply? Did the application accept the result? Is a write still in doubt?
- Can we answer those questions using the application's existing logs, metrics
  and tracing, with prompts, source, arguments and results excluded by default?

## Feedback we'd like now

1. Should an Action be able to request a program for review before the first
   execution and later run an approved version without a model call?
2. If Embabel exposes the program and its contract, would you keep persistence,
   sharing, scheduling and approvals in your application? What would you need
   the framework to own?
3. What evidence would you need to explain a run or investigate a failure
   while keeping the one-line `createObject` call?
