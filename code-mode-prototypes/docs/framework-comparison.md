# Framework comparison and code mode decision memo

## Decision

Preview the design behind an explicit opt-in. Do not ship it now. The case rests on one narrow difference. A planned, scoped, typed Action can let a model-written program call existing Spring proxies on the waiting caller thread, so the tested Spring method security and transaction cases apply as they do for ordinary calls. Competing stacks document pieces of this. OpenAI's Programmatic Tool Calling is strong counterevidence: generated code plus preserved tool policy is not unique to us. We have not tested an equivalent in any of them.

For a JVM team, the concrete outcome is a typed Action result, a caller proxy context and a deployment choice (local, child process or remote worker) in one Java or Kotlin codebase. Scope cannot grant credentials or guarantee every advisor runs. Tests must keep separate permission checks as application responsibilities.

This is a capability map from vendor pages checked on 2026-12-18 and from this repo. It is not a benchmark and does no cross-framework comparison of results. A blank cell or "not on the checked page" means that page is silent, not that the feature is absent. "Base" means the merge base of this branch and main, the common ancestor described in the [review guide](review-guide.md). "Branch" means the framework changes in `embabel-agent-api` since that point. "Prototype" means `code-mode-prototypes`, which is not shipped.

## Whole frameworks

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

"Workspace" means files and shell. It is distinct from tools that generated code can call. A workspace row can still be useful, it solves a different problem.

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

### What a JVM team gets from Embabel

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

Pydantic AI and OpenAI Agents are close. Their nested hooks are documented, so each can intercept tool calls. Spring interception differs in kind. Spring decides on the proxy, with `@PreAuthorize` before the body and `@PostAuthorize` after, using the host's authentication. Pydantic's pages describe hooks and approvals, not an application security context. We did not test either side against the other.

## Trust and isolation

| Choice | Boundary | Risk that remains |
| --- | --- | --- |
| Integer provider (verified on JDK 21 per its README) | Fixed checked arithmetic, bounded source and stack | Direct use shares the JVM. The adapter has no network or file restriction |
| JavaScript isolate (JDK 25, Graal native image) | `UNTRUSTED` policy, fresh VM and heap, no host objects | Same process. No wall deadline or process memory cap. Platform native runtime to trust |
| GraalVM service worker | `UNTRUSTED` isolate inside a child JVM, JSON callbacks and external deadline | Host OS privileges, native dependency trust and aggregate resource limits. Refuses `NO_NETWORK` |
| Child JVM Rhino | Separate process, host mediated callbacks | Runs under the host account. A child process alone does not isolate files or network |
| Remote Node worker | Separate machine and container | Worker and Docker host are inside the trust boundary. The hash check shows consistency, not attestation |

The first two share in-process risk and neither has service callbacks. There is no default safe JavaScript engine. None is shipped.

## Controls and effects, then live report

These are separate runs and should not be read together. The effects table uses fixed JavaScript. The live comparison below is a different test.

| Effect test | Result | Source |
| --- | --- | --- |
| View only caller, `@PreAuthorize` | Body not entered, 0 rows, `BEFORE_INVOCATION` | [Write timing](method-security.md#when-did-the-denial-happen) |
| `@PostAuthorize` refusal | Body ran, 1 row stays with the service's own transaction, 0 rows under an outer code-mode transaction, `AFTER_INVOCATION` | [Write timing](method-security.md#when-did-the-denial-happen) |
| Exception after insert, nested pre-check | Rolled back, timing `UNKNOWN`, write may have run | [Write timing](method-security.md#when-did-the-denial-happen) |
| Conflicting retry | A real Action retried after the first commit gave two rows with insert every time and one row with a unique key and prior-result lookup | [Retry test](qualification.md) |
| Outer [transaction](../services/transactions.md) | Rolls back enlisted work only. External effects and independent transactions can survive | [Transactions](../services/transactions.md) |
| SQL scope | Argument checks only, the source must enforce row scope | [Method security](method-security.md) |

Use pre-authorization for writes and reconcile before retrying.

**Combined recorded test** ([query and services](query-and-services.md)). For the original synthetic fixture, the first request needed 1 live author request for the program, against 4 live model responses per tool loop. All three approaches made 6 calls. Order O2 then became pending, so customer C17 dropped from 1,000 to 750 cents. The same program, replayed deliberately and not cached automatically, skipped an incident lookup and changed route without a new draft or author request, using 5 calls instead of 6. The loops used a text adapter around the catalog, so there is no policy parity with the program path. This is not one overall live run, and we did not measure cost, speed or accuracy.

Method-security AOP results are in the [effects table](method-security.md) and the retry result is the [retry test](qualification.md). Neither is part of the live test. The [renewal comparison](what-changes.md) records nine loop combinations and 39 local controls with a [runner](../tools/comparison/check.py). A single SQL question is fine with a [direct return tool](sample-comparison.md).

## Cost of trusted validation

Typed decoding checks the declared shape. A host that needs the business answer verified can add an optional acceptance check, which is extra work. The local median demo duplicated a small computation as an independent oracle, and the [local execution notes](local-execution.md) say a fixed calculation belongs in ordinary code. You also pay for model authoring, a worker, a policy surface and program review.

## Best case for and against

For. The reuse of the Spring proxy on the caller thread, inside one planned and typed Action, keeps existing authorization and transactions in force. A reviewed program is replayable on new data without another authoring request.

Against. OpenAI Agents, Pydantic AI and Microsoft already document code with tool callbacks and hooks or middleware. OpenAI's page also documents approvals, pause and resume and schema validation on nested calls. Deep Agents documents interpreter composition. Cloudflare documents replay and compensation. Microsoft's page limits middleware coverage and says so, which supports the need for host side policy but does not show Spring does it better. Our evidence is synthetic, comes from one team, and no matched suite exists.

## Conditional judgment

- Against Spring AI core, Agent Utils and LangGraph, the prototype adds a program path they do not document on the checked pages.
- Against Deep Agents, Pydantic AI, Microsoft and OpenAI Agents, the Spring-specific gain is reuse of existing proxy policy for JVM users. A team without Spring loses that gain, not the rest of the value. A stable typed Action inside planning, an optional provider, and replay with fresh checks and receipts do not depend on proxies. The sandbox also runs standalone with no agent or model ([standalone example](../sandbox/README.md)). The demonstrated Action example is [DiscountActionTest](../services/examples/live/DiscountActionTest.kt), which takes an `OperationContext` and uses Spring services. Equivalent integration on a non-Spring service stack is unproven, and `ServiceCatalog` imports Spring. We make no claim of a Spring-free dependency or of superiority in a head-to-head test. Users without Spring should next evaluate the standalone sandbox with their own provider and service wrappers.
- Against Cloudflare, the gain is JVM integration only. Its replay and approvals are a different design.

## Use or avoid

- Use it when the question needs a new combination of existing Spring operations and a reviewable program is worth one authoring request.
- Avoid it for a fixed rule: write an ordinary Action.
- Avoid it for one query: use a [direct return tool](sample-comparison.md).

## Gates before any release

1. Read only first, as [qualification](qualification.md) recommends.
2. Pre authorization on every write, an operation key and reconciliation.
3. A shipped engine with deadline and memory controls, verified in the deployment.
4. Data policy for prompts, results and the worker operator.
5. Quotas and call budgets, since the isolate has no wall deadline or process cap.
6. A matched acceptance suite with unseen requests, refusals and equal batching for each approach.

Revisit the decision if the matched suite shows tool loops need no more developer change, or if no maintained engine with these controls appears.
