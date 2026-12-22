# Can Code Mode run in the application JVM?

Yes. A registered Embabel Action can generate typed Lisp, call approved Spring
services and return the same Kotlin report without starting a worker. **Keep this
default opt-in.** The interpreter handled the tasks we gave it. With reasoning
disabled, GPT-6 Luna often failed to write a program it would accept.

[What changed when we tried Haiku, Sonnet and Luna with reasoning enabled?](language-comparison.md)
The follow-up compares Lisp with checked TypeScript. This first pilot compares
Lisp with JavaScript and three tool loops.

The [Action](../services/examples/scenarios/ChangeFixture.kt) stays the same.

```kotlin
@Action(actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
@AchievesGoal(description = "Return the requested customer replacement report")
@CodeModeScope(Accounts::class, Care::class, Stock::class)
fun review(request: UserInput, context: OperationContext): FollowUpReport =
    context.codeMode().createObject<FollowUpReport>(request.content)
```

Here is the start of a program the model wrote for the constrained pair request.
The rest of the [program](../services/flows/languages/guided-recovery.jsonl)
is in the first `CAPACITY_SHIFT` trial.

```clojure
(let<- [history (accounts/history accounts)
        blocked (care/blocked care)
        options (stock/options stock)]
```

## What the application installs

The [Spring adapter](../services/main/spring/EnableCodeModeServices.kt) looks for a
`ServiceSandbox` first, then a `SandboxProvider`, then exactly one installed
`DefaultServiceRuntime`. This happens at startup when the application uses
`@EnableCodeModeServices`. A configured worker wins. Ambiguous providers, failed
startup and a lost worker never cause an automatic transition to Lisp.

The opt-in Maven profile adds the [Lisp adapter](../providers/typed-lisp/main/TypedLisp.kt)
and its service registration to the prototype JAR. It needs a local interpreter
dependency. The normal build has neither the registration nor that dependency.
This experiment changes the prototype language SPI to pass the input and output
shapes to `link`. The Agent Action API stays unchanged.

The host builds a typed schema from the selected annotated reads. Lisp receivers
represent service names. A request goes through the host port to the original
Spring proxy on the waiting caller's thread. The interpreter cannot acquire a
bean or call a general-purpose query facility. SQL is available here because a
specific service exposes it. That service still owns database permissions,
parameter binding and query limits.

The host rejects write contracts, incompatible languages and missing required
controls. The interpreter checks the program, its declared result and read-only
status before a callback. The host checks projected arguments, grants, call
limits and returned values. Tests cover a denial, refused writes and incompatible
worker requirements. They do not certify every Spring advisor.

**This shares the host heap.** Source length, interpreter steps and bounded JSON
conversion limit some work. A single operation can still allocate heavily.
Cancellation is cooperative. Use a separate worker when you require process
isolation or termination. An annotated read can still cause effects if the
application implements it that way.

The measurements below predate [scoped language services](api-review.md#what-can-the-author-call).
For the original author instructions and checker use [the pilot revision](https://github.com/embabel/embabel-agent/tree/9d56064969dbb5d0e7ceb87f8432e5d0cda6a4b7/code-mode-prototypes).

## Five routes, 100 fresh trials

We used GPT-6 Luna on 21 December 2026. Every route got the same ten synthetic
cases twice. The model received the same business questions, service capabilities
and report shape. Code Mode and tools use different instructions and protocols.
The model writes a program in one case and receives service replies in the other.

Totals include failures and every repair. Time is median elapsed seconds per
trial, including setup, inference and execution. Prices use the
[existing pilot rate card](../tools/summarize-pilot.py) and reported cache usage.
They exclude infrastructure. Actual charges may differ.

| SQL and follow-up services | Passed | Requests | Tokens | Estimated USD total | Median s |
| --- | ---: | ---: | ---: | ---: | ---: |
| Typed Lisp in the JVM | 4/8 | 16 | 21,706 | 0.004638 | 6.34 |
| JavaScript in GraalVM | 8/8 | 8 | 6,931 | 0.001832 | 4.23 |
| Embabel tools | 7/8 | 24 | 25,638 | 0.002993 | 4.25 |
| Spring AI tools | 6/8 | 24 | 25,662 | 0.003094 | 4.32 |
| LangChain4j tools | 6/8 | 27 | 28,872 | 0.003261 | 5.08 |

The [SQL fixture](../services/examples/scenarios/FollowUpActionTest.kt) grades
the query result, the customer-specific reads and their order. Twice the Lisp
program returned the right rows but checked incidents for a customer below 900
cents. Both failed. Both empty-data drafts failed before a read. The two
pending-order and two query-only reports passed after repair.

| Recovery, median and constrained pair | Passed | Requests | Tokens | Estimated USD total | Median s |
| --- | ---: | ---: | ---: | ---: | ---: |
| Typed Lisp in the JVM | 0/12 | 34 | 50,240 | 0.011727 | 10.34 |
| JavaScript in GraalVM | 10/12 | 14 | 19,101 | 0.006451 | 5.73 |
| Embabel tools | 2/12 | 24 | 22,674 | 0.001666 | 4.03 |
| Spring AI tools | 3/12 | 32 | 33,906 | 0.001897 | 4.12 |
| LangChain4j tools | 0/12 | 34 | 37,012 | 0.002084 | 6.28 |

JavaScript passed 4/4 recovery queues, 4/4 regional medians and 2/4 constrained
pairs. It used fewer tokens than the three loops on both suites. On recovery,
generating source cost more per attempt than returning a short report.
The [earlier four-way run](four-way-pilot.md) scored 12/12 on recovery with
JavaScript. Small runs vary.

## Where Lisp broke

| Suite | Language | Passed initial check | Correct on first draft | Extra requests | Finally correct |
| --- | --- | ---: | ---: | ---: | ---: |
| SQL | Lisp | 2/8 | 0/8 | 8 | 4/8 |
| SQL | JavaScript | 8/8 | 8/8 | 0 | 8/8 |
| Recovery | Lisp | 0/12 | 0/12 | 22 | 0/12 |
| Recovery | JavaScript | 10/12 | 10/12 | 2 | 10/12 |

Of 33 complete Lisp recovery drafts, 30 had mismatched delimiters and three
mixed integer and floating-point types. None reached a business method. One
trial in each language hit the output limit without a complete program.

We checked [supplied Lisp programs](../providers/typed-lisp/examples/LispReferenceTest.kt)
on both original portfolios and six additional ones. All 24 job and portfolio
combinations passed with 72 verified reads. The supplied SQL program also passed
all four variants. These checks establish that the adapter can execute the
algorithms. They say nothing about how often a model can write them.

### Separate prompt experiment

After examining the failures we added an unrelated book-list example, short
named steps and formatting guidance to the Lisp author prompt. We repeated all
20 cases with fresh authoring and the same limits. This was an exploratory
change. We kept it separate from the five-way comparison.

| Suite | First draft correct | Final | Requests | Tokens | Estimated USD total |
| --- | ---: | ---: | ---: | ---: | ---: |
| SQL | 4/8 | 5/8 | 13 | 20,502 | 0.004392 |
| Recovery | 0/12 | 2/12 | 32 | 61,554 | 0.015245 |

Both recovery passes were constrained pairs. The two successful programs passed
10/12 replays on new portfolios. More examples alone are a weak basis for
making this the general default. Next test whether constrained generation or
shorter, independently checked expressions reduce syntax failures. Freeze the
prompt first and test a second model.

## Can we reuse a successful program?

The [replay harness](../providers/typed-lisp/examples/LanguageReplayTest.kt)
uses the final available source from every trial. It constructs fresh Spring
proxies, binds the same service contract and runs without another model call.
The host grades the result and the calls on [six unseen portfolios](../services/flows/recovery/holdout.json).
A replay exercises the service sandbox directly. The live authoring trials
go through registered Actions.

| Original run | Planned | No source | Failed execution or check | Wrong report | Correct |
| --- | ---: | ---: | ---: | ---: | ---: |
| Lisp | 72 | 6 | 66 | 0 | 0 |
| JavaScript | 72 | 6 | 6 | 25 | 35 |
| Lisp with extra guidance | 72 | 0 | 48 | 11 | 13 |

The ten JavaScript programs that passed their original trial passed just 35/60
replays. Twenty of the 25 wrong reports came from the basic recovery queue.
Type checking cannot prove the selection rule. Keep a business check and test a
retained program with changed data before considering reuse.

## Build checks

On Java 21 the ordinary prototype build ran 250 tests and skipped 69. The Lisp
profile with reference checks, the local GraalVM worker and the paired replay
ran 268 and skipped 63. Both builds had zero failures. Their results overlap.
A second paired replay reproduced the full output byte for byte.

We also launched fresh Java 21 processes with the prototype JAR in place of
its classes directory and no model credentials. The ordinary application had
no interpreter on its classpath and rejected an unconfigured scan. The Lisp
application found its default and ran the registered Action using supplied
drafts. Both launches used the application dependencies and test fixtures.
There is no standalone distributable release in this branch.

## How to check the evidence

The [language harness](../providers/typed-lisp/examples/LanguagePilotTest.kt)
adapts Rod's evaluation approach to the existing Agent fixtures. It records the
first check separately, permits up to two repairs for check or execution failures
and stops at the first returned answer. A wrong answer never triggers feedback.
A repair includes the last draft and diagnostic. It starts a fresh read-only
fixture. The normal prototype invocation has no automatic repair loop.

The first run had smoke tests. We completed the full supplied-program checks
afterward and made them a precondition of future runs. JavaScript uses a Rhino
syntax check and executes in a separate local GraalVM process. Lisp uses its
own type checker and a short service guide. These checks differ in strength.
This comparison uses JavaScript, synthetic services and a compact guide. It
does not reproduce a TypeScript or graph benchmark.

Both arms used structured output with a 1,024-token completion limit, a
16 KiB request limit and reasoning disabled. The language order alternated.
The [tool loops](../services/examples/scenarios/PilotToolLoops.kt) ran separately,
with up to six requests and the same service quotas. Some background builds and
the follow-up prompt run overlapped control trials. Treat timings as descriptive.
The checked-in ledgers contain synthetic programs, reports and usage. Do not
use this logging policy with customer data.

[First run](../services/flows/languages/summary.json) ·
[Guided run](../services/flows/languages/guided-summary.json) ·
[Replays](../services/flows/languages/language-replay.json) ·
[Guided replays](../services/flows/languages/guided-replay.json) ·
[All trial records](../services/flows/languages/)

Run from `code-mode-prototypes`. The accounting check needs only Python.

```sh
d=services/flows/languages
python3 tools/check-language-pilot.py "$d/language-sql.jsonl" "$d/language-recovery.jsonl" \
    "$d/tools-sql.jsonl" "$d/tools-recovery.jsonl" | diff - "$d/summary.json"
python3 tools/check-language-pilot.py "$d/guided-sql.jsonl" "$d/guided-recovery.jsonl" | diff - "$d/guided-summary.json"
python3 -B -m unittest discover -s tools -p 'test_*.py'
```

For local execution follow the [build order](review-guide.md#build-order).
The experimental profile requires the locally installed interpreter coordinate
in the [POM](../pom.xml). The reference and paired replay checks also need the
[GraalVM worker](../providers/javascript-isolate/README.md#service-worker).

```sh
mvn -Ptyped-lisp -Dtest=LanguagePilotTest,LispReferenceTest test
CODE_MODE_CHECK_REFERENCES=1 CODE_MODE_LANGUAGE_REPLAY="$d/language-recovery.jsonl" \
    mvn -Ptyped-lisp -Dtest=LanguagePilotTest#referencePrograms,LanguageReplayTest surefire:test
CODE_MODE_LANGUAGE_REPLAY="$d/guided-recovery.jsonl" \
    mvn -Ptyped-lisp -Dtest=LanguageReplayTest surefire:test
```

The following calls spend money and require `OPENAI_API_KEY`. Use fresh output
paths. Set `CODE_MODE_LANGUAGE_GUIDE=1` only for a separate Lisp-only experiment.

```sh
for suite in sql recovery; do
    CODE_MODE_LANGUAGE_PILOT="$suite" CODE_MODE_LANGUAGE_OUTPUT="target/language-$suite.jsonl" \
        mvn -Ptyped-lisp -Dtest=LanguagePilotTest#paid surefire:test || break
done

CODE_MODE_MATRIX=language-controls CODE_MODE_PILOT_PROVIDER=openai \
    CODE_MODE_PILOT_OPENAI_MODEL=gpt-6-luna CODE_MODE_PILOT_STRUCTURED=1 \
    CODE_MODE_MATCHED_PILOT=1 CODE_MODE_PILOT_OUTPUT=target/tools-sql.jsonl \
    mvn -Dtest=FollowUpPilotTest#paid test
CODE_MODE_MATRIX=language-controls CODE_MODE_CHANGE_PILOT=1 \
    CODE_MODE_CHANGE_OUTPUT=target/tools-recovery.jsonl mvn -Dtest=ChangePilotTest#paid surefire:test
```
