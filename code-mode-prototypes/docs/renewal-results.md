# One Action, three renewal requests, four language profiles

**Recommendation for review** — Keep JavaScript as the general example. Develop SCI as the next adapter for programs that need intermediate collections. Offer restricted SpEL for expressions if there is demand. Treat the custom SpEL binding function as a separate experiment.

All four profiles ran on a different Linux machine and called the application's Spring proxies. The restricted SpEL median draft got the data it needed, then failed inside the expression evaluator. The distinction matters because improving callback delivery would leave that failure unchanged.

## What ran

The [same Embabel Action](../alternative-g-service-catalog/examples/languages/RenewalComparison.kt) ran through the isolated test platform. Only the environment's language adapter and worker configuration changed across profiles. The recorded drafts and traces predate native registration. The current fixture registers the environment as a `CodeModeProvider` bean. The Action uses the framework's `context.codeMode()` entry point and selects the same three proxies.

```kotlin
context.codeMode()
    .withServices(customers, orders, pricing)
    .createObject<RenewalReport>(request.content)
```

The [synthetic services](../alternative-g-service-catalog/examples/live/DiscountActionTest.kt) return C41, C25 and C73 in report order. They have 4, 1 and 6 completed orders respectively. Three orders qualify a customer. The author saw the task, input and output shapes, signatures, descriptions and call limits. The service data and expected answers stayed out of the prompt. No callback offered sorting by business rank or computing a median.

Each cell links to the draft generated at runtime. The adjacent `prompt.txt` and `trace.txt` in each directory record the request and observations.

| Requested report | JavaScript | Restricted SpEL | SCI | SpEL with local bindings |
| --- | --- | --- | --- | --- |
| Eligible customers | [C41, C73](../alternative-g-service-catalog/flows/renewals/js/eligible/program.js) | [C41, C73](../alternative-g-service-catalog/flows/renewals/spel/eligible/program.spel) | [C41, C73](../alternative-g-service-catalog/flows/renewals/clj/eligible/program.clj) | [C41, C73](../alternative-g-service-catalog/flows/renewals/spel-locals/eligible/program.spel) |
| Most completed orders among eligible customers, first in report order on ties | [C73](../alternative-g-service-catalog/flows/renewals/js/top/program.js) | [C73](../alternative-g-service-catalog/flows/renewals/spel/top/program.spel) | [C73](../alternative-g-service-catalog/flows/renewals/clj/top/program.clj) | [C73](../alternative-g-service-catalog/flows/renewals/spel-locals/top/program.spel) |
| Strictly below the median across all renewals, preserving report order | [C25](../alternative-g-service-catalog/flows/renewals/js/median/program.js) | [Evaluation failed](../alternative-g-service-catalog/flows/renewals/spel/median/program.spel) | [C25](../alternative-g-service-catalog/flows/renewals/clj/median/program.clj) | [C25](../alternative-g-service-catalog/flows/renewals/spel-locals/median/program.spel) |

The baseline SpEL ranking draft explicitly indexes up to eight positions. That fits the fixture's call budget and makes a poor template for a larger catalog. The JavaScript ranking draft avoided an eligibility check when a count could not beat the current winner. Compare its [six callbacks](../alternative-g-service-catalog/flows/renewals/js/top/trace.txt) with [SCI's seven](../alternative-g-service-catalog/flows/renewals/clj/top/trace.txt).

## Where the median broke

The sorted counts are 1, 4 and 6. Only C25 falls below 4. Every median attempt called `customerService.renewing` once and `orderService.completed` three times. None called `pricingService.eligible`. The host recorded the same sequence at the transport and in independent Spring interception advice.

1. **Restricted SpEL** had selection, projection, indexing and local helpers for sort, size and floor. Nested projections change the meaning of `#this`. The [draft](../alternative-g-service-catalog/flows/renewals/spel/median/program.spel) manually enumerated eight positions. Its [worker trace](../alternative-g-service-catalog/flows/renewals/spel/median/trace.txt) reported `CANNOT_INDEX_INTO_NULL_VALUE`.
2. **An inherited Surefire rerun** requested [another draft](../alternative-g-service-catalog/flows/renewals/spel/median-surefire-rerun/program.spel). It [failed](../alternative-g-service-catalog/flows/renewals/spel/median-surefire-rerun/trace.txt) with `EXCEPTION_DURING_FUNCTION_CALL`. The original attempt was recovered from the first run's output and checked against its recorded hash. Both attempts are retained. This module now disables automatic reruns.
3. **The follow-up experiment** changed both the [instructions](../alternative-g-service-catalog/flows/renewals/spel-locals/median/prompt.txt) and the [worker](../alternative-g-service-catalog/workers/spel/README.md). It added one single-assignment function, `#bind`, limited to 16 names. The new draft [returned C25](../alternative-g-service-catalog/flows/renewals/spel-locals/median/trace.txt). The experiment used the same tasks after observing the failure. It cannot isolate the effect of the helper from the prompt change or model variation.

The generated SpEL expression with the custom helper was

```text
{
  #bind('rows', #renewing().![{#this, #completed(#this)}]),
  #bind('counts', #sort(#rows.![#this[1]])),
  #bind('middle', #floor(#size(#counts) / 2.0)),
  #rows.?[#this[1] < #counts[#middle]].![#this[0]]
}[3]
```

SCI already supports lexical bindings. Its first draft [returned C25](../alternative-g-service-catalog/flows/renewals/clj/median/trace.txt).

```clojure
(let [customers (mapv (fn [id] [id (completed id)]) (renewing))
      n (count customers)]
  (if (zero? n)
    []
    (let [middle (nth (sort (map second customers)) (quot n 2))]
      (mapv first (filter (fn [[id orders]] (< orders middle)) customers)))))
```

## Did the same program handle different data?

The [replay test](../alternative-g-service-catalog/examples/languages/MedianReplay.kt) checked each successful median draft's hash, retained its source and supplied fresh proxy fixtures. The test computed the conventional median independently and compared ordered IDs. Each case launched a new remote worker without another model request.

| Counts in input order | Expected output by zero-based row ID |
| --- | --- |
| Empty, or a single 7 | Empty |
| 4, 1, 6 | R1 |
| 7, 2, 5, 9 | R1, R2 |
| 7, 2, 7, 9 | R1 |
| 0, 4, 8, 1, 3, 3 | R0, R3 |
| 6, 6, 6, 6 | Empty |

All 21 comparisons passed. See the seven cases each for [JavaScript](../alternative-g-service-catalog/flows/renewals/js/median-replay.txt), [SCI](../alternative-g-service-catalog/flows/renewals/clj/median-replay.txt) and [SpEL with bindings](../alternative-g-service-catalog/flows/renewals/spel-locals/median-replay.txt).

**Why the even cases work** — JavaScript averages the middle pair. SCI and extended SpEL select the upper middle value. For adjacent middle values 5 and 7, the numeric median is 6. No observed value can lie strictly between those adjacent values. Filtering observed counts below 7 therefore selects the same rows as filtering below 6. Equal middle values give the same threshold. Asking for the numeric median itself would require different code.

## Scope of the evidence

- The host used a live Codex CLI author through the [test model adapter](../alternative-f-typed-sandbox/examples/live/LiveAuthor.kt). There were 12 first drafts across four profiles and one additional generation from the test runner. Each invocation requested a single draft. These results describe three tasks per profile. They give no estimate of success rates or production reliability.
- The [provider](../alternative-g-service-catalog/examples/remote/RemoteProvider.kt) used Docker over SSH and a fresh container with networking disabled. Framed messages traveled through the attached streams. The worker reported Node 26.15.0, SpEL 7.0.9 or SCI via Babashka 1.13.232. The host checked container identity, run ID, source digest and ordered calls. Worker version strings are self-reported. The provider accepts image tags and does not enforce digest pinning.
- All 13 saved drafts were independently hashed and checked against the traces. For SpEL and SCI the draft and worker-source hashes match, including the runs before the explicit byte comparison was added. JavaScript adds host bindings, so its [linked digest differs](../alternative-g-service-catalog/flows/renewals/js/median/trace.txt).
- This comparison covers three read methods, a fixed result shape and a recording interceptor. It does not establish arbitrary Spring access, transaction propagation, write safety or complete isolation. See the [separate transaction and proxy tests](architecture.md#transactions-and-worker-loss).

## Reproduce and extend

Start with the [build and JavaScript instructions](../README.md#build-and-run). For the other languages follow the [SpEL](../alternative-g-service-catalog/workers/spel/README.md#run-the-comparison) and [SCI](../alternative-g-service-catalog/workers/sci/README.md#run-the-comparison) instructions. Replay uses the checked-in source. Live tests generate new source in `target/renewals/` and may fail. Preserve a run's files before repeating it.

Before generalizing the API, try a previously unseen report shape, a tie for the highest eligible count and a case where completing the task would exhaust the call budget. Check whether each adapter can express the same contract and whether the application can detect a plausible but incomplete report.
