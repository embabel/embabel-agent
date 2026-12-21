# Generated programs select different service calls for the same Action

The [renewal Action](../services/examples/languages/RenewalComparison.kt#L49-L60)
exposes customer, order and pricing services. Three generated programs use those
services to filter customers, rank eligible customers and calculate a median.
The Action signature and service catalog stay fixed.

```kotlin
@Action
@AchievesGoal(description = "Produce a renewal report")
fun review(request: UserInput, context: OperationContext): RenewalReport =
    context.codeMode()
        .withServices(customers, orders, pricing)
        .createObject<RenewalReport>(request.content)
```

The planner sees one Action. The caller receives a
[`RenewalReport` with customer IDs](../services/examples/live/DiscountActionTest.kt).
The program determines which services to call and how to combine their replies.

## Data visible to the model

The [median prompt](../services/flows/renewals/js/median/prompt.txt) contained
the operation descriptions and result type. The worker fetched order counts
of 4, 1 and 6, calculated a median of 4 and returned C25. The
[same JavaScript ran on seven datasets](../services/flows/renewals/js/median-replay.txt),
including ties and an empty list.

The [scripted tool loops](../tools/comparison/RenewalComparisonProbe.java)
included IDs and counts in the next model request. The JavaScript worker
processed those values locally. A composite tool can also keep intermediate
data local. The application must still control what enters the original prompt,
what the worker receives and what later Actions send to a model.

## Conditional pricing calls

The renewal list comes back in the order C41, C25, C73. Their order counts are
4, 1 and 6. The pricing service knows that three orders qualify. The model saw
the [method descriptions and result shape](../services/flows/renewals/js/top/prompt.txt).
The prompt omitted customer data and expected answers.

| Request | What the generated JavaScript did | Calls through Spring | Report IDs |
| --- | --- | ---: | --- |
| [Who qualifies?](../services/flows/renewals/js/eligible/program.js) | Looked up each count and asked pricing about all three. | [7](../services/flows/renewals/js/eligible/trace.txt) | C41, C73 |
| [Who has the most orders among those who qualify?](../services/flows/renewals/js/top/program.js) | Kept a running winner. Asked pricing only when a count could beat it. | [6](../services/flows/renewals/js/top/trace.txt) | C73 |
| [Who falls below the median?](../services/flows/renewals/js/median/program.js) | Sorted a copy of the counts, calculated the median and filtered in report order. Never called pricing. | [4](../services/flows/renewals/js/median/trace.txt) | C25 |

The [ranking program](../services/flows/renewals/js/top/program.js#L7-L13) checks the current maximum before calling pricing.

```javascript
count = orderService.completed(ids[i]);
if ((bestCount === null || count > bestCount) && pricingService.eligible(count)) {
  bestCount = count;
  result = [ids[i]];
}
```

C41 qualified with four orders. C25 had one order, so the worker skipped
the pricing call for C25. If C41 had failed the check, the program would
have tested C25.

The [original run](renewal-results.md) used one model request per program and
a remote worker. It predates native registration. The
[local probe](../tools/comparison/RenewalComparisonProbe.java) replayed those
drafts through one registered Kotlin Action and the same proxies in three fresh
agent processes. It checked the prompts against the original recordings plus a
[JavaScript naming instruction](api-review.md#method-selection-from-descriptions).
Each Rhino run returned the expected type, IDs and sequence of advised methods.

## Tool and Action alternatives

Each approach has the same request, three reads, caller permissions and result type.

| Approach | Decision about C25 | Effect of a new request |
| --- | --- | --- |
| Ordinary Action with typed criteria | Kotlin or Java runs the rules the developer supplied. It can batch or parallelize reads. | Changing a threshold is cheap. Adding a median requires work if the existing operators can't express it. |
| [Embabel tool loop](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/loop/support/DefaultToolLoop.kt) | The model can inspect results and choose more calls. It can ask for several counts together and return a typed report. | The same Action can handle new questions without new application code. Decisions that depend on unseen replies come back to the model or require logic in a tool. |
| [Parallel tool loop](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/loop/support/ParallelToolLoop.kt) | Independent calls from one response can run concurrently. The three counts can run together once the IDs arrive. | It has the same flexibility as the ordinary loop. A parallel batch cannot itself branch on a pending result. |
| [Supplied script](../../embabel-agent-skills/src/main/kotlin/com/embabel/agent/skills/script/SkillScriptExecutionEngine.kt) or composite service | The script or service author implements the algorithm. | An existing general script may cover the request. A new algorithm needs an implementation or a generator. |
| Code mode with those same reads | A program written for this request branches on actual replies, keeps local state and constructs the report without another model decision. | No developer-authored algorithm for each variation within the contract. The application must isolate the program and check its calls. |

### Scripted tool loop results

The [two Embabel loops](../tools/comparison/RenewalComparisonProbe.java)
used the same Spring proxies and tasks. All nine runs returned the expected `RenewalReport`.

| Request | Default loop, rounds / calls | Parallel loop, rounds / calls | Code mode, drafts / calls |
| --- | ---: | ---: | ---: |
| Eligible | 4 / 7 | 4 / 7 | 1 / 7 |
| Top eligible | 4 / 5 | 4 / 5 | 1 / 6 |
| Below median | 3 / 4 | 3 / 4 | 1 / 4 |

Both loops sorted the counts first and checked C73 before any other customer.
The program evaluated customers in report order and made one extra pricing call.

Each loop used the actual loop SPI, one tool per read and Jackson decoding.
A round counts a scripted model response, including the final answer. The script
used real tool results, batched three counts and computed the median and ranking
in Java. A draft counts one archived author response. This comparison tests
the call sequences. It does not measure live usage, latency or policy parity.

The [live benchmark](four-way-pilot.md) measures fresh generation and dynamic
tool selection. The [single-query control](sample-comparison.md#direct-query-tool)
returned identical ordered reports on all nine pairs.

## Application responsibilities

| Responsibility | Application decision |
| --- | --- |
| Service access | Register a [provider and approved operations](api-review.md#provider-registration). Pass the receivers or [declare the scope once](api-review.md#declared-service-scope). Restrict calls and released data. |
| Result type | Returning the median requires another field. Reading balances needs a source. Applying discounts requires a write grant. |
| Acceptance | An invented ID can satisfy the type. [Check the result against call evidence](api-review.md#example-of-an-assessed-write) when the business decision requires it. |

## Spring advice and transaction context

The [pricing proxy](../services/examples/aop/SecuredPricing.kt) received calls
directly, through Spring AI 2.0.3's blocking tool manager and through the local
Spring code mode adapter. [All nine cases](../tools/comparison/ProxyComparison.java)
passed. Each path ran the audit aspect, denied a caller without the authority
before entering the body, committed an authorized discount and joined a caller
rollback in the separate rollback case. Spring AI received a synthetic tool call
with the proxy registered as the receiver. Code mode received a fixed draft.

The control supplied the method and arguments in advance. It tests proxy
advice. The [live comparison](four-way-pilot.md) tests model selection of the
next operation after a reply.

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

## HTTP response validation

[Seven MockMvc cases](../tools/comparison/ReturnBoundary.java) compared worker JSON with the HTTP response.

| Candidate | Observed response |
| --- | --- |
| Matching Java record or Kotlin data class | HTTP 200 with the expected fields |
| Extra `debug` property in either type or a nested list item | The host rejected the entire candidate. The controller mapped rejection to an empty HTTP 422. |
| Extra text inside the declared customer ID | HTTP 200 with the extra text intact |
| A Java record with a host-side `getInfo()` | Jackson included the computed property in the HTTP 200 response. |

The worker had already sent the extra bytes. [The host checks the shape](../services/main/api/WireType.kt#L110-L154)
before [constructing the result](../services/main/api/ServiceEnvironment.kt#L107-L116).
[Spring MVC serializes the accepted object](https://docs.spring.io/spring-framework/reference/web/webmvc/mvc-controller/ann-methods/responsebody.html)
under the application's own rules. A typed return constrains what the guest can
add. Values, computed getters and error responses still need an application policy.
An ordinary Action can enforce the same contract. This test checks what survives
the added worker boundary.

## Comparison scope

The [framework comparison](framework-comparison.md) describes existing support for
program execution, service callbacks and policy enforcement. The [four-way pilot](four-way-pilot.md)
compares a registered Action with Embabel, Spring AI and LangChain4j tool loops.
The [application code comparison](application-lines.md) counts integration code separately.

For the [above-average report](sample-comparison.md#independent-sql-and-javascript-drafts),
both the worker and [direct return](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/loop/support/DefaultToolLoop.kt#L364-L370)
avoided a final model request. The tool result remained in loop history.

The [renewal contract](../services/flows/renewals/js/top/prompt.txt) allows eight
count lookups. Larger datasets require a larger budget or equivalent batch
operations on every path.
## Local comparison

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
