# What did we have to implement for each request?

Suppose I have a sales reporting service. Today I need the customers with the
most net spend, including ties. Tomorrow I need everyone over a threshold.
Can I get both reports without adding a method for either one?

[We did](query-beans.md). The model wrote two different SQL statements against
one service. Change the question again and we may need something a query alone
can't do, like looking up open incidents for accounts with declining usage.
[We tried that too](#when-the-next-call-depends-on-the-last-answer).

I'd make two separate comparisons. First, can the application answer a new
question without another implementation? Second, once we know the computation,
which parts of code mode do we still need to run it?

## When the program is a query

In these examples the program contains two languages. The model wrote both.
JavaScript ran in a worker. On the host, a Spring proxy received a statement
and bound values. The database or graph engine did the aggregation. The worker
received typed rows and returned them in a `Report`. Each program made one
service call. Counting calls alone misses most of the work.

| Request | What changed at runtime | What came back |
| --- | --- | --- |
| [Refund investigation](../services/flows/sql-refunds.js) | A plain business question produced a three-table SQL join with a paid-order condition, grouped refunds and a threshold in `HAVING`. | The [native Action](../services/examples/scenarios/RefundInvestigationTest.kt) returned C17 with 150 cents and C39 with 100 cents. |
| [Who tied for first?](../services/flows/sql-leaders.js) | Four common table expressions calculated line totals, refund totals, customer scores and rank. A `DENSE_RANK()` window retained ties. | West, minimum 600 cents. C17 and C24 each had 1,000 cents. |
| [Who qualified?](../services/flows/sql-totals.js) | A different query used two common table expressions and no ranking. The method, schema, region, minimum and return type stayed the same. | C17 and C24 again, plus C39 with 600 cents. Raising the minimum to 601 removed only C39. |
| [Stored Cypher](query-beans.md#fresh-graph-run-after-both-fixes) | The model wrote a customer-to-order pattern and summed paid order values by customer. Each graph order already carried its net value. | Neo4j returned the same qualifiers in the same order as the SQL totals query on all four inputs. |
| [Virtual Cypher](query-beans.md#where-does-filtering-happen) | The same graph program called the same method. The host resolved orders on demand through a producer. | The same four reports. At west/600, the generated pattern fetched five orders for three customer keys to return three aggregate rows. |

Two details are worth showing in the demo.

* **A real join error was possible.** Order O1 had two lines, 400 and 500 cents,
  and two refunds, 100 and 50. Joining both child tables directly gives four
  combinations. Subtracting the repeated refunds from the repeated lines gives
  1,500 cents. The correct net is 750. After the second order, C17 ties C24
  at 1,000. The [task](../services/examples/scenarios/QueryProgramTest.kt#L31-L46)
  explicitly asked for separate per-order sums and specified the window for the
  leaders query. The model supplied the implementation. The refund question
  gave it [no SQL instructions in the user text](../services/examples/scenarios/RefundInvestigationTest.kt#L33-L39).
* **A small result can hide a larger read.** At west/1,001 the virtual producer
  still returned five orders for three keys. No customer qualified. These
  [counts](../services/flows/query-runs.txt) belong to the [fresh draft](query-beans.md#fresh-graph-run-after-both-fixes),
  which grouped by customer ID. The [earlier replay](../services/flows/graph-totals.js)
  grouped by node. We specified where to put the region filter. The [host adapter](../services/examples/scenarios/VirtualQuery.kt)
  received the synthetic fixture. The counts measure internal producer work.
  They tell us nothing about bytes sent over the wire.

The refund Action returns a report directly. Its draft fixes west and 100 cents. The other [query Action](../services/examples/scenarios/QueryProgramTest.kt)
returns a reusable program. The host runs it later with a `Filter` and checks
that parameters match and rows are unchanged. The test calculates the expected
business answer independently. The model did not need a reporting method for
each variation. The application still implemented the schema, query service,
access checks, result contract and tests.

### Could we just make the query method a tool?

We [ran that control](../tools/comparison/SqlComparisonProbe.java). A local
Rhino worker executed each archived SQL program. The test captured the exact
statement and arguments at a Spring proxy and sent them to the same proxy via
an Embabel `Tool`. It decoded the rows into the same Kotlin report.

| SQL program | Input cases | Identical statements, bindings and ordered reports |
| --- | ---: | ---: |
| Refund totals | 1 | 1 |
| Tied leaders | 4 | 4 |
| Net spend above or at the minimum | 4 | 4 |

All nine pairs matched. Each side called the bean once. A direct query tool
can execute the same rich calculation. We supplied the query to that tool.
The probe checks the arguments, number of calls and result after execution.
It doesn't install the reusable Action's access policy or assessment. These
nine pairs cover SQLite execution only. Neither graph has a matched control.

For a single statement, compare with generating a parameterized query
directly and returning its typed rows. [We also tried a harder version](query-and-services.md).
A remote program used those rows to decide whether to ask about an incident
and which service should supply the follow-up route. We gave both native
tool loops those same operations and the same business question.

The [remote run excerpts](../services/flows/query-runs.txt) cover 25 successful
query executions, including eight replays of a saved graph draft. They come
from the earlier test logs. The [verification record](query-beans.md#verification-record)
accounts for generation, failed attempts and the later native refund run
[separately](qualification.md#native-action-api-verification). A new query
structure is possible within the [bean's limits](../services/examples/scenarios/QueryBeans.kt).
The Cypher example has a small vocabulary. The inputs bind values but cannot
by themselves guarantee row-level authorization. This is synthetic data.

### Can the model write the query either way?

For a new question we let two separate model sessions write the answer from
scratch. Both got the same schema and binding contract from [SalesReports](../services/examples/scenarios/QueryBeans.kt).
The description warned both authors that one order can have multiple lines
and multiple refunds. Neither saw rows, previous drafts or expected answers.
We asked one for a SQLite statement and the other for an ES5 function that
calls the service once and returns its rows unchanged. This was the shared task.

> For the requested region, find customers whose net spend on paid orders is strictly above the average net spend of all customers with at least one paid order in that region. Only show such customers meeting the requested minimum net spend (inclusive). A customer's net spend is the sum of line amounts less refunds on their paid orders. Return their IDs as customer and net spend in cents as score. Sort by score descending and then ID ascending.

<details>
<summary>What else did each author see?</summary>

Each prompt began with one of these instructions.

* **SQL**. This is a blind code-authoring trial. No tools, file access, web, prior history or follow-up. Return ONLY one raw SQLite statement for the job below. No markdown or explanation.
* **JavaScript**. This is a blind code-authoring trial. No tools, file access, web, prior history or follow-up. Return ONLY one raw JavaScript ES5 function main(input) for the job below. No markdown or explanation. Call salesReports.sql(statement, input.region, input.minimum) once and return {rows: itsResult} unchanged.

Both continued with “The application will bind :region (text) and :minimum (integer cents) on each invocation.” After the word “Job” came the question above. The same service contract followed.

> SQLite. customers(id, region), orders(id, customer_id, state), lines(order_id, cents), refunds(order_id, cents). Use one SELECT or WITH, no semicolon or comments. Bind :region and :minimum. Return exactly customer (text), score (integer), at most 10 rows. Multiple lines and refunds are possible per order. Paid state is 'PAID'.

The two sessions started without conversation history. The Java fixture preserves
their responses. Rerunning it executes those answers. It doesn't ask for new ones.

</details>

[Both first drafts](../tools/comparison/AboveAverage.java) calculated the
per-order sums with subqueries. The authors chose that approach. We then ran
the drafts locally against the same proxy. For the direct statement we supplied
the parameters and used the real `DefaultToolLoop` twice per input, with and
without [`returnDirect`](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/tool/Tool.kt#L236).
The JavaScript ran through `ServiceSandbox` in a local Rhino worker. This trial
didn't register an Action. The fixture has five customers and seven orders.
The two SQL strings differ, but the strategy is the same.

| Region and minimum | Same typed rows on all three paths | Why check it? |
| --- | --- | --- |
| West at 600, 900 and 1,000 | C17 and C24 at 1,000 cents each | The mean includes C39's 600. Filtering at 900 before averaging would lose both winners. The minimum is inclusive. |
| West at 1,001 | Empty | No customer reaches the minimum. |
| East at 900 | Empty | The only paying customer equals the mean. The comparison must be strict. |

One new question, two model sessions, five sets of inputs. Each path
made one service call per input. The [scripted sender](../tools/comparison/SqlComparisonProbe.java)
submitted the direct draft. With direct return the [loop stopped there](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/loop/support/DefaultToolLoop.kt#L218-L223).
The ordinary loop asked for another response, which our sender copied perfectly.
Both histories included the tool reply. Skipping another model turn still leaves
data in the history. The application decoded the returned rows into a `Report`.

We generated the two drafts outside the framework. The replay tests the
execution paths. It cannot tell us how often a live Action or tool loop will
write the right query. **For this job I'd start with a direct-return query
tool.** The model can still supply a new computation. A general programming
environment earns its keep when the next step depends on the answer and
needs another service.

## When the next call depends on the last answer

| Example | What the program did | What to compare it with |
| --- | --- | --- |
| [Net spend and incident follow-up](query-and-services.md) | The Action generated a query and a loop. Making one order pending lowered a total and eliminated a service call. Closing an incident changed the route without changing the total. | We ran the default and parallel loops with live model responses. A fixed routing Action is also a good choice when the rule is known. |
| [Renewal reports](what-changes.md) | One Action, three earlier model drafts. Eligibility, a running winner and a median all produced the same result type. [Restricted SpEL failed the median](renewal-results.md). | A typed criteria Action with existing operators, and [both native tool loops](what-changes.md#what-happened-when-we-ran-the-tool-loops). The scripted loops used one fewer call for ranking. |
| [Accounts at risk](../services/flows/renewals.remote.js) | Read renewals, checked usage and looked up incidents only after a sufficient drop. [One draft in three remote workers](../services/flows/service-catalog_remote-live.txt) gave R1 and R2 at 20%, R1 at 30%, then R2 at 20% after the host resolved R1's incident. | An Action with a threshold and batched lookups. A changed threshold alone needs no generation. The program supplied the rule for combining services and reused it against fresh state. |
| [Investigation](../services/flows/investigation_remote-live.txt) and [triage](../services/flows/triage_remote-live.txt) | The investigation used a case fact, account tier, incident tool, scripted classification, runbook and two metadata lists. Triage saw five functions and no classifier or knowledge search. [Native tests](native-review.md#what-ran-remotely) also cover the declared scopes. | A typed Action or tools with those same projections. Compare what each path exposes. Listing support metadata did not run an Action, invoke another agent or create a ticket. |
| [Tripper](../services/flows/qualification/tripper.js) | A model draft sorted nearby venues, skipped duplicates, stopped at the walking limit and checked access. [Four remote cases](../services/flows/qualification/tripper.txt) covered unknown, verified, out of range and failed lookups. An unknown entrance stayed visible as V31. | A parallel Action with the same walking limit and [completeness check](../services/examples/scenarios/TripperTest.kt). The application wrote that check. Give both paths credit for it. |
| [Quiet places](../sandbox/flows/sandbox_action-live.txt) | A live draft used three searches and a deterministic classifier in Ghent. The host supported three of five places and withheld the shortlist. The same source found both requested places in Antwerp with two fresh searches. | A supplied script or a search Action with the same assessment. Compare retaining a rule with writing one up front. Transcript replay used old replies. Running again read current data. |

The combined report used fresh model responses in both tool loops. The renewal
comparison used scripted responses in those same implementations. The other rows
identify controls to run. We haven't compared end-to-end performance.

## When the program can change business state

| Example | What happened | Application work to include on both sides |
| --- | --- | --- |
| [Renewal discounts](../services/flows/write_remote-retry.txt) | A remote worker died after C41's write. An explicit retry recovered the existing receipt and applied C73's discount once. | Compare a batch Action using the same [idempotent store](../services/examples/writes/DiscountStore.kt). The store handles duplicates. |
| [Discount and ledger](../services/flows/transactions_remote-live.txt) | A failed second call or a worker killed after the first left zero rows under the shared JDBC transaction. With independent commits the discount survived. [Authoring ran outside the transaction](../services/flows/fluent_remote-live.txt). | Use an ordinary transactional method over the same proxies. [Caller dispatch](../services/spring.md) recovered the expected synchronous Spring behavior. It cannot undo an external effect. |
| [Split payout](../services/flows/qualification/payout.txt) | A generated program split 537 cents into 269 and 268, skipped an unfunded payment and avoided a zero credit. A failed posting rolled back. | Use a fixed ledger operation. The [host assessment](../services/examples/scenarios/SplitPayoutTest.kt#L111-L120) also computes the split and expected postings. Counting only the Action body would hide that cost. |
| [Hold and book](../services/flows/qualification/fulfillment.txt) | One generated program passed a stock hold to the carrier. The host released a declined hold and kept an uncertain one until lookup confirmed booking. | An explicit workflow with the same durable business key, lookup and release logic. Host reconciliation made the recovery possible. |
| [Shipping label retry](qualification.md#one-action-history-entry-two-commits) | Scripted Action retry after commit. One history entry, two labels. With the stable key the service kept one. | Apply the same retry policy and duplicate protection to an ordinary Action. The worker cannot settle an unknown commit. |

## When a small program or a control test is enough

| Example | What it establishes | Simpler starting point |
| --- | --- | --- |
| [Inventory](../services/examples/java/JavaInvocationTest.java), [batch packing](../services/examples/InventoryBatchTest.kt) and [read-only transaction](../services/examples/InventoryTransactionTest.kt) | Scoped stock reads, Java record conversion, constructor and precision checks, plus Spring advice. | A typed service call. Use these cases to test the boundary. |
| [Owner and argument checks](method-security.md), [context and advice](../services/spring.md), [supervisor registration](qualification.md#supervisor-and-test-context-verification) and [REST results](what-changes.md#could-javascript-add-a-field-to-my-rest-response) | Which caller, scope and fields survive different paths. A denial may come after the body. | Direct invocation under the same security and serialization rules. Test enforcement separately from the quality of the answer. |
| [Record access](../sandbox/flows/sandbox_record-access.txt) and [revocation](../sandbox/examples/CodeModeUseCasesTest.kt#L69-L107) | A supplied script returned no value but a withheld read still made the result partial. The host enforced a changed grant and call limit. | An audited batch read that reports omissions. |
| [Scoring](../sandbox/examples/CodeModeUseCasesTest.kt#L109-L134), [integer formulas](../providers/integer/README.md) and [decimal reconciliation](../sandbox/examples/ValueReconciliationTest.kt) | Scripted weight changes, supplied arithmetic and exact amount checks. These need no model to orchestrate services. | A configurable scorer, a bounded expression evaluator or direct decimal arithmetic. |
| [Local median](local-execution.md) | A live model wrote one function over arrays. Four fresh isolates returned counts 2, 2, 0 and 0. No callbacks. | A Kotlin calculation. This example tests a value-only provider. |

For the [local comparisons](what-changes.md#run-the-local-comparison), run
`python3 tools/comparison/check.py` after the prototype build. The 39 local
checks cover nine renewal combinations, nine proxy cases, seven MVC cases,
nine supplied SQL pairs and five inputs for the independently authored drafts.
The 25 historical remote query executions are a separate count.
