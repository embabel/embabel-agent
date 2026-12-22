# Can a model write Lisp as reliably as TypeScript?

Haiku and Sonnet got every report right in both languages **after we allowed
two repairs**. On the first try, Haiku got 13/20 right in Lisp and 16/20 in
TypeScript. Sonnet got 9/10 and 10/10. The difference matters if you call
`context.codeMode().createObject<Report>()` once. The benchmark supplied the
repair loop.

The [first pilot](typed-lisp-pilot.md) saw a much bigger gap. GPT-6 Luna got
4/20 right in Lisp and 18/20 in **JavaScript**. We had turned reasoning off,
limited each completion to 1,024 tokens and required a JSON envelope. We changed
several things for this run, then repeated the Lisp trials with just the
reasoning setting changed.

**Keep the JVM interpreter as an opt-in default for reads.** Running without a
worker is useful. With these models TypeScript took fewer tokens and usually
needed fewer corrections. We would measure first-pass success on the
application's own requests before picking a default for everyone.

The numbers below describe the prompts at [the measured revision](https://github.com/embabel/embabel-agent/tree/9d56064969dbb5d0e7ceb87f8432e5d0cda6a4b7/code-mode-prototypes).
The [language services prototype](api-review.md#what-can-the-author-call)
subsequently removed placeholder calls and added the expected Lisp result type.
See the [follow-up experiment](language-services.md) for new measurements
on a single SQL and service request. It uses the actual Action authoring path
and one optional correction. It does not repeat this whole suite.

## Require a program

On 21 December 2026 we asked each model to write a program inside a registered
Embabel Action. Each trial used the same business question, service catalog,
read limits and Kotlin report type for that case. We alternated the language
order. Haiku ran each case twice and Sonnet once.

| Model | Language | First draft | Final | Model calls | Total tokens | Est. USD total | Median seconds |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Haiku 5.5 | Lisp | 13/20 | 20/20 | 27 | 288,128 | 0.060990 | 23.27 |
| Haiku 5.5 | TypeScript | 16/20 | 20/20 | 24 | 98,079 | 0.033923 | 14.81 |
| Sonnet 5.5 | Lisp | 9/10 | 10/10 | 11 | 90,205 | 0.258102 | 14.19 |
| Sonnet 5.5 | TypeScript | 10/10 | 10/10 | 10 | 22,750 | 0.114892 | 6.64 |

* **SQL followed by Spring calls.** One [query](../services/examples/scenarios/FollowUpActionTest.kt)
  computes net spend. The result determines whether to check an incident,
  look up the assigned support team or get an offer. We also changed an order,
  returned no rows and asked for the query alone. Both languages got the same
  hint to aggregate lines and refunds separately. Haiku got 4/8 right on its
  first Lisp draft and 7/8 in TypeScript.
* **Decisions across three services.** The [second Action](../services/examples/scenarios/ChangeFixture.kt)
  builds a recovery queue, selects a customer near each region's median loss
  or finds the best pair under two constraints. Each request ran against two
  portfolios. Haiku got 9/12 on the first draft in each language.

Most of Haiku's Lisp mistakes were about the report type. For example, a
program returned a list instead of an object containing `rows`. All four of
its TypeScript failures supplied a complete function where the compiler
expected the body. These are reasons to improve the instructions and the
adapter before blaming either language.

The full Lisp prompt included the interpreter's guide, built-ins, exact method
forms and application contracts. A separate Haiku run used the prototype's
shorter instructions. It scored 15/20 first and 20/20 final in 29 requests.
Eight of nine rejected drafts used the wrong service or method name. The
shorter prompt used 172,196 tokens and cost an estimated $0.062283, slightly
more than the long one. Repeated input was often cached. The shorter version
also used more reasoning tokens.

## What changed for Luna?

Both rows below used the same full Lisp instructions, user messages, checker
and repair policy. We sent no explicit completion cap. The only request
setting we changed was `reasoning_effort`. We ran the two groups separately.

| GPT-6 Luna | First draft | SQL final | Recovery final | Final | Model calls | Total tokens | Est. USD total |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Provider default | 4/20 | 8/8 | 8/12 | 16/20 | 43 | 261,573 | 0.036591 |
| `none` | 2/20 | 3/8 | 1/12 | 4/20 | 55 | 282,233 | 0.018340 |

With reasoning off, the checker refused 51 drafts before any read. Of those,
23 had unmatched delimiters and 13 mixed integers and floats. With the default
setting, 26 drafts failed checks, including eight delimiter errors. The API
reported 42,302 reasoning tokens compared with zero. The extra work paid off
here, especially on repairs. Changing the guide alone cannot explain the gap.

One Luna program passed the type checker and returned four regional selections
with empty customer IDs and zero scores. We counted it wrong and stopped.
Three trials never produced a valid program for the constrained pair.
A typed report still needs a business check.

## Let the model choose

We also gave Haiku the same ten cases with direct service tools and a choice
to use code if the reads were insufficient. We offered Lisp on one pass and
TypeScript on the other. A read-only analyst prompt asked for a final answer.
The question specified the JSON report shape. A separate tool could return
the language guide.

Haiku answered **20/20** correctly with **62 direct reads, zero guide lookups
and zero programs**. The two passes together used 165,353 tokens at an
estimated $0.024386. The instructions favored direct reads. This measures
answer quality when code is optional. It tells us nothing about the relative
quality of generated Lisp and TypeScript. For these small reports the direct
path was effective. The earlier [tool loop comparison](typed-lisp-pilot.md#five-routes-100-fresh-trials)
uses a different model and protocol.

## Run the same program against different data

We replayed each executable recovery program unchanged on six additional
[portfolios](../services/flows/recovery/holdout.json). No model took part.
Here are the replays of programs that passed their original case.

| Model | Lisp | TypeScript |
| --- | ---: | ---: |
| Haiku 5.5 | 72/72 | 69/72 |
| Sonnet 5.5 | 36/36 | 36/36 |

Three runs of the same TypeScript median program timed out before the first
service read. A fresh build recompiled the same source to identical JavaScript
and passed all six portfolios. We kept the original timeouts. We cannot infer
a difference in business logic from them. The one wrong Luna program also
ran on all six portfolios and passed just one.

## What the numbers cover

* The experimental author requested one fenced block. Lisp ran in the
  application JVM through the opt-in [read adapter](../providers/typed-lisp/main/TypedLisp.kt).
  TypeScript 5.9.3 checked a synchronous function body with typed service
  declarations. The emitted JavaScript ran in a separate local
  [GraalVM worker](../providers/javascript-isolate/README.md).
  The two runtimes provide different isolation. No remote deployment or
  writes were involved.
* The harness sent the previous reply and a diagnostic after a rejected
  draft or failed execution. It allowed two corrections with fresh fixtures.
  A returned answer always ended the trial. The model never received the
  expected rows. A pass required the ordered report and permitted reads.
* We verified the returned model IDs `claude-haiku-5-5`, `claude-sonnet-5-5`
  and `gpt-6-luna`. The Claude CLI received prior replies as text in a new
  process. Luna used separate message roles. Different clients, small samples
  and concurrent runs limit comparisons.
* Tokens include cached input, cache creation, output and all unsuccessful
  attempts. Reasoning is already in output. Costs use the CLI's list-price
  estimates or the [pilot rates](../tools/summarize-pilot.py) for Luna. They
  exclude infrastructure and do not represent subscription invoices. Timings
  include authoring, checks, execution and repairs.

### Check the evidence offline

From `code-mode-prototypes` run the following with Python 3.

```sh
python3 -B tools/check-matched-languages.py
python3 -B -m unittest discover -s tools -p 'test_*.py'
```

The [checker](../tools/check-matched-languages.py) covers [120 program trials](../services/flows/languages/matched.jsonl),
199 author requests, 348 replays and [20 optional-code trials](../services/flows/languages/optional.jsonl).
It compares the first-turn prompt hashes, recomputes reports and read counts,
and keeps the separate recheck out of the original grades. The live SQL fixture
also checked customer arguments and order. The published records retain method
names, synthetic reports, usage and hashes. They omit private prompts, raw
replies and the live comparison driver. The offline check cannot reconstruct
those or repeat the provider calls. The [original pilot](typed-lisp-pilot.md)
includes its own execution instructions.
