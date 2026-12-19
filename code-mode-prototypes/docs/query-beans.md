# An Action that asks a new question of a database

A user asks which customers in the west region have at least 100 cents in total refunds on paid orders. The answer must include customer IDs and refund totals, highest first. The user never mentions SQL. The application gives the model one annotated method with a description of the available tables, bindings and output columns.

```kotlin
@Action(actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
@AchievesGoal(description = "Return the requested refund report")
fun investigate(request: UserInput, context: OperationContext): Report =
    context.codeMode().withServices(reports).createObject<Report>(request.content)
```

[The runnable Action](../services/examples/scenarios/RefundInvestigationTest.kt) calls the framework's `OperationContext.codeMode()` method. Spring injects the `SalesReports` proxy into the agent. The host registers a `ProgrammingEnvironment` bean whose catalog includes that same proxy. The Action selects it by identity. The [declarative alternative](api-review.md) is to annotate the Action with `@CodeModeScope(SalesReports::class)` and omit `withServices(reports)`.

In the live case, the model writes JavaScript during the Action. A fresh Linux container runs it on a different machine. The worker sends one call over the existing bridge. The Spring bean runs the query on the host and returns typed rows. Neither JDBC nor database credentials enter the worker.

The [actual generated refund program](../services/flows/sql-refunds.js) joined customers, orders and refunds, grouped by customer and used `HAVING SUM(r.cents) >= :minimum`. The worker called `salesReports.sql(statement, 'west', 100)`. The report contained **C17 with 150 cents** and **C39 with 100 cents**. The test checks one Action, one draft, one proxy invocation and the expected report. No query template or list of customer IDs was in the prompt.

## What if a row determines the next service call?

[The combined example](query-and-services.md) uses the same SQL method. The
worker checks incidents for customers above a spending threshold and chooses
a support or offer route. Both ordinary and parallel tool loops get the same
operations. The database still has no knowledge of incidents or offers.

## Does the computation change?

The [query beans](../services/examples/scenarios/QueryBeans.kt) accept query text plus two bound values. The model can change the structure of a query or reuse one structure with different inputs. The [reusable program tests](../services/examples/scenarios/QueryProgramTest.kt) distinguish the two.

| Request | What the model wrote | Where the computation ran |
| --- | --- | --- |
| [Find all top spenders, including ties](../services/flows/sql-leaders.js) | Four CTEs, separate line and refund aggregates, joins, a threshold and a `DENSE_RANK` window | SQLite via `SalesReports.sql` |
| [Find everyone at or above the threshold](../services/flows/sql-totals.js) | Two CTEs and grouped net spend with a different final selection | The same SQL method |
| [Find qualifying customers through orders](../services/flows/graph-totals.js) | A parameterized graph pattern, paid-state check, aggregate, filter and ordering | `OrderGraph.cypher` backed by Neo4j or an optional virtual graph |

The leaders prompt specified CTEs and `DENSE_RANK()`. The refund draft had fixed arguments. Only the reusable queries below took new inputs. Both SQL prompts directed the model to aggregate the two child tables separately. This matters because order O1 has two lines and two refunds. A direct join of both would double its net. The graph projection already carries net cents on each order. The graph does less arithmetic than the SQL version.

The model saw the schema and types before the test supplied any case values. Each saved program runs unchanged on the following inputs. The host checks the two bindings before dispatch and after the call. For these reusable programs, it compares the final rows to the exact proxy response. A separate Kotlin calculation checks the business answer in the test.

| Region | Minimum cents | SQL leaders | All qualifiers in SQL, stored Cypher and virtual Cypher |
| --- | ---: | --- | --- |
| west | 600 | C17 1000, C24 1000 | C17 1000, C24 1000, C39 600 |
| west | 601 | C17 1000, C24 1000 | C17 1000, C24 1000 |
| east | 900 | C41 1500 | C41 1500 |
| west | 1001 | None | None |

## What if I expose the query method as a tool?

The model supplied the reporting logic. For a single query the database can
execute that logic with or without a JavaScript worker. We [checked that locally](../tools/comparison/SqlComparisonProbe.java).
We took the SQL and bindings each saved program sent to the Spring proxy and
passed them to the same proxy through an ordinary Embabel tool. In all nine
pairs the two paths returned the same ordered `Report`. This isolates execution.
We then asked two independent model sessions a new question about spending
above the regional average. [Both first drafts worked](sample-comparison.md#can-the-model-write-the-query-either-way).
All five inputs matched through a worker and both ordinary and direct-return
tool loops. We used scripted loop responses to run the drafts. We haven't
compared live end-to-end authoring or run that control on either graph.

## Where does filtering happen?

The stored graph has five customers and seven orders. In the virtual run, the host starts with customer anchors, obtains orders from a synthetic producer on demand, executes the read, then checks that rollback left zero graph nodes. The fixture supplies the synthetic source data to the adapter. These measurements count what the producer returns to the graph engine.

We [asked for the region on the customer pattern](../services/examples/scenarios/QueryProgramTest.kt#L35-L46). In the [fresh graph run](#fresh-graph-run-after-both-fixes) the synthetic producer returned **5 orders for 3 customer keys** in the west at both 600 and 1,001 cents. The first query returned three rows. The second returned none. The [recorded counts](../services/flows/query-runs.txt) measure work inside the adapter. They don't tell us how much data crossed the network.

An earlier handwritten variation moved the predicates into a combined `WHERE`. The original note reported seven orders for five keys and the same three rows at 600 cents. We have no matching trace for that control in this checkout. I'd leave it out of a performance comparison.

## What failed during the experiment

The first remote graph attempt reached the proxy and failed. The model had emitted `LIMIT 10`, which was consistent with the advertised row limit. The initial read vocabulary refused it. The bean now accepts a trailing limit from one through ten. The fixture still enforces the response cap independently.

The unchanged draft then passed all four Neo4j cases, but the first virtual callback hit the five-second attempt deadline while starting a JVM. Its receipt was still in flight. The host now starts the trusted provider before launching the worker, waits for readiness and creates a fresh graph on every call. The attempt deadline is unchanged. Replaying the original JavaScript then passed all eight remote graph cases. There was no model request during that replay.

These are the saved JavaScript source hashes, before the framework linked the service bindings. The test harness compares linked source and operations to each remote session and checks that each attempt has a distinct worker.

| Saved draft | SHA-256 |
| --- | --- |
| Refunds | `ab23039096a9c97937f36f3402d1c74f8276611ee394f864ca55e7311a9eb039` |
| SQL leaders | `ab9b8ad4c8970b20b230c7287227992b1d550bdd1843e9750bee08397f79530a` |
| SQL totals | `25cf7aa55aaec5cea7d2722afb2b9805c8118401004bdfb5d7d21f93118f3d60` |
| Graph totals | `aff084294aad93fc0aff3be1a15bd100b88e0f4767e9bd6568583083f5ed07a4` |

## Fresh graph run after both fixes

A separate live generation returned the following JavaScript. It groups on the customer ID before filtering. The earlier draft grouped on the customer node. The source SHA-256 was `23ad99ff14135fe6959183c5405c7b8edf6d9b4ee6b0ee5ea510b500ced0b342`.

```javascript
function main(input) {
  var statement = "MATCH (c:Customer {region: $region})-[:PLACED]->(o:Order {state: 'PAID'}) WITH c.id AS customer, sum(o.cents) AS score WHERE score >= $minimum RETURN customer, score ORDER BY score DESC, customer ASC LIMIT 10";
  return {rows: orderGraph.cypher(statement, input.region, input.minimum)};
}
```

One model request produced eight executions in distinct off-machine Linux x64 Node 26.11.1 containers. Each session reported the same linked source digest and one `orderGraph.cypher` callback. The four Neo4j runs and the four on-demand runs all matched the independent calculation. The virtual producer returned 5, 5, 2 and 5 orders respectively. The engine returned 3, 2, 1 and 0 result rows. The graph had zero nodes after each rollback. This was a real query engine over a synthetic order producer.

## Limits of the result

[Region authorization tests](method-security.md) replay the same SQL program locally and remotely. With a west-only grant, the host refuses the east argument before entering the proxy. Changing the host grant to east lets the same request return C41.

- An application can use the existing service catalog for a query-capable method with a supported wire contract. It must supply a dialect description, approved schema and serializable types. This example uses `String`, `Int` and `List<Score>`. A general JDBC cursor, graph node or arbitrary map needs an adapter.
- A method marked `@CodeModeRead` is a powerful grant if it accepts query text. The worker sandbox has no control over SQL executed by the host. Treat the whole source visible to the query as exposed. A bound region argument alone cannot force a query to use that predicate. Use caller-scoped data and database-enforced privileges before admitting real customer data. Apply the same scope before each virtual fetch.
- SQLite gets only a disposable synthetic projection. Query-only mode, disabled extension loading, attachment and execution limits, ten rows and strict column types bound the exercise. The [Neo4j fixture](../services/examples/scenarios/Neo4jFixture.kt) reopens its seeded volume read-only and verifies a write refusal. Its containers have no external network. The Cypher vocabulary check is example-specific. None of these tests certifies arbitrary queries against a production database.
- The result checks establish what was called and returned. The verifier for business meaning is specific to these questions. The simple refund Action uses typed conversion and an independent test assertion. It has no general semantic verifier.

## Verification record

The measurements below predate the native Action API. I used the Agent prototype at `ac805a1246699317a7410ac999f780ae08788ebc` plus the query example in this worktree. A fresh Codex CLI invocation read each synthetic prompt. The model never received fixture rows. The host used JDK 21, Spring, SQLite JDBC 3.53.4.0 and a disposable Neo4j 5.26.21 database. JavaScript ran off-machine. The host owned the database connections and the virtual provider.

| Successful remote runs | Model requests | Distinct workers |
| --- | ---: | ---: |
| One refund investigation | 1 | 1 |
| Two SQL reports, four inputs each | 2 | 8 |
| Replay of the first graph program | 0 during replay | 8 |
| New graph program against both backends | 1 | 8 |

These [25 successful runs](../services/flows/query-runs.txt) exclude the failed and incomplete attempts described above and their partial runs. The original graph draft took a separate model request. I added the pre-dispatch comparison of bound arguments after the first live SQL run. The saved SQL programs passed that check locally. The new graph program passed it remotely. The full default prototype run passed the local qualification check with 196 executed, 45 skipped and zero failures. Separate opt-in tests supplied the remote and virtual evidence.

## Reproduce from code-mode-prototypes

Follow the [prototype build instructions](../README.md#build-and-run). The default path runs saved SQL programs in local JavaScript workers and checks [input and result constraints](../services/examples/scenarios/QueryBeanTest.kt).

```sh
mvn -Dtest=QueryBeanTest,RefundInvestigationTest,QueryProgramTest test
```

Set `CODE_MODE_QUERY_NEO4J=1` with Docker and a preloaded `neo4j:5-community` image to opt into the stored graph. For the optional on-demand graph, set `CODE_MODE_VIRTUAL_QUERY` to an absolute path to a trusted test executable implementing [this host protocol](../services/examples/scenarios/VirtualQuery.kt). The adapter runs outside the guest. It accepts `--serve`, announces `READY`, reads one JSON object per line with customers, orders, statement and parameters, and returns a JSON array of customer and score pairs on one line. No adapter is required for SQL or stored Cypher.

Use the [remote worker settings](../services/remote.md#reproduce-on-another-machine) to replay the saved graph program remotely. To generate new drafts, also set `CODE_MODE_SCENARIO_AUTHOR` to a trusted executable that reads the prompt on stdin and writes just JavaScript on stdout. Test reports identify skips. Each fresh draft is saved in `target/live-<scenario>/program.js` with its prompt. A fresh run can produce different source or fail. Do not count replay as another live generation.
