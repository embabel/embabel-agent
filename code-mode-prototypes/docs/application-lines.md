# How much application code do two support queues need?

**Code Mode took 25 lines, within the 24–28 lines for the three tool integrations.**
None needed a handwritten tool wrapper. The fixed Embabel Action took 51 lines for both
jobs and used no model. Each generated program used one model turn. The outreach program made
six service calls and the refund program made four. Both used a new support assignment
on replay. The rule and the underlying ticket data stayed inside the service.

For algorithm changes, [the recovery study](recovery-pilot.md) measures fixed Kotlin
edits, coding-assistant time and a failure on previously unseen inputs.

For comparative model cost, use the [matched usage pilot](matched-pilot.md#gpt-6-luna-result).
The two new drafts below are a separate check of the application examples.

## One storefront, two requests

A sales operator wants to prioritize outreach. A support lead wants an escalation queue.
Both use the [same synthetic order projection](../services/examples/scenarios/QueryBeans.kt)
and [four Spring services](../services/examples/scenarios/FollowUp.kt). The application
already owns the read-only SQL boundary, incident state, support ownership and offers.
The result in both cases is an ordered list of customers, integer scores in cents and routes.

* **Outreach** ranks west-region customers with at least 600 cents of net paid spend.
  Order O1 has two lines and two refunds. Joining the raw tables would count both twice.
  C17 and C24 tie at 1,000 and sort by ID. At 900 or more, check incidents before
  choosing a route. C17 needs team-violet, C24 gets review-27. C39 qualifies at exactly
  600 and gets review-12 without an incident lookup. Its pending 5,000-cent order is excluded.
* **Refund escalation** ranks west-region customers with at least 100 cents refunded on
  paid orders. Check incidents even for a customer at the threshold. SQL returns C17 at
  150 and C39 at 100. Only C17 has an open incident, so return one row and never request
  an offer. A closed incident leaves the queue empty even when both refunds still qualify.

The original and changed-data expectations check the SQL rows, required proxy calls,
customer arguments, dependency order, typed result and unnecessary reads. A pending
250-cent order drops C17 to 750 and bypasses its incident check for outreach. An empty
store permits only SQL. After the live run we also added a synthetic assignment rule.
At minute 29 C17 belongs to team-violet. At minute 30 an unacknowledged incident reaches
its response deadline and the service returns duty-manager. Both unchanged programs
used that new route. The model never received this rule. This last check is an offline
extension, separate from the original live grading.

## How generated JavaScript calls existing Spring beans

The [refund draft](../services/flows/follow-up/queue-drafts.jsonl) starts by writing
a SQL statement. Here is the next part of that model output. The JavaScript decides
whether to ask for a support owner based on the reply from the incident desk.

```javascript
  var matches = salesReports.sql(statement, "west", 100);
  var rows = [];
  var i;
  var match;
  var isActive;
  var assignedRoute;
  for (i = 0; i < matches.length; i++) {
    match = matches[i];
    isActive = incidentDesk.active(match.customer);
    if (isActive) {
      assignedRoute = supportTeam.owner(match.customer);
      rows.push({customer: match.customer, score: match.score, route: assignedRoute});
    }
  }
```

1. The [two-job example](../services/examples/scenarios/QueueApplications.kt) enables
   [Spring discovery](../services/main/spring/EnableCodeModeServices.kt). At context
   startup the scanner finds approved `@CodeModeRead` methods on services or their
   interfaces. It retains managed receivers, including existing proxies. The matched
   cost pilot instead supplied the four proxies in an explicit catalog.
2. The [Action](../services/examples/scenarios/FollowUp.kt) narrows the catalog to
   four types. The [author](../services/main/api/ServicePrograms.kt) gets signatures
   and a task without model tools. The same fixture also carries tool annotations
   for the comparison routes. Code Mode does not use them.
3. For each execution the [JavaScript linker](../services/main/spi/ServiceLanguage.kt)
   builds functions for the selected service operations. For example,
   `supportTeam.owner(customer)` sends a named call and its arguments to the host.
   These names come from the service view or its configured alias. The worker has
   no Spring container or Java references.
4. The [host binding](../services/main/api/ServiceCatalog.kt) decodes arguments and
   [invokes the retained receiver](../services/main/spring/CodeModeMethodSecurity.kt).
   Spring resolves the current target behind a scoped proxy when the call arrives.

### One context, one program, changing targets

The [scoped-proxy test](../services/examples/scenarios/ApplicationLinesTest.kt)
keeps one Spring context, the same registered Action, both desk proxies and the saved
refund program. It changes the target objects by ending a simulated caller scope
between invocations. Spring creates the proxies. The test supplies no tool loop,
handwritten callback or explicit catalog.

| Snapshot | Returned queue | New support target created |
| --- | --- | --- |
| Open for 29 minutes | C17, 150, team-violet | Yes |
| Open for 30 minutes | C17, 150, duty-manager | Yes |
| Closed | Empty | No |

The earlier deadline test built a fresh context per case. This replay isolates
runtime target selection within one context. It does not add a new service to a
running catalog, expose unannotated methods or make any new model requests.

```sh
mvn -Dtest=ApplicationLinesTest#generatedJavaScriptFollowsCurrentSpringTargets test
```

## Count the application, including service exposure

| Application | Descriptions | Method annotations | Wiring and workflow for first job | Outreach | Refunds added | Both |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Embabel Code Mode | 7 | 4 | 14 | 25 | 0 | 25 |
| Classic Embabel tools | 7 | 4 | 14 | 25 | 0 | 25 |
| Spring AI | 7 | 4 | 13 | 24 | 0 | 24 |
| LangChain4j | 7 | 4 | 17 | 28 | 0 | 28 |
| Fixed Embabel Action | 0 | 0 | 36 | 36 | 15 | 51 |

The [counter](../tools/count-application-lines.py) measures physical, nonblank,
non-comment lines in [compiled Kotlin examples](../services/examples/scenarios/QueueApplications.kt)
and the [existing Action](../services/examples/scenarios/FollowUp.kt). It includes
annotations, braces, embedded SQL, typed result conversion and route-specific wiring.
The examples live in test sources. This is a measure of code an application would own.
The benchmark adds **zero production framework lines**.

All five examples start with the same services, result types and Spring container.
Each dynamic path assumes its model client or sandbox provider is already available. Excluded are these shared prerequisites,
package declarations, imports, dependencies, test scaffolding, recorded replies,
runtime-generated programs and user questions. The service annotations sit together on
the fixture so all paths run through the same proxies. Charge each path only its own
four annotations and one copy of the seven lines of descriptions. The fixed path uses
neither. Shorter descriptions, wrapping and existing configuration can shift these
small differences. These counts describe these implementations. They cannot estimate engineering time.

* **Code Mode** uses six lines of [opt-in discovery](../services/main/spring/EnableCodeModeServices.kt)
  and sandbox configuration plus an eight-line Action. Spring discovers annotated reads
  when the context starts. The Action scopes four types. The generated JavaScript chooses
  calls at runtime. An arbitrary unannotated service does not automatically become callable.
* **Classic Embabel** injects four beans and calls `withToolObjects`. Its
  [extractor](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/core/support/toolUtils.kt)
  reuses Spring AI annotations on this classpath. **Spring AI 2.0.3** registers the beans
  directly with [ChatClient tools](https://docs.spring.io/spring-ai/reference/2.0/api/tools.html).
  **LangChain4j 1.25.0** uses [annotated tools](https://docs.langchain4j.dev/tutorials/tools/)
  and a typed [AI Service](https://docs.langchain4j.dev/tutorials/ai-services/).
  Its Kotlin result decoding also uses the Jackson 2 Kotlin module. All four dynamic
  approaches accept the second question as input within the existing service scope
  and result type. A new service or output contract could require edits.
* **Fixed Embabel** takes a job enum and encodes the two queries and control flows.
  The first count includes the selector. Adding refunds costs one enum entry, one
  branch and a 13-line method. This is a useful baseline for stable jobs, with no
  inference cost or generated-code worker. It cannot interpret a new request by itself.

Formatting matters here. Of the 51 fixed lines, 17 are SQL query text. The generated
JavaScript contains 24 and 18 lines respectively, each with its SQL on one long line.
If an application checked those programs in and maintained them, the ownership
calculation would change. The zero-line increment assumes a new user request.

The examples share access to the same business reads. They do not demonstrate equal
enforcement. Code Mode has a sandbox, scope and call limits. The direct tool examples
use native registration and rely on the services and the test oracle. Matching every
policy, providing wrappers for immutable third-party beans, or operating a worker
could change the application cost.

## Two fresh Code Mode requests

We capped each job at one GPT-6 Luna request, 1,024 output tokens, a 16 KiB
request body and 45 seconds for HTTP. We used structured draft output, reasoning effort
set to `none`, no retries and the registered Action with a local Rhino worker. Outreach includes the
same SQL aggregation hint as the matched Luna pilot. No customer IDs or expected routes
are in the questions. Both returned HTTP 200 and passed on the original data.

| Request | Input | Output | Cache reads / writes | Proxy calls | HTTP / trial seconds | List USD |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Outreach | 523 | 387 | 0 / 0 | 6 | 3.696 / 5.234 | 0.0002458 |
| Refunds | 438 | 294 | 0 / 0 | 4 | 2.670 / 3.009 | 0.0001908 |

[Provider records, drafts and reports](../services/flows/follow-up/queue-drafts.jsonl)
show 1,642 total tokens and two turns. The [list rates](https://developers.openai.com/api/docs/models/gpt-6-luna)
give $0.0004366 for both at $0.10 per million input and $0.50 per million output.
Billed cost is unknown. Trial time includes fixture setup and worker startup.
One sample per job cannot establish latency or success rates.

The [offline test](../services/examples/scenarios/ApplicationLinesTest.kt) replays each
saved draft and runs the fixed Action across all five states. For the original orders
at both assignment times it also exercises classic Embabel scripted tool invocations
and the Spring AI and LangChain4j tool loops with scripted model replies. The final
scripted answers include the expected owner. The test checks actual proxy results
independently. These checks establish that registration, dispatch and typed results
work. The [four-way live run](four-way-pilot.md) measures LangChain4j usage through
AiServices with the same callback definitions as the other tool loops. It uses a
separate adapter so all three loops send the same schemas to the model.

## Reproduce

[Build the matching framework snapshot](review-guide.md#build-order) first. From
`code-mode-prototypes`, run the following offline checks.

```sh
mvn -Dtest=ApplicationLinesTest test
python3 tools/count-application-lines.py
```

For two new paid requests supply `OPENAI_API_KEY` in the execution environment.
The test requires a new `target/queue-drafts.jsonl`. It leaves the recorded evidence intact.

```sh
CODE_MODE_QUEUE_DRAFTS=1 mvn -Dtest=ApplicationLinesTest#freshDrafts test
```
