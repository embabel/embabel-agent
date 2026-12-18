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
| [Result authorization](../alternative-g-service-catalog/examples/aop/ResultSecurityTest.kt) | Alice and Bob requested Bob's statement with the same JavaScript | Both reads ran. `@PostAuthorize` withheld Bob's result from Alice. The host sent only `{"kind":"failed"}` to her worker. Its fallback was discarded. Bob got his detail. |
| [Region grant](../alternative-g-service-catalog/examples/scenarios/QueryBeanTest.kt) | Replayed [saved SQL totals](../alternative-g-service-catalog/flows/sql-totals.js) with a west-only grant, then changed the grant to east | West returned three rows. The east request caused no additional proxy entry. Once granted, the identical east request returned C41 with 1,500 cents. |

The Spring comparisons cover direct invocation, local JavaScript in a child JVM and remote Node.js. The region comparison uses the two workers and an explicit host `.withAccess` rule. It checks the bound argument before dispatch. **It cannot force arbitrary SQL to include a region predicate.** Enforce data scope at the source for SQL, Cypher and virtual reads. The tests use synthetic data and do not establish general row or field isolation.

## Integration decisions

- [`ServiceSandbox(provider, CallbackThread.CALLER)`](../alternative-g-service-catalog/main/api/ServiceSandbox.kt) runs callbacks on the waiting application thread. [`SpringServiceSandbox`](../alternative-g-service-catalog/main/spring/TransactionalServiceSandbox.kt) selects this mode. Plain `ServiceSandbox(provider)` uses the provider thread. In both tested workers that thread lacked the caller's authentication, so even an authorized read failed.
- A Spring access exception inside the proxy produces a generic `FAILED` receipt and outcome. The test observes the exception on the host. A pre-dispatch host refusal produces a `DENIED` receipt. The SQL program lets the error escape, so its outcome is `FAILED`. [A program that catches a host refusal](../alternative-g-service-catalog/examples/remote/ServicePolicyParityTest.kt) and offers a replacement result gets `REJECTED`. Inspect both the receipt and the outcome.
- Use pre-authorization for effects. A post-check can withhold data after the body runs. In the [revoked write case](../alternative-g-service-catalog/examples/remote/ServicePolicyParityTest.kt), the effect remained and `writeMayHaveRun` was true. A failed outcome alone cannot establish rollback.

## Remote verification record

All 29 focused tests passed with zero skips on JDK 21 and a Linux x64 Node 26.11.1 worker host. One author request produced this renewal program, reused in 16 fresh containers.

```javascript
function main(input) {
  return securedPricing.applyDiscount(input.customerId);
}
```

| Caller-thread callback | Proxy trace | Discount rows in cents | Write receipt |
| --- | --- | --- | --- |
| Apply authority | aspect-in → body → insert → commit → aspect-out | `[1000]` | `RELEASED` |
| View authority only | aspect-in → aspect-error with `AuthorizationDeniedException` | `[]` | `FAILED` |

The refused call still recorded `writeMayHaveRun=true` because dispatch reached the proxy. The method trace and independent database read establish what happened here. Never infer a safe retry from a generic failure.

## Reproduce

Follow the [build instructions](../README.md#build-and-run). From `code-mode-prototypes`, run the following with JDK 21.

```sh
mvn -Dtest=ArgumentSecurityTest,ResultSecurityTest,QueryBeanTest,ProxyParityTest,ServiceEnvironmentTest,ServiceOptInTest,ServicePolicyParityTest,ReadOnlyHostTest test
```

The default run skips the remote cases. For the [remote setup](../alternative-g-service-catalog/README.md#reproduce-on-another-machine), set `G_SANDBOX_SSH` and configure the worker image. Set `G_AOP_AUTHOR` to the author executable to have the model draft the renewal program once for 16 remote executions. The argument and result tests use supplied JavaScript and the region test replays a saved model draft. The [qualification check](../tools/check-qualification.py) expects the full suite, including these three test classes.

During verification, some initial remote attempts missed the five-second deadline. They supplied no evidence of denial. The repeat used a shared SSH connection with fresh containers and unchanged deadlines.
