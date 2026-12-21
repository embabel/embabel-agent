# Matched follow-up pilot

## GPT-6 Luna with LangChain4j and the GraalVM worker

This [four-way run](four-way-pilot.md) repeated every route and case with fresh
model requests. Code Mode ran each new program in the [GraalVM worker](../providers/javascript-isolate/README.md#service-worker).
The original Rhino experiments follow separately.

| Route | Right | Model calls / question | Tokens / question | List USD / question | Median time |
| --- | ---: | ---: | ---: | ---: | ---: |
| Embabel Code Mode (GraalVM) | 8/8 (100%) | 1.0 | 874 | $0.00023292 | 3.285 s |
| Embabel tools | 7/8 (87.5%) | 3.0 | 3,210 | $0.00038730 | 3.927 s |
| Spring AI tools | 7/8 (87.5%) | 3.4 | 3,869 | $0.00044161 | 4.694 s |
| LangChain4j tools | 7/8 (87.5%) | 3.2 | 3,569 | $0.00042189 | 4.818 s |

[All 32 trials](../services/flows/follow-up/pilot/four-sql.jsonl) include the
generated programs, individual model counters and completed service names.
The [supplemental mini runs](four-way-pilot.md#langchain4j-on-the-earlier-gpt-41-mini-sql-controls)
used LangChain4j on both earlier SQL prompts. It passed 0/8 on each.

## Earlier GPT-6 Luna run · four cases, two runs each

Code Mode averaged **864 tokens per question**, about 73% fewer than either tool loop.
It passed all eight trials. The program chose subsequent reads inside the worker, so
intermediate service replies stayed out of the model conversation.

| Route | Right | Model calls / question | Tokens / question | List USD / question | Median time |
| --- | ---: | ---: | ---: | ---: | ---: |
| Embabel Code Mode | 8/8 (100%) | 1.0 | 864 | $0.00022780 | 2.913 s |
| Embabel tools | 7/8 (87.5%) | 3.0 | 3,216 | $0.00040731 | 3.926 s |
| Spring AI tools | 5/8 (62.5%) | 3.0 | 3,204 | $0.00038459 | 4.104 s |

Each route attempted the same synthetic outreach cases, including an empty store and a
query-only control. “Right” requires both the typed answer and the required service calls
in dependency order. The means include failed trials. Calls count model requests.
Tokens include input, cache reads, cache writes and output, counting each once.
Time covers the whole trial, including local worker startup for Code Mode. Prices are
API list estimates. Actual charges are unknown.

Across these same trials, the estimated **cost per correct result** was $0.000228 for
Code Mode, $0.000465 for Embabel tools and $0.000615 for Spring AI. This divides all
model spend by the number of passes. The table divides by all eight attempts instead.
On GPT-4.1 mini, no route passed a nonempty case. The result depends on the model and workload.
[GPT-6 Luna results and matched cross-service pairs](#gpt-6-luna-result)

For a separate measure of developer effort, see [application lines for outreach and refund
escalation](application-lines.md). Those examples use direct method annotations and include
LangChain4j and an Action with fixed SQL. They are outside the paid matrices below.
The [scoped-proxy replay](application-lines.md#one-context-one-program-changing-targets)
shows how the generated refund program follows changing targets in one Spring context.

<details>
<summary>GPT-4.1 mini per-question results for both prompt variants</summary>

Each matrix used the same four cases and two repeats. All passing trials had empty
results. These costs include incorrect answers and errors.

**Original prompt**

| Route | Right | Model calls / question | Tokens / question | List USD / question | Median time |
| --- | ---: | ---: | ---: | ---: | ---: |
| Embabel Code Mode | 2/8 (25%) | 1.0 | 745 | $0.00063720 | 3.278 s |
| Embabel tools | 0/8 (0%) | 2.8 | 2,277 | $0.00117730 | 4.134 s |
| Spring AI tools | 0/8 (0%) | 3.4 | 2,862 | $0.00148570 | 5.053 s |

**Structured output and SQL guidance**

| Route | Right | Model calls / question | Tokens / question | List USD / question | Median time |
| --- | ---: | ---: | ---: | ---: | ---: |
| Embabel Code Mode | 2/8 (25%) | 1.0 | 947 | $0.00089780 | 5.683 s |
| Embabel tools | 0/8 (0%) | 2.6 | 2,533 | $0.00134200 | 4.783 s |
| Spring AI tools | 2/8 (25%) | 4.0 | 4,505 | $0.00212675 | 7.099 s |

</details>

## Protocol frozen before paid requests

Run two repeats of four cases across three routes. Each trial gets a new Spring fixture and conversation. Run in Code Mode, Embabel, Spring AI order in the first repeat and reverse that order in the second. The source and task are the same across repeats. Changes in data are hidden from the model.

| Case | Expected ordered rows (customer, score, route) | Expected reads |
| --- | --- | --- |
| Original | C17 1000 team-violet, C24 1000 review-27, C39 600 review-12 | One SQL, two incidents, one support, two offers |
| Pending order | C24 1000 review-27, C17 750 review-41, C39 600 review-12 | One SQL, one incident, three offers |
| Empty | No rows | One SQL |
| Query only | C17 1000 none, C24 1000 none, C39 600 none | One SQL |

The fixture checks the SQL result and the order of dependent calls as well as the typed report. A syntactically valid report with an answer or call trace that fails the oracle is wrong. Separate provider refusal, transport/execution/format error, and wrong results. Count every attempted model turn, including failures. Retain provider usage verbatim for the four categories used in accounting, using null when a field is unavailable. Never treat missing input or output tokens as zero.

Use Claude Haiku 4.5 (`claude-haiku-4-5-20251001`), temperature 0, 1,024 output tokens per request, 45-second request timeout, at most six requests and 16 KiB of serialized request data per trial, and no configured retries or prompt caching. The matrix caps at 144 API requests and 147,456 output tokens. At normal list prices, 144 responses with 16,384 input tokens apiece and the full output allowance would cost $3.10. That input figure is a budgeting scenario, since the byte bound applies to serialized requests and the provider adds framing. Only provider-reported tokens enter the results. Abort the matrix on a provider authentication, access, model availability or rate-limit error.

## Routes

- Code Mode runs the registered `FollowUpAgent` Action and authors fresh JavaScript on every trial. It uses the test-local Rhino child JVM. Worker startup is inside trial elapsed time and outside model-call elapsed time. No program is retained between trials.
- Embabel uses its default tool loop and native provider tool calls through a test `LlmMessageSender`.
- Spring AI 2.0.3 uses its normal `ChatClient` tool-calling advisor. Its dynamic calls and the Embabel calls receive the same tool definitions and callbacks.

The same test Anthropic Messages adapter captures usage at the HTTP boundary for all three. All routes call the synthetic services through the same Spring proxies and catalog bindings. The local guest route also applies the sandbox's dispatch and release checks. The conventional routes have equivalent fixture access, service validation and per-tool call limits, with separate dispatch implementations. The test does not establish policy parity for restricted workloads. Tool schemas and result history are part of the conventional prompts; positional API signatures and JavaScript rules are part of authoring. The test retains these differences.

Pricing is an estimate at standard Claude API list prices in USD per million tokens. Use $1 base input, $5 output, $0.10 cache reads and $1.25 five-minute cache writes. A one-hour cache write costs $2. The pilot requests no cache writes and records the provider's write count. An unexpected nonzero cache-write count needs separate duration accounting before pricing. Actual billed amounts and subscription costs are outside this measurement. [Claude Haiku 4.5](https://platform.claude.com/docs/en/models/haiku-4-5/overview)

## Anthropic attempt

The authorized Claude API credential returned HTTP 401 (`authentication_error`) on the first recorded Code Mode request at 22:37:41 UTC on December 20, 2026. The adapter observed the response in 270 ms. No model answer or usage fields were returned and no service call ran. The matrix stopped before either conventional route. The [sanitized failure record](../services/flows/follow-up/pilot/access-failure.jsonl) retains the observed request fields. Trial start and elapsed time are unavailable in that extract.

The preceding harness invocation created 24 errored case records between 22:37:09 and 22:37:14 UTC. A recorder bug threw when the response omitted model metadata. That invocation lost the HTTP statuses and usage before writing its case records, so the number of requests received by the provider, token usage and charges for that invocation are unknown. The recorder now preserves missing values and aborts on access or rate-limit errors. Neither invocation supports a claim about relative cost, speed or accuracy.

## Offline verification and scope

The offline tests use scripted model replies to verify that both dynamic loops see the same tool names, descriptions and schemas, call the catalog through the proxied SQL service and pass its reply back into the conversation. The prior recordings cover the historical JavaScript and text-adapted loops. They remain separate from this pilot. The test fixtures use known synthetic variations. There was no independent held-out team workload, denied workload, batch control, generic sandbox tool, MCP or remote timing trial, or Lisp comparison.

The framework snapshot build and both historical replay tests also completed on a private Linux fleet verify job against the rebased tip. The execution used a protocol 2 bundle. The queued adapter cook was cancelled before execution, and the adapter was implemented locally.

## Reproduce

Run from the review worktree using a current Maven and JDK 21. The build stamp flag accommodates linked Git worktrees.

```sh
mvn -Dmaven.gitcommitid.skip=true -pl embabel-agent-api -am -DskipTests install
cd code-mode-prototypes
mvn -Dtest=FollowUpActionTest#local,FollowUpLoopsTest#recorded,FollowUpPilotTest test
python3 tools/summarize-pilot.py services/flows/follow-up/pilot/access-failure.jsonl
```

For the live matrix, supply a valid Claude API credential as `ANTHROPIC_API_KEY` in the execution environment. The output file must be new. Put it outside the Maven target directory if a later clean build could remove it.

```sh
CODE_MODE_MATCHED_PILOT=1 CODE_MODE_PILOT_OUTPUT=target/new-pilot-usage.jsonl \
  mvn -Dtest=FollowUpPilotTest#paid test
python3 tools/summarize-pilot.py target/new-pilot-usage.jsonl
```

One output row represents one trial. The process appends each row before starting the next trial and can end with a partial matrix. The summarizer reports observed token subtotals and counts of missing values. It computes cost per correct answer across all trials, including failures, only when the group has complete usage and at least one correct answer. The median covers recorded trial elapsed times. Compare cases individually before using route aggregates.

## Low-cost OpenAI replication protocol

Use the same frozen cases, two repeats, oracle and route ordering with `CODE_MODE_PILOT_PROVIDER=openai`.
Pin `gpt-4.1-mini-2025-04-14` through OpenAI Chat Completions for all three routes, with temperature 0,
native function calling, 1,024 completion tokens, and the same six-request, 16 KiB and 45-second limits.
The 144-request budgeting scenario is approximately $1.18 at 16,384 input and 1,024 output tokens each;
measure spend from provider usage. OpenAI's prompt total includes cached inputs. Subtract the reported
cache reads to obtain uncached input. OpenAI does not report a separate cache write token field via
this endpoint. Price the observed usage at $0.40 uncached input, $0.10 cached input, and $1.60 output
per million tokens. [GPT-4.1 mini pricing](https://developers.openai.com/api/docs/models/gpt-4.1-mini)

Codex CLI serves as an access and usage smoke test. The ChatGPT sign-in rejected GPT-5.4 mini and the
successful GPT-6.2 Sol one-word smoke test returned 21,308 input tokens and 5 output tokens, with no cache
reads. The matched replication uses direct API calls to a cheaper shared model with native tool definitions.
Codex subscription usage is outside the benchmark price estimate.

### Sensitivity protocol

A separate 24-trial matrix uses the same model, oracle, cases, counterbalanced route order and budgets.
Set `CODE_MODE_PILOT_STRUCTURED=1`. Every route gets the same SQL instruction to aggregate lines and
refunds by order before joining and count each net order once. The API constrains the final output to
a strict JSON schema in every route, containing JavaScript source for Code Mode and typed report rows
for the tool loops. Native tool calls remain available on the conventional routes. The first matrix
motivated this post-hoc sensitivity check. Report each matrix independently. The two prompt changes
are paired, so the check cannot attribute a change in outcome to either one alone.

### Original replication result

All 24 trials completed with 57 successful HTTP responses. The table includes usage from
wrong answers and errors. An unavailable cost per correct answer indicates zero correct answers.
“Service calls” counts proxy entries and can exceed completed calls after a service error.

| Route | Correct / 8 | Wrong | Errors | Model requests | Uncached input | Output | Cache reads | Service calls | Median trial | List-price USD | USD / correct |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Code Mode | 2 | 6 | 0 | 8 | 3,700 | 2,261 | 0 | 28 | 3.278 s | 0.0050976 | 0.0025488 |
| Embabel | 0 | 4 | 4 | 22 | 16,438 | 1,777 | 0 | 31 | 4.134 s | 0.0094184 | unavailable |
| Spring AI | 0 | 5 | 3 | 27 | 20,618 | 2,274 | 0 | 32 | 5.053 s | 0.0118856 | unavailable |

The total list-price estimate was $0.0264016. Both correct Code Mode trials were empty results.
On both original-data repeats, all three routes returned 1,750 for C17 in the typed report, versus
the oracle's 1,000. The conventional errors include invalid final JSON and service or tool-call-limit
failures. All seven errors and 15 wrong answers count against correctness. No model refusals occurred.
The spend reduction across attempts does not establish equivalent-answer savings on this matrix.
[Per-trial usage and results](../services/flows/follow-up/pilot/openai-original.jsonl)

### Second-model protocol

Run the structured sensitivity protocol with the same 24 trials and budgets on `gpt-6-luna` to check
whether the result depends on GPT-4.1 mini. Use `CODE_MODE_PILOT_OPENAI_MODEL=gpt-6-luna`, Chat
Completions, and reasoning effort `none` to enable native function calling. The service exposes this
model name without a dated snapshot. Omit temperature for Luna. Compare the three routes within
the model and report the GPT-4.1 mini and Luna results separately. Luna's standard list-price rates
per million tokens are $0.10 uncached input, $0.01 cache reads, $0.125 cache writes and $0.50 output.
Subtract provider-reported reads and writes from the inclusive prompt total before applying the
uncached rate. The same 144-request input and output budgeting scenario is $0.31 before cache-write
premiums. A separate access smoke test used 10 prompt and four completion tokens.
[GPT-6 Luna pricing and tool-calling support](https://developers.openai.com/api/docs/models/gpt-6-luna)

### GPT-4.1 mini sensitivity result

All 24 trials completed with 61 HTTP 200 responses and an estimated $0.0349324 in model usage.
Correct answers remained confined to the empty case. Code Mode and Spring AI each passed two trials.
Embabel passed zero. Service failures, result parsing errors and a tool-loop budget failure appear in the ledger. This matrix selected a
draft or report schema from the presence of tool callbacks. The Luna run binds the schema to the
route explicitly, so it continues enforcing the report shape even if a framework removes all callbacks.

| Route | Correct / 8 | Wrong | Errors | Model requests | Uncached input | Output | Cache reads | Service calls | Median trial | List-price USD | USD / correct |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Code Mode | 2 | 5 | 1 | 8 | 4,116 | 3,460 | 0 | 31 | 5.683 s | 0.0071824 | 0.0035912 |
| Embabel | 0 | 4 | 4 | 21 | 18,072 | 2,192 | 0 | 32 | 4.783 s | 0.0107360 | unavailable |
| Spring AI | 2 | 3 | 3 | 32 | 22,835 | 4,373 | 8,832 | 26 | 7.099 s | 0.0170140 | 0.0085070 |

[Per-trial usage and results](../services/flows/follow-up/pilot/openai-structured.jsonl)

### Reproduce OpenAI runs

Use an OpenAI API credential from the local environment. Run one matrix per output file. For the
first GPT-4.1 mini matrix omit the structured and model flags. For the GPT-4.1 mini sensitivity
matrix set the structured flag and omit the model flag. For Luna use both.

```sh
CODE_MODE_MATCHED_PILOT=1 CODE_MODE_PILOT_PROVIDER=openai CODE_MODE_PILOT_STRUCTURED=1 \
  CODE_MODE_PILOT_OPENAI_MODEL=gpt-6-luna CODE_MODE_PILOT_OUTPUT=target/new-luna-usage.jsonl \
  mvn -Dtest=FollowUpPilotTest#paid test
python3 tools/summarize-pilot.py --provider openai-luna target/new-luna-usage.jsonl
python3 tools/summarize-pilot.py --provider openai-luna --by-case target/new-luna-usage.jsonl
```

Rebuild the opening table from the saved ledger without model access. The tests compare
it with both published copies, include failed trials and check missing usage.

```sh
python3 tools/summarize-pilot.py --provider openai-luna --markdown services/flows/follow-up/pilot/openai-luna.jsonl
python3 tools/test_summarize_pilot.py
```

Use `--provider openai` for the two GPT-4.1 mini files. Rates are standard API list estimates.
The trial clock includes fixture setup, orchestration and worker startup where applicable.
These fixtures share a local dataset and grading oracle. Repeats measure variation on the same
fixtures, so they give no independent workload sample or confidence interval. The query control
runs through the same dynamic loops; a direct-return query tool could skip the final formatting
round trip and was outside this matrix.

### GPT-6 Luna result

All 24 trials completed with 56 HTTP 200 responses. Total list-price model usage was $0.00815760.
A correct trial passed the typed answer and audited call sequence. The table includes wrong answers
and execution errors in the usage numerator.

| Route | Passes / 8 | Typed answers matching oracle / 8 | Wrong | Errors | Requests | Uncached input | Output | Cache reads | Cache writes | Proxy entries | Median trial | List-price USD | USD / correct |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Code Mode | 8 | 8 | 0 | 0 | 8 | 4,084 | 2,828 | 0 | 0 | 26 | 2.913 s | 0.00182240 | 0.00022780 |
| Embabel | 7 | 7 | 0 | 1 | 24 | 13,013 | 2,650 | 5,444 | 4,622 | 26 | 3.926 s | 0.00325849 | 0.00046550 |
| Spring AI | 5 | 7 | 3 | 0 | 24 | 12,039 | 2,466 | 6,531 | 4,596 | 26 | 4.104 s | 0.00307671 | 0.00061534 |

Spring AI produced the right typed report on both original-data trials but failed the required
dependency order, offering a route before checking the incident. It also returned the wrong
route for C24 on one pending-order trial. The Embabel empty-case error recorded two model tool-call responses and one SQL proxy entry
before an `IllegalStateException`. The ledger has no arguments for calls rejected before proxy entry. No model refusals occurred.

For the cross-service requests where each pair passed the same case and repeat:

| Matched baseline | Pairs | Code Mode tokens | Baseline tokens | Code Mode list-price USD | Baseline list-price USD | Lower model cost |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Embabel | 4 | 3,580 | 17,680 | 0.00095320 | 0.00198079 | 52% |
| Spring AI | 1 | 889 | 4,389 | 0.00023530 | 0.00050861 | 54% |

Matched-pair tokens sum uncached input, cache reads, cache writes and output. The Spring AI pair
contains one observation. Both paired comparisons exclude failed answers, which remain in the
aggregate cost-per-correct figures above. Code Mode's one authoring request keeps intermediate
service replies in the application, while both dynamic tool loops pass replies back to the model.
All routes attempted the same number of proxy calls in aggregate. The figures exclude the price
of operating application and worker infrastructure. They support a bounded comparison on these
fixtures, with the selected model and common SQL guidance.

The three matched matrices contain 72 trials and 174 successful API responses, with a combined
standard list-price estimate of $0.06949160. Smoke requests and the earlier Claude access
failures are separate. Actual billed amounts were unavailable.
[Per-trial usage and results](../services/flows/follow-up/pilot/openai-luna.jsonl)
