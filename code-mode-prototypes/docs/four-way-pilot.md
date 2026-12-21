# One Action handled three recovery requests with the same Spring services

The [follow-up with typed Lisp](typed-lisp-pilot.md) repeated all four routes
and added a fifth. JavaScript passed 10/12 recovery trials in that run and
12/12 here. The two sets of measurements are separate.


A retention team has three existing Spring services. One supplies spending history,
one identifies open complaints and one returns replacement stock. The [registered
Action](../services/examples/scenarios/ChangeFixture.kt) can ask for those reads.
The first request ranked eligible accounts by lost spend. The next two requested
a regional median and a pair of customers with different regions and products.
Neither calculation exists in the beans. Only the question changed.

## New behavior at runtime

| Route | Recovery | Regional median | Constrained pair | Changed jobs passed | New jobs passing all four trials |
| --- | ---: | ---: | ---: | ---: | ---: |
| Code Mode (GraalVM) | 4/4 | 4/4 | 4/4 | 8/8 | 2/2 |
| Embabel tools | 1/4 | 0/4 | 0/4 | 0/8 | 0/2 |
| Spring AI tools | 1/4 | 0/4 | 2/4 | 2/8 | 0/2 |
| LangChain4j tools | 2/4 | 0/4 | 0/4 | 0/8 | 0/2 |

Each dynamic route used zero additional application lines, service methods or
Actions for the last two jobs. Each completed all 24 reads. The generated JavaScript
calculated the answers in the worker.
The three tool loops returned the same data to the model for calculation.

For example, customers C1 and C2 both prefer X, but C2 has no alternative.
On the first base run the generated program gave A to C1 and X to C2, identifying
a combined loss of 1,500 cents (800 + 700) for the selected pair. LangChain4j picked the same
products but calculated 680 cents for C2. Spring AI passed this case in both
repeats. On the changed portfolio it chose D over B in the first repeat even
though the equal-margin tie required B.

The [fixed Kotlin Action](../services/examples/scenarios/FixedRecoveryTest.kt)
adds 25 nonblank lines for regional selection and 42 for pair selection, including
dispatch. It passed all six original job/portfolio combinations and all 18
additional combinations offline. Once built, it needs no model. The
[earlier coding exercise](recovery-pilot.md#developer-work-and-maintenance)
took 66.07 seconds for assisted implementation and testing of all three jobs.
Timing excludes design and deployment. Human hours saved were unmeasured.

### Usage for the two new requests

| Route | Trials | Model requests | Total tokens | Completed service reads |
| --- | ---: | ---: | ---: | ---: |
| Code Mode (GraalVM) | 8 | 8 | 10,844 | 24 |
| Embabel tools | 8 | 16 | 15,130 | 24 |
| Spring AI tools | 8 | 31 | 36,209 | 24 |
| LangChain4j tools | 8 | 28 | 31,953 | 24 |

Each generated program called `accounts.history()`, `care.blocked()` and
`stock.options()` through the Spring proxies. The totals include failed trials.

## Reusing the programs on new portfolios

| Job | Completed drafts | Correct replays | Drafts passing all six portfolios |
| --- | ---: | ---: | ---: |
| RECOVERY | 4/4 | 9/24 | 1/4 |
| REGIONAL | 4/4 | 24/24 | 4/4 |
| CAPACITY | 4/4 | 24/24 | 4/4 |

Two runs produced byte-identical results. The [72 offline replays](../services/flows/recovery/graal-results.json) made 216
service reads and zero additional model requests. All eight programs for the two
changed jobs passed all six portfolios. Counting their original live trials as
well, those 10,844 authoring tokens covered 56 correct reports, 194 tokens per
report amortized over that particular mix. That calculation assumes retaining
each program and running it six more times. It excludes worker and review costs.
Live tool loops did not run on the holdout portfolios.

The original recovery job exposed a serious limitation. Three of four programs
picked the highest-margin option before checking its delivery deadline. With a
better-paying but late product present, each returned an empty queue on every
nonempty portfolio despite an on-time alternative. All 15 errors were well-shaped
wrong answers. Only the first SHIFT program filtered for deadline before ranking.
The overall score was 57/72. These are correlated replays of 12 programs,
not 72 independent generations. A correct initial answer is insufficient evidence
to authorize reuse.

## Recovery usage

| Route | Right | Model calls / question | Tokens / question | List USD / question | Median time |
| --- | ---: | ---: | ---: | ---: | ---: |
| Embabel Code Mode (GraalVM) | 12/12 (100%) | 1.0 | 1,212 | $0.00042592 | 5.478 s |
| Embabel tools | 1/12 (8.3%) | 2.0 | 1,874 | $0.00010583 | 1.849 s |
| Spring AI tools | 3/12 (25%) | 3.2 | 3,641 | $0.00014303 | 2.597 s |
| LangChain4j tools | 2/12 (16.7%) | 3.0 | 3,286 | $0.00013635 | 2.235 s |

| Route | Wrong / errors / refusals | Model calls | Completed / attempted reads | Uncached input | Cache reads | Cache writes | Output | Tokens / pass | USD / pass |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Code Mode (GraalVM) | 0 / 0 / 0 | 12 | 36 / 36 | 5,396 | 0 | 0 | 9,143 | 1,211.6 | $0.00042592 |
| Embabel tools | 6 / 5 / 0 | 24 | 36 / 36 | 5,624 | 15,758 | 0 | 1,100 | 22,482.0 | $0.00126998 |
| Spring AI tools | 9 / 0 / 0 | 39 | 36 / 36 | 5,669 | 36,411 | 51 | 1,558 | 14,563.0 | $0.00057213 |
| LangChain4j tools | 10 / 0 / 0 | 36 | 36 / 36 | 5,660 | 32,220 | 76 | 1,477 | 19,716.5 | $0.00081810 |

The [48 live trials](../services/flows/recovery/four-recovery.jsonl) include all
failures. Five classic Embabel attempts ended with `IllegalStateException` after
a second tool-call response. The ledger cannot identify the rejected arguments.
The other incorrect recovery attempts returned wrong reports. All routes reached
all three proxies once per trial.

Code Mode used 14,539 tokens over 12 trials. Its 9,143 output tokens made it
the most expensive route per attempt. Each loop used more cached input. The
per-pass ranking changes because it includes failed attempts. On just the two
matched trials where LangChain4j and Code Mode both passed, Code Mode used
1,848 tokens versus 3,712 but cost $0.00058240 versus $0.00024186 at list prices.
Both were the base recovery case. A small, successful subset cannot estimate
the cost of handling every incoming request.

## SQL and dependent service calls

| Route | Right | Model calls / question | Tokens / question | List USD / question | Median time |
| --- | ---: | ---: | ---: | ---: | ---: |
| Embabel Code Mode (GraalVM) | 8/8 (100%) | 1.0 | 874 | $0.00023292 | 3.285 s |
| Embabel tools | 7/8 (87.5%) | 3.0 | 3,210 | $0.00038730 | 3.927 s |
| Spring AI tools | 7/8 (87.5%) | 3.4 | 3,869 | $0.00044161 | 4.694 s |
| LangChain4j tools | 7/8 (87.5%) | 3.2 | 3,569 | $0.00042189 | 4.818 s |

| Route | Wrong / errors / refusals | Model calls | Completed / attempted reads | Uncached input | Cache reads | Cache writes | Output | Tokens / pass | USD / pass |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Code Mode (GraalVM) | 0 / 0 / 0 | 8 | 26 / 26 | 4,084 | 0 | 0 | 2,910 | 874.2 | $0.00023292 |
| Embabel tools | 1 / 0 / 0 | 24 | 26 / 26 | 12,044 | 6,497 | 4,644 | 2,497 | 3,668.9 | $0.00044262 |
| Spring AI tools | 1 / 0 / 0 | 27 | 27 / 27 | 10,030 | 11,291 | 6,392 | 3,236 | 4,421.3 | $0.00050470 |
| LangChain4j tools | 1 / 0 / 0 | 26 | 26 / 26 | 10,986 | 8,651 | 6,048 | 2,868 | 4,079.0 | $0.00048216 |

The [SQL ledger](../services/flows/follow-up/pilot/four-sql.jsonl) contains 32 fresh
trials. “Right” requires the ordered report and the audited reads. For each route,
divide all tokens or estimated spend by the number right to get usage per pass.
“Reads” counts proxy entries and completions. Invalid tool requests rejected before
proxy entry can consume model turns without increasing this count.

| Route | Cross-service passes | Tokens / cross-service attempt | Tokens / empty attempt | Tokens / query-only attempt |
| --- | ---: | ---: | ---: | ---: |
| Code Mode (GraalVM) | 4/4 | 904.75 | 913.00 | 774.50 |
| Embabel tools | 3/4 | 4,442.00 | 2,001.00 | 1,956.00 |
| Spring AI tools | 3/4 | 4,469.25 | 4,565.00 | 1,971.00 |
| LangChain4j tools | 3/4 | 4,418.75 | 3,485.00 | 1,954.00 |

On the original and pending-order cases the three tool loops were within 1.2% of
each other in average tokens. They each used four model calls per attempt. Code Mode
averaged 905 tokens in one call and made the subsequent decisions inside the worker.
The empty-store control accounts for much of the difference among tool loops.
In the first empty-store repeat Spring AI used five model calls, LangChain4j four
and Embabel two. Each reached the SQL proxy just once. In the second all used two.

The first pending-order run sent C24 to team-amber instead of review-27 in both
Embabel and LangChain4j. Spring AI returned the right original-data report but
also requested an unnecessary offer for C17. All four routes passed both controls.

## LangChain4j on the earlier GPT-4.1 mini SQL controls

Only LangChain4j ran in this supplemental batch. Compare it with the
[historical mini controls](matched-pilot.md) separately from GPT-6 Luna.
LangChain4j passed neither variant. Seven reports failed grading, six responses
failed decoding and three trials ended with an illegal state after six turns.
Provider prompt totals include cache reads. The mini API did not report a separate
write count. The accounting uses the historical mini rate for non-read input.

### [Original prompt](../services/flows/follow-up/pilot/mini-lc-0.jsonl)

| Route | Right | Model calls / question | Tokens / question | List USD / question | Median time |
| --- | ---: | ---: | ---: | ---: | ---: |
| LangChain4j tools | 0/8 (0%) | 3.4 | 2,876 | $0.00146110 | 5.575 s |

| Route | Wrong / errors / refusals | Model calls | Completed / attempted reads | Uncached input | Cache reads | Cache writes | Output | Tokens / pass | USD / pass |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| LangChain4j tools | 5 / 3 / 0 | 27 | 30 / 32 | 19,658 | 1,024 | unreported | 2,327 | n/a | n/a |

### [Structured report with SQL hint](../services/flows/follow-up/pilot/mini-lc-1.jsonl)

| Route | Right | Model calls / question | Tokens / question | List USD / question | Median time |
| --- | ---: | ---: | ---: | ---: | ---: |
| LangChain4j tools | 0/8 (0%) | 4.2 | 5,090 | $0.00242440 | 9.016 s |

| Route | Wrong / errors / refusals | Model calls | Completed / attempted reads | Uncached input | Cache reads | Cache writes | Output | Tokens / pass | USD / pass |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| LangChain4j tools | 2 / 6 / 0 | 34 | 17 / 23 | 25,008 | 10,496 | unreported | 5,214 | n/a | n/a |

## Application changes

- For a new calculation over existing fields, the application can keep its registered
  Action and Spring service implementations. In the [pair example](../services/flows/recovery/four-recovery.jsonl)
  the model wrote the search over alternatives. The fixed version keeps that search
  in reviewed, compiled code.
- For a new fact or privileged operation, the application owner must still expose
  and authorize it. A program cannot discover arbitrary methods through a Spring
  context in the worker. Scope, service descriptions, business validation and
  worker maintenance remain application responsibilities.
- For a stable rule, enforce it at the service boundary. The earlier
  [deadline check](recovery-pilot.md#the-deadline-failure) illustrates a failure
  that valid JSON and a functioning sandbox cannot prevent.

## Protocol frozen before the four-way run

Use the [SQL cases and graded sequence](matched-pilot.md#protocol-frozen-before-paid-requests)
and [recovery questions](recovery-pilot.md#the-requests) without changing their prompts,
data, deadlines, tool limits or expected answers. Each combination runs twice, with a
new Spring fixture and conversation each time. Use GPT-6 Luna with reasoning effort
none, strict structured output and the original SQL hint. Compare the registered
Code Mode Action in a fresh GraalVM worker, default Embabel loop, Spring AI ChatClient
and LangChain4j 1.25.0 AiServices. Run 32 SQL and 48 recovery trials. Reverse the SQL
route order for repeat two. Rotate the first recovery route by case, reversing the
rotated sequence on repeat two. Report both pilots separately.

The [LangChain4j adapter](../services/examples/scenarios/PilotLangChain.kt) registers
ToolSpecifications and ToolExecutors. AiServices chooses when to call the model and
dispatches its tool requests. The adapter translates its message history to the common
HTTP adapter, preserving call IDs and tool replies. All three tool loops present
the same definitions and use the same callbacks. Code Mode receives signatures,
writes JavaScript once and calls the scoped services via the worker. The host checks
its call and release policy. Tool loops call the shared catalog directly. The measurements apply
to these configurations with a common model adapter. Vendor transport defaults may differ.

Count an answer only if its typed, ordered rows and audited calls pass. Include errors
and incorrect answers in total usage. Report tokens and list cost per attempt and per
correct result, leaving the latter undefined for zero passes. Use the recorded API
counters, including cache reads and writes. Actual charges are unknown. Measure elapsed
wall time through fixture setup, model calls and execution including process startup.
Use the [same accounting](matched-pilot.md#gpt-6-luna-result) as the earlier pilot.

The two changed requirements are regional selection and constrained pair allocation.
Report passes out of eight, the number of new jobs passing all four trials, and marginal
application lines against the frozen fixed implementation. Replay every complete
recovery draft against all six [additional portfolios](../services/flows/recovery/holdout.json)
in GraalVM without filtering late products. Report initial failures separately.
These portfolios were already available to the experimenter and stay out of the model prompt.
Replay measures reuse. It provides no estimate of fresh generation or human time saved.

Run two supplemental LangChain4j SQL controls on GPT-4.1 mini (2025-04-14), original
prompt and structured with the SQL hint. These 16 attempts extend historical controls
and are separate from the four-way comparison. Across the 96 planned attempts allow
at most 576 HTTP requests, six per attempt, 16 KiB request bodies and 1,024 output
tokens each, with 45-second timeouts. No configured retries or replacement trials.
Stop on authentication, permission, model availability or rate-limit errors.

## Run record

On 2026-12-21 UTC the 80 GPT-6 Luna trials used 196 API requests, 212,321 tokens
and an estimated $0.021603455. The 16 GPT-4.1 mini controls used 61 requests,
63,727 tokens and an estimated $0.031084. All 257 responses were HTTP 200.
No model refusals were recorded. The $0.052687455 total uses the
[previously recorded rates](matched-pilot.md#second-model-protocol). It excludes
infrastructure, development time and subscriptions. No invoice was available.

The host used Temurin 21.0.13.1, Maven 3.10.3 and macOS ARM64. The GraalVM
worker used Temurin 25.0.5.1 and the Community JS isolate 25.6.5.1. A clean
offline build in a separate directory passed 258 prototype tests across 79 suites
with 61 optional skips, plus nine standalone evaluator tests. That build overlapped
the supplemental mini controls, so their timings are particularly sensitive to load.
These are small samples with repeated cases. The earlier Rhino runs used different
generations and cache histories. The change in scores cannot be attributed to
the sandbox. The experiment compares tool loops and generated code on these
fixtures. It does not establish JVM exclusivity or a general framework ranking.

## Reproduce

Use the [matching framework snapshot](../README.md#build-and-run) and follow the
[GraalVM worker setup](../providers/javascript-isolate/README.md#run-the-worker-checks).
Run from `code-mode-prototypes` with JDK 21 on the host and `CODE_MODE_GRAAL_HOME`
set to the JDK 25 home. Keep author credentials out of the worker.

For an offline check, leave all paid flags unset. The Python checker recalculates
the published figures, cross-checks the recovery oracle and verifies each replay
against the additional portfolios. SQL ordering and per-customer arguments are
checked during execution. The SQL ledger alone retains operation names and reports
but lacks the complete call arguments needed to regrade every dependency.

```sh
python3 tools/check-four-way.py
python3 tools/test_summarize_pilot.py
CODE_MODE_GRAAL_REPLAY=services/flows/recovery/four-recovery.jsonl \
  mvn '-Dtest=FollowUpPilotTest#nativeLoopsUseTheSameToolsAndConsumeAReply,ChangePilotTest#nativeLoopsDeliverTheSameThreeReads,HoldoutTest#replayGraalDrafts' test
cmp target/graal-results.json services/flows/recovery/graal-results.json
```

The following commands incur API charges. Supply `OPENAI_API_KEY` in the environment.
Use unused output names. These commands leave the checked-in results untouched.

```sh
(
  set -e
  export CODE_MODE_MATRIX=graal-four CODE_MODE_PILOT_PROVIDER=openai
  CODE_MODE_MATCHED_PILOT=1 CODE_MODE_PILOT_OPENAI_MODEL=gpt-6-luna \
    CODE_MODE_PILOT_STRUCTURED=1 CODE_MODE_PILOT_OUTPUT=target/four-sql.jsonl \
    mvn '-Dtest=FollowUpPilotTest#paid' test
  CODE_MODE_CHANGE_PILOT=1 CODE_MODE_CHANGE_OUTPUT=target/four-recovery.jsonl \
    mvn '-Dtest=ChangePilotTest#paid' test
  for mode in 0 1; do
    CODE_MODE_MATRIX=langchain4j CODE_MODE_MATCHED_PILOT=1 \
      CODE_MODE_PILOT_OPENAI_MODEL=gpt-4.1-mini-2025-04-14 \
      CODE_MODE_PILOT_STRUCTURED="$mode" CODE_MODE_PILOT_OUTPUT="target/mini-lc-$mode.jsonl" \
      mvn '-Dtest=FollowUpPilotTest#paid' test
  done
)
```

Use `python3 tools/summarize-pilot.py --provider openai-luna --markdown target/four-sql.jsonl`
for a fresh SQL summary. Substitute the recovery file for the second table and
`--provider openai` for each mini file. Before replay, inspect the generated source.
The sandbox limits execution but cannot verify that a business rule was implemented correctly.
