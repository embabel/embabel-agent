# What changes when the model writes the program?

For the [live comparison](query-and-services.md), we gave a registered Action
and both tool loops the same question about net spend and incident routing.
The renewal experiment below uses scripted loop responses to isolate decisions.

We already have a customer service, an order service and a pricing service. I can
ask pricing whether a customer qualifies for a renewal discount. Now I want the
qualifying customer with the most orders. Tomorrow I might want everyone below
the median, whether they qualify or not.

If I had a reporting Action with a filter, a ranking operator and a median,
I could already answer all three. How much of tomorrow's question do I need
to anticipate today?

In [this example](../services/examples/languages/RenewalComparison.kt#L49-L60)
we wrote one Action. We didn't implement any of those three reports in it.

```kotlin
@Action
@AchievesGoal(description = "Produce a renewal report")
fun review(request: UserInput, context: OperationContext): RenewalReport =
    context.codeMode()
        .withServices(customers, orders, pricing)
        .createObject<RenewalReport>(request.content)
```

**The model can write a new algorithm at runtime. The application keeps the same method signature.**
The planner still sees one Action. Its caller still gets a
[`RenewalReport` with a list of customer IDs](../services/examples/live/DiscountActionTest.kt).
The model can change how the application arrives at that list without adding
a method, a branch in the Action or a new deployment for each variation.

## What could the model see?

In the [median case](../services/flows/renewals/js/median/prompt.txt) we asked
for IDs below a median without supplying any IDs or counts to the author.
The model wrote a rule that works on values it hadn't seen. The worker saw
the IDs, fetched 4, 1 and 6, calculated 4 and returned C25. We also ran
[that exact source on seven datasets](../services/flows/renewals/js/median-replay.txt),
including ties and an empty list.

The [scripted tool loops](../tools/comparison/RenewalComparisonProbe.java)
put the IDs and counts into the message history for the next decision. The
code mode author needed no such follow-up. This gives us a choice about
**where intermediate data goes**. The task itself can contain sensitive text.
The worker still sees released data, and a later Action could send a result
to a model. An ordinary composite tool could keep intermediate values local
too, if someone already implemented that computation.

## Which call would you skip?

The renewal list comes back in the order C41, C25, C73. Their order counts are
4, 1 and 6. The pricing service knows that three orders qualify. The model saw
the [method descriptions and result shape](../services/flows/renewals/js/top/prompt.txt).
We kept the customer data and the expected answers out of the prompt.

| Request | What the generated JavaScript did | Calls through Spring | Report IDs |
| --- | --- | ---: | --- |
| [Who qualifies?](../services/flows/renewals/js/eligible/program.js) | Looked up each count and asked pricing about all three. | [7](../services/flows/renewals/js/eligible/trace.txt) | C41, C73 |
| [Who has the most orders among those who qualify?](../services/flows/renewals/js/top/program.js) | Kept a running winner. Asked pricing only when a count could beat it. | [6](../services/flows/renewals/js/top/trace.txt) | C73 |
| [Who falls below the median?](../services/flows/renewals/js/median/program.js) | Sorted a copy of the counts, calculated the median and filtered in report order. Never called pricing. | [4](../services/flows/renewals/js/median/trace.txt) | C25 |

Here's the decision in the [second program](../services/flows/renewals/js/top/program.js#L7-L13).

```javascript
count = orderService.completed(ids[i]);
if ((bestCount === null || count > bestCount) && pricingService.eligible(count)) {
  bestCount = count;
  result = [ids[i]];
}
```

C41 already qualified with four orders. When the program saw C25's one order,
it skipped pricing. The model wrote that branch **before it knew any of the
counts**. The worker made the decision when the data arrived. If the first
customer had failed the eligibility check, there would have been no winner yet.

The [original experiment](renewal-results.md) recorded one author request per
JavaScript program and executed it remotely. It predates native registration.
We then [replayed the three exact drafts](../tools/comparison/RenewalComparisonProbe.java)
through one registration of the current Kotlin Action, one set of Spring proxies
and three fresh agent processes. Only the task varied between the three prompts.
The probe checks each against its original recording plus one new [JavaScript naming
instruction](api-review.md#does-the-model-use-the-descriptions). Each local Rhino run
returned the expected Kotlin type, IDs and sequence of advised methods.
The replay used a scripted author. These are separate checks of generation,
remote execution and the current API.

## Couldn't we do this with tools?

Yes. Give each approach the same request, the same three reads, the same caller
permissions and the same result type. Nobody gets a precomputed leaderboard or
a batch endpoint the others can't use.

| Approach | Where does the decision about C25 happen? | What happens when the question changes? |
| --- | --- | --- |
| Ordinary Action with typed criteria | Kotlin or Java runs the rules the developer supplied. It can batch or parallelize reads. | Changing a threshold is cheap. Adding a median requires work if the existing operators can't express it. |
| [Embabel tool loop](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/loop/support/DefaultToolLoop.kt) | The model can inspect results and choose more calls. It can ask for several counts together and return a typed report. | The same Action can handle new questions without new application code. Decisions that depend on unseen replies come back to the model or require logic in a tool. |
| [Parallel tool loop](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/loop/support/ParallelToolLoop.kt) | Independent calls from one response can run concurrently. The three counts can run together once the IDs arrive. | It has the same flexibility as the ordinary loop. A parallel batch cannot itself branch on a pending result. |
| [Supplied script](../../embabel-agent-skills/src/main/kotlin/com/embabel/agent/skills/script/SkillScriptExecutionEngine.kt) or composite service | The script or service author implements the algorithm. | An existing general script may cover the request. A new algorithm needs an implementation or a generator. |
| Code mode with those same reads | A program written for this request branches on actual replies, keeps local state and constructs the report without another model decision. | No developer-authored algorithm for each variation within the contract. We assume the cost and risks of executing generated code. |

### What happened when we ran the tool loops?

We [ran both Embabel loops](../tools/comparison/RenewalComparisonProbe.java)
against the same Spring proxies and tasks. All nine combinations returned the
same expected `RenewalReport` for their request.

| Request | Default loop, rounds / calls | Parallel loop, rounds / calls | Code mode, drafts / calls |
| --- | ---: | ---: | ---: |
| Eligible | 4 / 7 | 4 / 7 | 1 / 7 |
| Top eligible | 4 / 5 | 4 / 5 | 1 / 6 |
| Below median | 3 / 4 | 3 / 4 | 1 / 4 |

**The loops beat the recorded program by one service call on the ranking request.**
Our scripted model sorted the counts first. It asked pricing about C73, got a yes
and stopped. The generated program considered customers in report order. A
different program could sort first too.

We used the real loop SPI with one tool per read, a scripted model response
sequence and Jackson decoding. The code mode path ran the archived drafts through
a registered Action. The tool plans used actual results, including a batch of
three counts, and included a final response. A round counts one call to the
scripted message sender. A draft counts one scripted author response. The loop
fixture computes the median and ranking in Java in place of a live model. The
programs came from earlier live generation. We tested the protocols with these
particular strategies. We did not compare live authors, time the loops or test
authorization parity. A real application can leave tool decisions to the model.

We can already [ask a model for a typed answer](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/common/PromptRunnerOperations.kt).
In a tool loop, the model can surprise us with a new sequence of calls. In code
mode it can give us the **executable rule** for choosing that sequence. We can
inspect it and [run the same program on new data](../services/flows/renewals/js/median-replay.txt)
with fresh checks. A program also makes mistakes repeatable.

A fixed rule I can explain in two lines belongs in ordinary code. A single
service call can be a different story. In the [query examples](query-beans.md)
the model wrote a three-table refund report and a ranking query with four CTEs.
The database computed the totals. We added no report-specific methods.

We also [gave a direct tool the same SQL](sample-comparison.md#could-we-just-make-the-query-method-a-tool).
All nine local pairs matched. For a single query, SQL may be all the programming
environment we need. [Compare the other examples](sample-comparison.md) to see
where the program also needs to decide which service to call next.

## What does the developer still own?

* **The contract.** Register a [provider and approved operations](api-review.md#start-with-a-registered-environment).
  Pass the actual service receivers as above or [declare the scope once](api-review.md#declare-a-scope-once)
  and let the provider resolve them. The second option needs no service parameters
  on the Action. Establish who can call each method and what data can leave.
* **The meaning of the result.** A request to include the median itself needs a
  different return type. A request for unpaid balances needs another source of
  data. A discount still needs a write grant. A model cannot add any of those
  by writing a clever loop.
* **The checks.** A plausible but invented ID fits the type. If a decision depends
  on evidence, [assess the calls and result](api-review.md#example-of-an-assessed-write).
  Charge the effort to implement that check to every approach that requires it.

## What happens to our Spring advice?

We called the same [pricing proxy](../services/examples/aop/SecuredPricing.kt)
directly, through Spring AI 2.0.3's blocking tool manager and through the local
Spring code mode adapter. [All nine cases](../tools/comparison/ProxyComparison.java)
passed. Each path ran the audit aspect, denied a caller without the authority
before entering the body, committed an authorized discount and joined a caller
rollback in the separate rollback case. Spring AI received a synthetic tool call
with the proxy registered as the receiver. Code mode received a fixed draft.

We chose the method and arguments for the Spring AI control. We used it to
test whether the proxy still ran its advice. It cannot tell us how a model
discovers an operation, how it uses the declared return type or which operation
it chooses after a reply. [For that question we ran both Embabel tool loops](query-and-services.md#who-chooses-which-methods-run).

The interesting question is what happens when the **program runs on another machine**.
The [remote test](../services/spring.md) changed the callback thread on the host.
[Restoring the principal](../services/flows/aop_remote-live.txt#L42-L45) left a
$10 discount after the caller rolled back. [Dispatch on the waiting caller](../services/flows/aop_remote-live.txt#L65-L69)
preserved its authentication, logging context and JDBC resource. The same rollback
left $0. The host called its proxy. No transaction or bean traveled to the worker.

The remote round trip introduces a way to lose the caller's context. Dispatch
on the original thread restored the behavior of a direct call in this test.
This covers synchronous proxy calls and participating JDBC work. A separate transaction or external payment can survive rollback. Spring
advice also doesn't establish parity with [Embabel's tool inspectors](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/loop/support/ToolExecutionSupport.kt).
Check each integration path separately.

## Could JavaScript add a field to my REST response?

We captured the worker's JSON and compared it with the body Spring MVC produced
in [seven MockMvc cases](../tools/comparison/ReturnBoundary.java).

| Candidate | Observed response |
| --- | --- |
| Matching Java record or Kotlin data class | HTTP 200 with the expected fields |
| Extra `debug` property in either type or a nested list item | The host rejected the entire candidate. Our controller mapped rejection to an empty HTTP 422. |
| Extra text inside the declared customer ID | HTTP 200 with the extra text intact |
| A Java record with a host-side `getInfo()` | Jackson included the computed property in the HTTP 200 response. |

The worker had already sent the extra bytes. [The host checks the shape](../services/main/api/WireType.kt#L110-L154)
before [constructing the result](../services/main/api/ServiceEnvironment.kt#L107-L116).
[Spring MVC serializes the accepted object](https://docs.spring.io/spring-framework/reference/web/webmvc/mvc-controller/ann-methods/responsebody.html)
under the application's own rules. A typed return constrains what the guest can
add. Values, computed getters and error responses still need an application policy.
An ordinary Action can enforce the same contract. This test checks what survives
the added worker boundary.

## How should we compare products?

[Cloudflare](https://developers.cloudflare.com/agents/tools/codemode/how-it-works/),
[Anthropic](https://platform.claude.com/docs/en/agents-and-tools/tool-use/programmatic-tool-calling)
and [Deep Agents](https://docs.langchain.com/oss/javascript/deepagents/interpreters)
already support programs that call tools. There is also a [Spring AI and MCP
example](https://blog.rasc.ch/2026/04/codemode-java.html) that builds a JavaScript
bridge. [Spring AI's blocking loop](https://docs.spring.io/spring-ai/reference/tools/loop.html)
can invoke existing proxies. Its [2.1.1 documentation](https://docs.spring.io/spring-ai/reference/tools/defining.html)
describes direct return and confirmation before a tool runs. A direct return
can avoid sending a final result back to the model. We tested only the 2.0.3
blocking manager.

Embabel already has [direct return](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/loop/support/DefaultToolLoop.kt#L364-L370).
In the [above-average report](sample-comparison.md#can-the-model-write-the-query-either-way)
both the worker and the direct-return tool could finish without sending rows to
a model for another decision. The tool result still appeared in loop history.

The reason to build this in Embabel is to make a remote program usable inside a scoped, typed Action while keeping
service execution under the application's Spring advice and caller context.
Another team could build that integration. Compare the work it takes.

Before recommending a default, give every approach the same previously unseen
requests, data, permissions and acceptance tests. Include a fixed rule, a changing
calculation and a case where missing data requires an explicit refusal. Let each
approach batch calls. Track how often a new request needs a developer change,
including new validators, and what each approach costs to set up and operate.
Count final synthesis, retries and worker startup. Compare correct answers, refusals,
disclosures, model rounds, tokens, service calls and elapsed time separately.
A reduction in developer work can justify adoption even at equal latency.
Test the existing limits too. The [current contract](../services/flows/renewals/js/top/prompt.txt)
allows eight count lookups. A ninth customer tests exhaustion. A 300-customer
comparison needs a separately authorized budget or a batch interface available
to every approach. Our recordings establish capability. They do not rank
products by cost or accuracy.

## Run the local comparison

From `code-mode-prototypes`, [build the matching framework and tests](../README.md#build-and-run).
Use a current, trusted Surefire report from `JavaInvocationTest`. The runner uses
its JDK and classpath plus Spring Web MVC 7.0.9 and Jakarta Servlet API 6.1.0 from
your local Maven repository. Set `MAVEN_REPO_LOCAL` if it lives elsewhere.
On a new machine, fetch these two test dependencies first.

```sh
mvn dependency:get -Dartifact=org.springframework:spring-webmvc:7.0.9
mvn dependency:get -Dartifact=jakarta.servlet:jakarta.servlet-api:6.1.0
```

Run the comparison from the same module.

```sh
python3 tools/comparison/check.py
```

The [saved results](../services/flows/comparison-results.txt) include the 39
local controls. The [runner](../tools/comparison/check.py) compiles into a temporary directory.
It uses synthetic data and a local child JVM with the user's OS permissions.
No model key, Docker host or deployed REST endpoint is needed. Expect 39 result
lines covering nine renewal combinations, nine proxy checks, seven MVC responses,
nine supplied SQL pairs and five inputs for two independent first drafts. The
remote recordings came from earlier runs.
