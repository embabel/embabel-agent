# Can a new request introduce a new algorithm?

## Four-way repeat with GraalVM and LangChain4j

| Route | Right | Model calls / question | Tokens / question | List USD / question | Median time |
| --- | ---: | ---: | ---: | ---: | ---: |
| Embabel Code Mode (GraalVM) | 12/12 (100%) | 1.0 | 1,212 | $0.00042592 | 5.478 s |
| Embabel tools | 1/12 (8.3%) | 2.0 | 1,874 | $0.00010583 | 1.849 s |
| Spring AI tools | 3/12 (25%) | 3.2 | 3,641 | $0.00014303 | 2.597 s |
| LangChain4j tools | 2/12 (16.7%) | 3.0 | 3,286 | $0.00013635 | 2.235 s |

| Route | Recovery | Regional median | Constrained pair | Changed jobs passed | New jobs passing all four trials |
| --- | ---: | ---: | ---: | ---: | ---: |
| Code Mode (GraalVM) | 4/4 | 4/4 | 4/4 | 8/8 | 2/2 |
| Embabel tools | 1/4 | 0/4 | 0/4 | 0/8 | 0/2 |
| Spring AI tools | 1/4 | 0/4 | 2/4 | 2/8 | 0/2 |
| LangChain4j tools | 2/4 | 0/4 | 0/4 | 0/8 | 0/2 |

See [the four-way study](four-way-pilot.md) for the new ledgers, replay checks and
cost per correct answer. The figures below preserve the earlier Rhino pilot and its
separate prefetch and deadline experiments.

## Original three-route experiment


**Yes, within the operations and result type the application already provides.**
One Embabel Action generated JavaScript for three different decisions. It passed 10 of
12 live trials with no new Action or service method per request. The two conventional
tool loops could also attempt all three tasks without application edits. They passed
fewer trials on this model. The experiment does not establish that they require new tools.

There is a consequential limit. Four generated programs that looked right on the
original data **silently returned empty queues on every nonempty holdout**.
The [deadline experiment](#the-deadline-failure) shows why a stable eligibility rule
can be worth keeping in a business service.

## Live results

GPT-6 Luna, three jobs, two customer portfolios, two fresh runs of every combination.
The first three rows are the matched experiment. PREFETCH is a later control in which
the application reads the data for the model. All means include failures.

| Route | Right | Model calls / question | Tokens / question | List USD / question | Median time |
| --- | ---: | ---: | ---: | ---: | ---: |
| Embabel Code Mode | 10/12 (83.3%) | 1.0 | 1,268 | $0.00045413 | 5.408 s |
| Embabel tools | 0/12 (0%) | 2.0 | 1,864 | $0.00015120 | 1.804 s |
| Spring AI tools | 2/12 (16.7%) | 3.4 | 3,885 | $0.00018009 | 2.843 s |
| PREFETCH | 0/12 (0%) | 1.0 | 899 | $0.00011423 | 1.047 s |

Right means an exact ordered typed report and one completed call to each service,
with no additional entries into the proxies. Calls in the table count model requests.
Token counts include cache reads, cache writes, uncached input and output once each.
Times include the new fixture, model and execution, including local child JVM startup
for Code Mode. The tool loops can return quickly with an error.

| Route | Pass / wrong report / error | Model requests | Uncached input | Cache reads | Cache writes | Output | Total tokens | List USD | List USD per pass |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Code Mode | 10 / 0 / 2 | 12 | 5,396 | 0 | 0 | 9,820 | 15,216 | 0.00544960 | 0.00054496 |
| Embabel tools | 0 / 4 / 8 | 24 | 5,624 | 10,528 | 5,230 | 986 | 22,368 | 0.00181443 | undefined |
| Spring AI tools | 2 / 10 / 0 | 41 | 5,675 | 36,125 | 3,139 | 1,680 | 46,619 | 0.002161125 | 0.00108056 |
| Prefetched data | 0 / 12 / 0 | 12 | 10,058 | 0 | 0 | 730 | 10,788 | 0.00137080 | undefined |

Code Mode used 32% fewer tokens per attempt than Embabel tools and 67% fewer than
Spring AI. **It cost more per attempt than either.** Writing JavaScript consumed
more output tokens, and the loops used substantial cached input. Across all trials
Code Mode cost about half as much per pass as Spring AI. That denominator has only
two Spring AI passes. On the **two pairs where both passed**, Code Mode spent
$0.00061040 for 1,904 tokens, Spring AI $0.000400305 for 10,828 tokens. Both pairs
were the same recovery question on the original portfolio. There was no jointly
correct pair for classic Embabel.

Across all four model routes the 89 HTTP responses used 94,991 tokens, estimated
$0.010795955 at [standard GPT-6 Luna API rates](https://developers.openai.com/api/docs/models/gpt-6-luna).
Rates per million were $0.10 uncached, $0.01 read, $0.125 write and $0.50 generated.
Actual charges, subscriptions, worker infrastructure and experiment development are
outside these figures. All responses were HTTP 200. No refusals were observed.
[Matched ledger with generated source](../services/flows/recovery/live.jsonl) ·
[Prefetch ledger](../services/flows/recovery/prefetch.jsonl)

## The requests

A retention team needs to decide whom to contact and which substitute product to
recommend. Three Spring beans supply six prior months of spending and the current
month, open complaint IDs, and replacement stock with margins and delivery estimates.
The application makes the same three batch reads available for all jobs. No service
calculates a loss, ranks accounts, computes a median or optimizes a pair.

Exclude open complaints and spending drops of 30% or less. A product must be in
stock, contribute at least 20 cents of margin and arrive by the customer's deadline.
Use the lost spend in cents as the score and the product SKU as the route.

| Business question | Algorithm | Code Mode | Embabel tools | Spring AI | Prefetch |
| --- | --- | ---: | ---: | ---: | ---: |
| Who qualifies for outreach? | Join all three lists, select the best feasible margin per customer, sort by loss | 4/4 | 0/4 | 2/4 | 0/4 |
| Who best represents each region? | Compute the median qualifying loss per region, choose the nearest customer and break ties by ID | 4/4 | 0/4 | 0/4 | 0/4 |
| We have two slots. Which pair should get them? | Require different regions and SKUs, maximize combined loss, then margin, then break ties lexicographically | 2/4 | 0/4 | 0/4 | 0/4 |

For example, C1 and C2 both prefer SKU X. C2 has no alternative. The best pair
assigns A to C1 and X to C2. A Spring AI response assigned X twice. A classic Embabel
response assigned A to C2, which had no such offer. The successful JavaScript
enumerated feasible assignments. The two failed JavaScript generations hit the
1,024-token completion limit before a program could run.

The [fixture, exact questions and expected answers](../services/examples/scenarios/ChangeFixture.kt)
were frozen before the paid comparison. The unchanging Action uses
`context.codeMode().createObject<FollowUpReport>(request.content)`. The Spring
scanner discovers the three annotated reads. The registered scope limits the author
to those views. JavaScript calls `accounts.history()`, `care.blocked()` and
`stock.options()` through the retained Spring proxies. The worker receives their
results. The authoring model only receives descriptions and the question.

This experiment deliberately fixes the three reads. It isolates the algorithm after
retrieval. The [earlier SQL pilot](matched-pilot.md) instead tested dependent service
selection, and the [scoped-proxy test](application-lines.md#one-context-one-program-changing-targets)
changed the underlying receivers in one Spring context. The synthetic requests here
were written for this study. They were never independent customer submissions.

## The deadline failure

Each of the ten complete programs passed on both initial portfolios in offline replay
(20/20). We then generated [six new portfolios](../services/flows/recovery/holdout.json)
without giving their author the draft sources. They include shuffled records, changed
IDs, uneven monthly values, ties, late shipments, empty results and cases where no pair
exists. The [independent solver](../tools/check-change-pilot.py) uses exact rational
arithmetic and enumerates candidate pairs. The fixed Kotlin solution passed 18/18
job and portfolio combinations.

| Saved program family | Complete drafts | Original holdout inputs | Same inputs with late products removed |
| --- | ---: | ---: | ---: |
| Recovery | 4 | 4/24 | 24/24 |
| Regional | 4 | 24/24 | 24/24 |
| Capacity | 2 | 12/12 | 12/12 |
| Total | 10 | 40/60 | 60/60 |

All four recovery drafts selected the highest margin before checking delivery.
They discarded the customer when the winner was late. Every nonempty holdout
offered a high-margin late product alongside an eligible substitute. The four
passing recovery replays all came from the empty case. Every wrong answer had the
right type and the right three proxy calls. Neither check established correctness.

As a **post-hoc diagnostic**, a four-line test helper filtered only the late stock
rows before constructing the fixture. The programs, grading and expected answers
stayed identical. All 20 errors disappeared. This simulates putting that invariant
upstream. It does not implement a production policy or estimate its deployment cost.
All 120 additional executions reused saved programs and spent zero model tokens.
They are correlated checks on ten drafts. Two truncated generations could not be
replayed. Tool answers were specific to their input data, so there is no comparable
new-data accuracy measurement for those routes.

[Generator](../tools/recovery-holdout.py) · [Replay test](../services/examples/scenarios/HoldoutTest.kt) ·
[Original results](../services/flows/recovery/holdout-results.json) ·
[Filtered results](../services/flows/recovery/on-time-results.json)

## Developer work and maintenance

**Human developer time was not measured.** The timed exercise used GPT-6 Luna as a
coding assistant. From its first request until the first passing local integration
test took **66.07 seconds**. This included 26.41 seconds of API waits, 11.01 seconds
of Maven compilation and tests, and 28.65 seconds of intervening wall time including
review, assembly and other concurrent work. The clock excludes designing the
experiment, building the harness, deployment, later holdout checks and production
review. It is a single observation, with no estimate of human hours saved.

Four requests generated a shared eligibility function and three Kotlin algorithms.
Two revisions removed an erroneous fastest-shipment filter and simplified the pair
tie-break logic. The final fixed code passed all six initial combinations. These six
development requests used 2,731 input and 1,527 output tokens, no cache reads or
writes, estimated $0.0010366. A fixed invocation uses no model. The
[development record](../services/flows/recovery/development.jsonl) includes the exact
prompts, discarded drafts, revisions and provider counters. [Build timing](../services/flows/recovery/build.jsonl)
and [filter experiment timing](../services/flows/recovery/filter-timing.json) are separate. The diagnostic edit through the first passing 60-replay check took
36.55 seconds on this machine, of which 26.01 seconds was build and test time.
That small test helper assumes the deadline is already available at the filter boundary.

| Approach | Adding the second and third jobs | What remains to maintain |
| --- | --- | --- |
| Fixed Kotlin Action | 25 and 42 lines respectively including one dispatch branch each, build and deploy | Explicit rules and regression tests per change. Stable execution is cheap. |
| Code Mode | No new application lines, Actions or service methods | Approved read surface, descriptions, worker, budgets and domain checks. Saved programs need regression checks when data or rules change. |
| Conventional tool loops | No new application lines, Actions or service methods | Tool contracts, repeated calls, history growth and validation of reports. A dedicated calculation tool is an option for recurring failures. |
| Prefetch | No further edits after wiring the three reads | Keep the data projection small and permissible to send to the model. The model still performs the arithmetic. |

The [fixed example](../services/examples/scenarios/FixedRecoveryTest.kt) has 115
nonblank application lines including braces, shared candidate data and the dispatcher,
excluding imports, tests and the benchmark job enum. The separate algorithms occupy
10, 24 and 41 lines. The incremental counts are a source decomposition, not observed
edits in a human study. Dynamic routes received the new questions as input. Prompt
writing, evaluation and remediation still take work. The [initial integration study](application-lines.md)
measured a different fixture and should not be added to these counts.

For occasional analysis, generating the algorithm can be useful. For a recurring
customer decision, keep eligibility and approval in reviewed application code. A new
permission, missing data source, required side effect or incompatible result type
still needs an application change on these paths.

## How distinctive is this on the JVM?

The broad claim that no other JVM framework supports model-written behavior over
existing Java capabilities is too strong. These are documentation and implementation
checks as of 21 December 2026. Only the three primary routes above were in the live
framework comparison.

| Public implementation | What the evidence supports |
| --- | --- |
| [Graal Script Agent](https://github.com/graalvm/graal-script-agent) | The closest counterexample. This early-preview Java library produces typed JavaScript or Python implementations of Java interfaces. The [manual](https://graalvm.github.io/graal-script-agent/latest/index.html) documents host capabilities, sandbox execution, reuse and Spring AI and LangChain4j model adapters. The application defines the extension contract. |
| [Spring AI with MCP and GraalJS](https://blog.rasc.ch/2026/04/codemode-java.html) | A working Java pattern for model-written JavaScript orchestrating MCP operations. The example supplies its own [JavaScript bridge](https://github.com/ralscha/blog2025/blob/main/codemode-java/demo/src/main/java/ch/rasc/codemode/demo/JsSandbox.java). This is application integration code. |
| [Quarkus and QuickJS](https://www.the-main-thread.com/p/quarkus-mcp-code-mode-quickjs) | A Java gateway can run JavaScript over MCP operations with validation. The published comparison replays supplied scripts. It does not measure live authoring. |
| [Spring AI](https://docs.spring.io/spring-ai/reference/api/tools.html), [LangChain4j](https://docs.langchain4j.dev/tutorials/tools/) and [Koog](https://docs.koog.ai/tools/) | Their conventional tool APIs allow dynamic choice of registered operations. These APIs can also expose a developer-supplied evaluator. The documentation reviewed does not establish equivalent automatic service discovery and execution as one agent step. |

A narrower claim supported on this branch is that an Embabel Action can request
a typed report, have a model author JavaScript against an approved view of existing
Spring services, and execute it with host callbacks through managed proxies.
The [scanner](../services/main/spring/EnableCodeModeServices.kt) requires annotated
reads. [Proxy target replacement](application-lines.md#one-context-one-program-changing-targets)
is exercised separately. We did not verify another framework offering that entire
combination out of the box. The search was bounded and the integration is a prototype. Priority remains unverified.

## Method and reproduction

The [pilot](../services/examples/scenarios/ChangePilotTest.kt) used the same question,
model, service data, call limits and report contract. Each task required all three services. Each repeat rotated the first route across cases and the second
repeat reversed each order. Every trial had a fresh conversation and Spring fixture.
Before the first live request we froze the fixture, six literal answers, fixed
implementation and checker in a signed commit. An isolated Linux fleet job rebuilt
the snapshot, passed three offline checks and reproduced the fixture export byte
for byte. A second implementation of the oracle in Python checked the recorded grades.
A clean local build with both replay checks enabled passed 253 tests across
78 suites with 58 skips. These are harness checks. Incorrect model outputs
remain in the study even when the test harness itself passes.

The [model adapter](../services/examples/scenarios/PilotOpenAi.kt) uses direct
Chat Completions, reasoning effort `none`, structured output, 16 KiB of serialized
request data and 45 seconds per request. The model name is undated. Every model
response had a 1,024-token cap. JavaScript and a final JSON report compete with
very different output lengths under that cap. Each Action authored once. The
[dynamic loops](../services/examples/scenarios/PilotToolLoops.kt) could batch calls
and use up to six model turns. They used identical native schemas and catalog
callbacks. These controls differ from the earlier SQL pilot in workload and prompt.

The model requested tools again in all eight classic Embabel errors after the
three reads had completed. Its immediate-throw policy stopped the loop. Spring AI
could feed callback failures back to the model. Proxy counts exclude duplicate
requests rejected before dispatch. The ledger records stop reasons and exception
types, without full tool-call arguments. The [later prefetch control](../services/examples/scenarios/RecoveryBatchTest.kt)
passed all three results directly in one user prompt. It removes call selection
and does not add a calculator. These observations compare specific configurations.
They cannot establish inherent framework reasoning quality or a general cost ranking.

Build the [matching snapshot](review-guide.md#build-order), then run from
`code-mode-prototypes`. The Python checks use only the standard library. The Maven
replay runs saved JavaScript in a local Rhino child JVM with the caller's OS permissions.
Review the saved source before running. Leave paid flags unset.

```sh
python3 tools/check-change-pilot.py
python3 tools/recovery-holdout.py | cmp - services/flows/recovery/holdout.json
CODE_MODE_CHANGE_REPLAY=services/flows/recovery/live.jsonl CODE_MODE_RECOVERY_HOLDOUT=1 \
  mvn -Dtest=ChangePilotTest,ChangeSnapshotTest,FixedRecoveryTest,RecoveryBatchTest,HoldoutTest test
cmp target/holdout-results.json services/flows/recovery/holdout-results.json
cmp target/on-time-results.json services/flows/recovery/on-time-results.json
```

For fresh paid runs, supply `OPENAI_API_KEY` through the environment and use new paths.
The main run has 36 trials and the later prefetch control has 12. The saved results
stay untouched. The runner records failed attempts and stops for access or rate-limit errors.

```sh
CODE_MODE_CHANGE_PILOT=1 CODE_MODE_CHANGE_OUTPUT=target/new-live.jsonl \
  mvn -Dtest=ChangePilotTest#paid test
CODE_MODE_RECOVERY_PREFETCH=1 CODE_MODE_CHANGE_OUTPUT=target/new-prefetch.jsonl \
  mvn -Dtest=RecoveryBatchTest#paid test
python3 tools/summarize-pilot.py --provider openai-luna --markdown target/new-live.jsonl
```
