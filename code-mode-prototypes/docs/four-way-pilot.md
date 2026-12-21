# Can one Action answer new business questions?

## Protocol frozen before the four-way run

Use the [SQL cases and graded sequence](matched-pilot.md#protocol-frozen-before-paid-requests)
and [recovery questions](recovery-pilot.md#the-requests) without changing their prompts,
data, deadlines, tool limits or expected answers. Each combination runs twice, with a
new Spring fixture and conversation each time. Use GPT-6 Luna with reasoning effort
none, strict structured output and the original SQL hint. Compare the registered
Code Mode Action in a fresh GraalVM worker, default Embabel loop, Spring AI ChatClient
and LangChain4j 1.25.0 AiServices. Run 32 SQL and 48 recovery trials. Reverse the SQL
route order for repeat two. Rotate the first recovery route by case, reversing the
rotated sequence on repeat two. Report both pilots separately.

The [LangChain4j adapter](../services/examples/scenarios/PilotLangChain.kt) registers
ToolSpecifications and ToolExecutors. AiServices chooses when to call the model and
dispatches its tool requests. The adapter translates its message history to the common
HTTP adapter, preserving call IDs and tool replies. All three tool loops present
the same definitions and use the same callbacks. Code Mode receives signatures,
writes JavaScript once and calls the scoped services via the worker. The host checks
its call and release policy. Tool loops call the shared catalog directly. This tests
these configurations with a common model adapter, not each vendor's transport defaults.

Count an answer only if its typed, ordered rows and audited calls pass. Include errors
and incorrect answers in total usage. Report tokens and list cost per attempt and per
correct result, leaving the latter undefined for zero passes. Use the recorded API
counters, including cache reads and writes. Actual charges are unknown. Measure elapsed
wall time through fixture setup, model calls and execution including process startup.
Use the [same accounting](matched-pilot.md#gpt-6-luna-result) as the earlier pilot.

The two changed requirements are regional selection and constrained pair allocation.
Report passes out of eight, the number of new jobs passing all four trials, and marginal
application lines against the frozen fixed implementation. Replay every complete
recovery draft against all six [additional portfolios](../services/flows/recovery/holdout.json)
in GraalVM without filtering late products. Report initial failures separately.
These portfolios were already available to the experimenter and stay out of the model prompt.
A replay tests reuse, not fresh authoring or human time saved.

Run two supplemental LangChain4j SQL controls on GPT-4.1 mini (2025-04-14), original
prompt and structured with the SQL hint. These 16 attempts extend historical controls
and are separate from the four-way comparison. Across the 96 planned attempts allow
at most 576 HTTP requests, six per attempt, 16 KiB request bodies and 1,024 output
tokens each, with 45-second timeouts. No configured retries or replacement trials.
Stop on authentication, permission, model availability or rate-limit errors.
