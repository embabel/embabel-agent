# Which user can call a Spring bean from code mode?

An approved method can still reject the current caller. In the renewal test a model wrote one JavaScript program. With `renewal:apply`, the caller applied a 1,000-cent discount. With only `renewal:view`, the same program reached the Spring proxy, Spring refused the call before the method body, and the database contained zero discount rows. The worker ran on a separate Linux host. The proxy, authentication and database stayed in the application.

## Where the decision happens

The host registers the **managed Spring proxy**, enables method security with `@EnableMethodSecurity` and establishes the authenticated caller. The application can expose a method to the model and still restrict which argument values a caller may supply.

```kotlin
@CodeModeRead("Read the statement belonging to the authenticated owner", maxCalls = 1)
@PreAuthorize("hasAuthority('statement:read') and #p0 == authentication.name")
fun read(owner: String): String = "statement:$owner"
```

Here `#p0` is the first argument supplied by the program. Spring reads `authentication.name` from the host security context. Neither the method description nor a caller name supplied by JavaScript establishes identity.

| Test | What changed | What the host observed |
| --- | --- | --- |
| [Renewal write](../alternative-g-service-catalog/examples/aop/ProxyParityTest.kt) · [service](../alternative-g-service-catalog/examples/aop/SecuredPricing.kt) | Changed the caller and authority with the same approved operation and customer | Authorized write committed in the success case. The caller with view permission alone never entered the body. |
| [Argument authorization](../alternative-g-service-catalog/examples/aop/ArgumentSecurityTest.kt) | Alex read Alex, lost the authority, then requested Sam with the authority restored. Sam also requested Sam. | Only matching owners with the required authority reached the body. A missing authentication also failed. A caught error and a valid fallback string yielded no accepted value. |
| [Result authorization](../alternative-g-service-catalog/examples/aop/ResultSecurityTest.kt) | Alice and Bob requested Bob's statement with the same JavaScript | Both reads ran. `@PostAuthorize` withheld Bob's result from Alice. The host sent only `{"kind":"denied"}` to her worker. Its fallback was discarded. Bob got his detail. |
| [Region grant](../alternative-g-service-catalog/examples/scenarios/QueryBeanTest.kt) | Replayed [saved SQL totals](../alternative-g-service-catalog/flows/sql-totals.js) with a west-only grant, then changed the grant to east | West returned three rows. The east request caused no additional proxy entry. Once granted, the identical east request returned C41 with 1,500 cents. |

The Spring comparisons cover direct invocation, local JavaScript in a child JVM and remote Node.js. The region comparison uses the two workers and an explicit host `.withAccess` rule. It checks the bound argument before dispatch. **It cannot force arbitrary SQL to include a region predicate.** Enforce data scope at the source for SQL, Cypher and virtual reads. The tests use synthetic data and do not establish general row or field isolation.

## Wiring and dispatch

Use the managed bean as the receiver. For a native Action, register a `ProgrammingEnvironment` bean as the application's `CodeModeProvider`. The sandbox provider selects where to run the program. Switching workers leaves the Action unchanged. The following wiring uses the [personal statement fixture](../alternative-g-service-catalog/examples/aop/ArgumentSecurityTest.kt) and assumes an application-configured worker.

```kotlin
@Configuration(proxyBeanMethods = false)
@EnableMethodSecurity(proxyTargetClass = true)
@Import(CodeModeMethodSecurity::class)
class MethodSecurityConfig {
    @Bean
    fun environment(provider: SandboxProvider, statements: PersonalStatements) =
        ProgrammingEnvironment(ServiceSandbox(provider)) {
            ServiceCatalog.of(statements)
        }
}
```

An Action declaring `@CodeModeScope("personalStatements.read")` can use `context.codeMode()` without repeating the selection. Scope controls which methods appear. Spring still decides whether the authenticated caller may read the requested owner's data.

[ServiceSandbox](../alternative-g-service-catalog/main/api/ServiceSandbox.kt) uses the waiting caller for every selected receiver, including plain objects. Narrowing a mixed catalog or changing its language cannot change that default. `ServiceSandbox(provider, CallbackThread.PROVIDER)` explicitly dispatches on the provider thread. See the [dispatch controls](../alternative-g-service-catalog/examples/ServiceCatalogTest.kt).

[SpringServiceSandbox](../alternative-g-service-catalog/main/spring/TransactionalServiceSandbox.kt) always uses caller dispatch and supplies the transaction manager for `.transactional()`. Standalone `Sandbox` keeps its provider-thread default. On the tested provider threads the caller's authentication was missing. On the waiting thread the proxy saw the original security context, JDBC resources and MDC. No token went to the worker. Use this mode with synchronous, blocking-capable callers and narrowly scoped grants.

## When did the denial happen?

The [write test](../alternative-g-service-catalog/examples/aop/WriteAuthorizationTest.kt) runs one supplied JavaScript program on the local child JVM and six distinct remote Node.js workers. It catches any bridge exception and returns the expected amount. The test checks the host receipt, actual method entry, successful insert and a separate H2 query after the sandbox returns. Each case starts with an empty table.

| Decision on the bound discount write | Method body | Insert | Rows remaining | `denialPhase` | `writeMayHaveRun` |
| --- | --- | --- | ---: | --- | --- |
| View only, refused by `@PreAuthorize` | No | No | 0 | `BEFORE_INVOCATION` | false |
| Apply and view allowed | Yes | Yes | 1 | null | true |
| Apply allowed, result refused by `@PostAuthorize` | Yes | Yes | **1** | `AFTER_INVOCATION` | true |
| Same result refusal, outer code-mode transaction | Yes | Yes | **0** | `AFTER_INVOCATION` | true |
| Body throws `AccessDeniedException` after insert | Yes | Yes | 0 | `UNKNOWN` | true |
| Nested bean refuses its own pre-check after insert | Yes | Yes | 0 | `UNKNOWN` | true |

The allowed case returned `ACCEPTED` and 1,000 cents. Every other case returned `AUTHORIZATION_DENIED` with no value. In this configuration the service's own transaction committed before Spring's post-check. The outer code-mode transaction rolled back the enlisted insert on denial. In the last two cases the service transaction rolled back on an exception. A nested method's pre-check cannot establish that the outer method never ran.

**Use pre-authorization for writes.** A post-check can withhold the return value after an effect. Neither the phase nor the possible-write flag proves commit. Reconcile prior effects before retrying. External effects and independent transactions can survive an outer rollback.

## Host contract

The [host callback contract](../alternative-f-typed-sandbox/main/api/ProgramContract.kt) defines `Reply.AuthorizationDenied(phase)` for trusted host bindings. The framework's [receipt and status types](../../embabel-agent-api/src/main/kotlin/com/embabel/agent/api/codemode/CodeModeOutcome.kt) are shared with the sandbox. A receipt retains `Disposition.DENIED` and a nullable `denialPhase`. A null phase means no authorization decision was reported. Invalid arguments and exhausted call budgets remain distinct. An explicit refusal from `.withAccess` or `.allowWrite` has known timing before invocation or after return.

```kotlin
if (outcome.status == Status.AUTHORIZATION_DENIED) {
    val denied = outcome.receipts.last { it.denialPhase != null }
    // Inspect denied.operation and denied.denialPhase for this call.
    // Use outcome.writeMayHaveRun across the whole attempt.
}
```

```java
if (outcome.getStatus() == Status.AUTHORIZATION_DENIED) {
    boolean reconcile = outcome.getWriteMayHaveRun();
    var denied = outcome.getReceipts().stream()
            .filter(receipt -> receipt.getDenialPhase() != null)
            .findFirst().orElseThrow();
}
```

The [host](../alternative-f-typed-sandbox/main/api/Sandbox.kt) preserves the decision whether JavaScript catches the error or lets it escape. The worker receives only `{"kind":"denied"}`. It cannot declare a phase. [Transport checks](../alternative-f-typed-sandbox/examples/worker/ProviderFailureTest.kt) verify that worker loss, cancellation and deadlines retain their own statuses and keep the receipts. A second call refused before entry never clears a possible write on the first call.

[CodeModeMethodSecurity](../alternative-g-service-catalog/main/spring/CodeModeMethodSecurity.kt) observes the same proxy invocation and synchronous [Spring Security decision](https://docs.spring.io/spring-security/reference/servlet/authorization/method-security.html). It correlates the invocation and the authorization result by identity. A matching method invocation supplies before evidence. A matching invocation result supplies after evidence. An observed denial also suppresses a Spring handler's replacement value. The fallback publisher delivers events privately to the observer. An application's existing publisher takes precedence.

The observer covers the standard `@PreAuthorize` and `@PostAuthorize` interceptors. A method secured only with `@Secured`, JSR-250 or an earlier custom advisor may produce `UNKNOWN`. A before decision describes the bound method body. Other advice or a denial handler can have its own effects.

The import adds timing evidence. Spring enforces method security independently. [Without the observer or a forwarded event](../alternative-g-service-catalog/examples/aop/MethodSecurityIntegrationTest.kt), a thrown access denial still yields `AUTHORIZATION_DENIED` with `UNKNOWN` timing. Missing authentication and unmatched or ambiguous decisions also retain uncertainty. If the application both suppresses the event and converts the exception to a normal return, the host has no denial signal. Do not rely on timing inference in that configuration. Ordinary application exceptions remain `FAILED`.

## Verification record

This record covers the original service sandbox checks before native Action registration. On JDK 21 with Spring Security 7.1.1, the focused run passed 68 tests with no skips. Local Rhino and a separate Linux x64 host running Node.js 26.11.1 exercised the same host application. A fresh model request wrote the renewal program once for 16 remote executions. The separate six-case write comparison used fixed JavaScript so that only the caller's authority, transaction boundary or host behavior changed. An additional Java invoice check passed with Spring Security removed from the runtime classpath.

## Reproduce

Follow the [build instructions](../README.md#build-and-run). From `code-mode-prototypes`, run the following with JDK 21.

```sh
mvn -Dtest=MethodSecurityIntegrationTest,WriteAuthorizationTest,ArgumentSecurityTest,ResultSecurityTest,ProxyParityTest,QueryBeanTest,ServicePolicyParityTest,RemoteProviderTest,ServiceEnvironmentTest,ServiceOptInTest,ServiceCatalogTest,ServiceEvidenceTest,ReadOnlyHostTest,ProviderFailureTest,ServiceDisconnectTest test
```

The [remote setup](../alternative-g-service-catalog/README.md#reproduce-on-another-machine) requires `G_SANDBOX_SSH` and a configured worker image. Set `G_AOP_AUTHOR` to the author executable to draft one renewal program at runtime for 16 remote containers. Without it the comparison uses supplied source. The argument, result and write timing matrices use supplied JavaScript. The region test replays a saved model draft. The full [qualification check](../tools/check-qualification.py) requires the paired tests and checks skips separately.
