# Code mode combines generated programs with Spring proxy calls inside an Action

## Decision

Limit the proposed preview to approved reads. The [Spring tests](../services/spring.md)
show that dispatch on the waiting caller thread preserves the tested security
and transaction behavior. Other frameworks also support generated programs
and tool policy. The evidence does not establish JVM exclusivity.

The tables describe documentation checked on 2026-12-18. A missing entry
means the cited page did not describe that capability. The [live benchmark](four-way-pilot.md)
compares a smaller set of implementations on synthetic tasks.

“Base” refers to the Agent baseline in the [review guide](review-guide.md).
“Branch” covers changes to `embabel-agent-api`. “Prototype” covers the separate
`code-mode-prototypes` module.

## Framework capabilities

| Framework | Unit of work | Who coordinates | State and types | Where business logic enters | Documented strength |
| --- | --- | --- | --- | --- | --- |
| Embabel base | Typed [Action](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/core/Action.kt) toward a goal | A [planner](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/core/support/SimpleAgentProcess.kt) picks the plan and the model works inside actions via [tool loops](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/loop/support/DefaultToolLoop.kt) | Typed [Blackboard](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/core/Blackboard.kt) | Annotated methods on Spring beans | Typed planning over domain objects on the JVM |
| Embabel branch | Same Action, which can call `context.codeMode()` | Planner still sees one Action. The model writes the call sequence inside it | Declared return type and scope | Existing Spring proxies | See the execution matrix |
| [Spring AI core](https://docs.spring.io/spring-ai/reference/agents/index.html) | `ChatClient` loop, or incubating `Agent<I, O>` | [Tool advisor](https://docs.spring.io/spring-ai/reference/tools/loop.html) runs the loop. A [graph agent](https://docs.spring.io/spring-ai/reference/agents/graph.html) uses written edges | Typed graph agent, incubating | [`@Tool`](https://docs.spring.io/spring-ai/reference/tools/defining.html) methods | Graph shape, crash recovery and human waits are documented |
| [LangGraph](https://docs.langchain.com/oss/python/langgraph/overview) | Node in a graph | Developer writes edges and can mix deterministic and model steps | Shared graph state | Node functions | Durable execution, streaming, human review |
| [LangChain](https://docs.langchain.com/oss/python/langchain/agents) and [Deep Agents](https://docs.langchain.com/oss/javascript/deepagents/overview) | Model loop with planning, files and subagents | Model plus middleware | Virtual filesystem and long term memory | Tools | Subagents in isolated context windows |
| [LangChain4j](https://docs.langchain4j.dev/tutorials/agents/) | Agent or AI service | Workflow or model driven patterns | Typed services | [Annotated tools](https://docs.langchain4j.dev/tutorials/tools/) | JVM library |
| [Microsoft Agent Framework](https://learn.microsoft.com/en-us/agent-framework/overview/) | Agent or workflow step | Explicit graph or model | Sessions, context providers | Functions, MCP | Middleware and workflows |
| [OpenAI Agents](https://openai.github.io/openai-agents-python/multi_agent/) and [ADK](https://google.github.io/adk-docs/agents/workflow-agents/) | Agent | Model or code orchestration. ADK adds fixed workflow agents | Not covered here | Tools | OpenAI Agents documents orchestration by code as more deterministic |

For measured results, see the [four-way study](four-way-pilot.md) over the same Spring services.

## Execution matrix

"Workspace" means files and shell. It is distinct from tools that generated code can call. The table records workspace access separately.

| System | Generated code calls app tools | Where it runs | Typed final result | Policy on those calls | Packaging |
| --- | --- | --- | --- | --- | --- |
| Embabel, [integer provider](../providers/integer/README.md) | No. One integer in and out | Direct method shares the JVM. The adapter starts a fresh child JVM with no OS restriction on files or network | Host assessment | None, no callbacks | Prototype |
| Embabel, [JavaScript isolate](../providers/javascript-isolate/README.md) | No. JSON in, one int out | GraalVM isolate inside the same OS process, JDK 25 and native image | Host assessment | None, no callbacks | Prototype |
| Embabel, [GraalVM service worker](../providers/javascript-isolate/README.md#service-worker) | Yes, through Spring proxies | Fresh JDK 25 child JVM and JavaScript isolate | Declared Action type | Host authorization, release checks and caller-thread dispatch | Prototype |
| Embabel, [child JVM Rhino](../sandbox/examples/worker/RhinoProviderTest.kt) | Yes, through Spring proxies | Child process under the host account | Declared Action type | Spring advice on the waiting caller | Prototype |
| Embabel, [off-machine Node worker](../services/remote.md) | Yes, host mediated | Docker worker on another machine, operator trusted | Declared type, host checked | [Spring method security](method-security.md) | Prototype |
| [Spring AI core](https://docs.spring.io/spring-ai/reference/agents/index.html) | The checked pages document no generated program path. The tool loop is documented | Not applicable | Typed graph agent, incubating | Not applicable | Core |
| [Spring AI Agent Utils](https://docs.spring.io/spring-ai/reference/agents/agent-utils.html), community add-on | Not on the checked page. It documents file tools plus a `Workspace` and a Docker shell `ExecBackend` | Directory confined files, shell in a container | Not on the checked page | Not on the checked page | Community, own release schedule |
| [LangGraph](https://docs.langchain.com/oss/python/langgraph/overview) | Not on the checked page. A node can be a deterministic function beside model steps | Graph runtime | Shared graph state | Not on the checked page | Core |
| [Deep Agents interpreter](https://docs.langchain.com/oss/python/deepagents/interpreters) | Yes, selected tools, with loops, retries and parallel batches | In memory QuickJS, needs `langchain-quickjs` | Not on the checked page | Not on the checked page | Add-on package |
| [Deep Agents sandbox](https://docs.langchain.com/oss/python/deepagents/sandboxes) | Workspace with an `execute` shell tool | Provider sandbox backends | Not applicable | Not applicable | Backend packages |
| [Microsoft CodeAct](https://learn.microsoft.com/en-us/agent-framework/agents/code-act) | Yes, via `call_tool` for provider owned host tools | Hyperlight (Python and .NET), Monty (Python), local subprocess (.NET) | Not on the checked page | Page says nested host tool calls skip per function middleware. FIDES is not supported with CodeAct providers | Backend packages |
| [Pydantic AI Code Mode](https://pydantic.dev/docs/ai/harness/code-mode/) | Yes | Monty sandbox | Yes, per type output functions that submit through `RunContext` | Hooks on nested tools still run. Approval or deferred calls need a `HandleDeferredToolCalls` capability | `codemode` extra |
| [Cloudflare Code Mode](https://developers.cloudflare.com/agents/tools/codemode/how-it-works/) | Yes, through connectors | Isolated Worker per pass | Not on the checked page | Runtime controls approvals and replay. Rollback runs optional connector `revert` compensators and is not database rollback | Experimental |
| [Claude programmatic calling](https://platform.claude.com/docs/en/agents-and-tools/tool-use/programmatic-tool-calling) | Yes, via paused `tool_use` blocks | Anthropic container | Not on the checked page | Your handler | Hosted API |
| [smolagents](https://huggingface.co/docs/smolagents/en/reference/agents) | Yes, `CodeAgent` default | [Local executor](https://huggingface.co/docs/smolagents/en/tutorials/secure_code_execution) or E2B | Not on the checked page | Not on the checked page | Native |
| [OpenAI Agents SDK sandbox](https://openai.github.io/openai-agents-python/sandbox/guide/) | Workspace only. Separate from the next row | Unix local runs host processes, Docker or hosted for untrusted work | Not on the checked page | Not on the checked page | Core |
| [OpenAI Agents SDK Programmatic Tool Calling](https://openai.github.io/openai-agents-python/tools/#programmatic-tool-calling) | Yes. A supported Responses model writes JavaScript that calls only explicitly allowed tools (`allowed_callers`). One result returns to the model | Fresh hosted V8, no Node.js APIs, filesystem or network. Rejected by Chat Completions and non-Responses backends | Return values of qualifying tools are validated against a strict object schema before the program sees them | Normal nested lifecycle: guardrails, hooks, timeouts, concurrency limits, approvals, sessions and `RunState` pause and resume. Page advises keeping high-impact tools as direct calls | Core SDK |
| [LangChain4j GraalVM](https://docs.langchain4j.dev/integrations/code-execution-engines/graalvm-polyglot/) | Not on the checked page | In process, documented as inherently dangerous | Not on the checked page | Not on the checked page | Add-on |

### JVM integration

The prototype already does this work. The comparison rows above show where each alternative stops on its checked page.

| Alternative | Documented partial route | What Embabel's prototype already does |
| --- | --- | --- |
| Spring AI core plus Agent Utils | `@Tool` loop, plus a confined workspace and Docker shell | Registers Spring proxies as program callbacks, scopes them per Action, types the result and records receipts |
| LangGraph | Developer written nodes and edges, with services called from nodes | Lets the model write the sequence inside one planned Action, so the graph stays one node |
| Deep Agents | Interpreter over selected tools, or a sandbox shell | Routes callbacks to Spring proxies on the waiting thread, with the host's security context, JDBC resources and MDC |
| Pydantic AI | Nested tool hooks and typed output functions | Calls go through Spring proxies, with `@PreAuthorize` and `@PostAuthorize` outcomes [tested](method-security.md), and one declared Kotlin or Java type |
| Microsoft CodeAct | Several backend levels. Its page limits middleware coverage | Calls use the proxy path, with method security [tested](method-security.md) |
| OpenAI Agents SDK | Programmatic Tool Calling with nested lifecycle and approvals | Same goal of preserved policy. Ours adds Spring proxies, a typed Action and JVM deployment choices. Not shown better |
| Cloudflare | Replay and optional compensation | Outer Spring transaction rollback for enlisted work, with limits below |

Pydantic AI and OpenAI Agents document hooks that can intercept nested tool calls. Spring decides on the proxy, with `@PreAuthorize` before the body and `@PostAuthorize` after, using the host's authentication. The Pydantic documentation covers hooks and approvals. This review did not compare their behavior under the same security context.

## Trust and isolation

| Choice | Boundary | Risk that remains |
| --- | --- | --- |
| Integer provider (verified on JDK 21 per its README) | Fixed checked arithmetic, bounded source and stack | Direct use shares the JVM. The adapter has no network or file restriction |
| JavaScript isolate (JDK 25, Graal native image) | `UNTRUSTED` policy, fresh VM and heap, no host objects | Same process. No wall deadline or process memory cap. Platform native runtime to trust |
| GraalVM service worker | `UNTRUSTED` isolate inside a child JVM, JSON callbacks and external deadline | Host OS privileges, native dependency trust and aggregate resource limits. Refuses `NO_NETWORK` |
| Child JVM Rhino | Separate process, host mediated callbacks | Runs under the host account. A child process alone does not isolate files or network |
| Remote Node worker | Separate machine and container | Worker and Docker host are inside the trust boundary. The hash verifies consistency. It provides no attestation. |

The first two share in-process risk and neither has service callbacks. There is no default safe JavaScript engine. None is shipped.

## Service calls and effects

These are separate runs and should not be read together. The effects table uses fixed JavaScript. The live comparison below is a different test.

| Effect test | Result | Source |
| --- | --- | --- |
| View only caller, `@PreAuthorize` | Body not entered, 0 rows, `BEFORE_INVOCATION` | [Write timing](method-security.md#denial-timing) |
| `@PostAuthorize` refusal | Body ran, 1 row stays with the service's own transaction, 0 rows under an outer code-mode transaction, `AFTER_INVOCATION` | [Write timing](method-security.md#denial-timing) |
| Exception after insert, nested pre-check | Rolled back, timing `UNKNOWN`, write may have run | [Write timing](method-security.md#denial-timing) |
| Conflicting retry | A real Action retried after the first commit gave two rows with insert every time and one row with a unique key and prior-result lookup | [Retry test](qualification.md) |
| Outer [transaction](../services/transactions.md) | Rolls back enlisted work only. External effects and independent transactions can survive | [Transactions](../services/transactions.md) |
| SQL scope | Argument checks only, the source must enforce row scope | [Method security](method-security.md) |

Use pre-authorization for writes and reconcile before retrying.

The [follow-up example](query-and-services.md) used one live generation and
four live responses per tool loop on the original data. Each path made six
service calls. After an order became pending, the saved program made five calls.
The text adapter used a different policy path. The [matched benchmark](matched-pilot.md)
records usage for separate fresh requests.

The [renewal comparison](what-changes.md) uses scripted responses.
The [local runner](../tools/comparison/check.py) covers 39 controls.

## Validation and maintenance

Typed decoding checks the shape of the result. The [median example](local-execution.md)
repeats the calculation to verify the answer. Include that work along with
worker maintenance, policy checks and program review when comparing approaches.

| Requirement | Starting point |
| --- | --- |
| Stable rule | Implement the rule in an ordinary Action. |
| Single query | Return the rows from a [direct query tool](sample-comparison.md). |
| New combinations of existing reads | Compare dynamic tool selection with the cost of authoring and checking a reusable program. |
| Spring advice | Exercise the actual proxy under the required caller context. The [discount example](../services/examples/live/DiscountActionTest.kt) uses Spring. |
| Execution without an agent | Evaluate the [standalone sandbox](../sandbox/README.md). The service catalog still imports Spring. |

## Gates before any release

1. Read only first, as [qualification](qualification.md) recommends.
2. Preauthorization on every write, an operation key and reconciliation.
3. A shipped engine with deadline and memory controls, verified in the deployment.
4. Data policy for prompts, results and the worker operator.
5. Quotas and call budgets, since the isolate has no wall deadline or process cap.
6. Extend the [matched tests](four-way-pilot.md) to unseen requests, refusals and equivalent batch operations.
