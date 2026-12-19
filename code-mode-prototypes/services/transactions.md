# Discounts, rollback and retries

What if we lose the reply just after the discount is applied? We tried two ways of handling it. The first lets the service commit and looks up the result on retry. The second keeps both writes in one host transaction until the program finishes.

## Apply a discount and recover a lost reply

The [pricing service](examples/live/DiscountActionTest.kt) fixes the amount and checks the
customer's eligibility again. The guest supplies only the customer ID.

```kotlin
@CodeModeWrite("Apply the fixed renewal discount to one eligible customer and return the receipt", maxCalls = 2)
fun applyDiscount(customerId: String): DiscountReceipt {
    require(eligible(orders.completed(customerId))) { "Ineligible renewal" }
    return discounts.apply(customerId, amountCents = 1_000)
}
```

The [explicit adapter example](examples/writes/RenewalWriteTest.kt) chooses when to make this method visible. On the native path the provider factory owns `allowWrite`. An Action cannot add grants to that catalog.
The example Action runs once with `ActionRetryPolicy.FIRE_ONCE` and retains the whole outcome.

```kotlin
val outcome = ServicePrograms.using(context, sandbox)
    .withServices(customers, orders, pricing)
    .allowWrite("pricingService.applyDiscount", approval::allows)
    .run(request.content, AppliedDiscounts::class.java, approval::confirm)
```

The [model prompt](flows/apply-discounts.prompt.txt) labels the write and lists its argument,
receipt shape and two-call limit. The [generated JavaScript](flows/apply-discounts.js)
chooses when to call it. The host checks the arguments against a trusted approval for C41
and C73 before invoking the Spring proxy and again before releasing its reply. An assessment
is required for writes. It compares the returned report with successful proxy calls and
stored receipts. A rejected report or withheld reply can still follow a committed effect.

### One draft, two remote workers, three calls to the write method

The [recorded run](flows/write_remote-retry.txt) used synthetic customers and a temporary
file-backed H2 database. After C41 committed, the test withheld the reply and instructed
the first remote Node process to exit with code 86. EOF ended the attempt as
`INDETERMINATE` with no report. A `RELEASED` host receipt means the callback port allowed
the reply. Only the service's database established which discounts had committed.

| Customer | Opening balance | After loss | After explicit retry |
|---|---:|---:|---:|
| C41 | $100 | $90 | $90, original receipt |
| C25 | $100 | $100 | $100, ineligible |
| C73 | $100 | $100 | $90, new receipt |

The test rebuilt the Spring context, reopened the store and checked the committed state.
It then made a fresh authorization decision and ran the retained program on a different
worker using `ServiceSandbox.run`. There was one model request in total. This is a rerun
from the beginning with current data. There is no automatic retry or rollback of the batch.

The [store](examples/writes/DiscountStore.kt) uses a database per tenant, renewal period
and campaign in this fixture. The customer ID completes the business key. One host JDBC
transaction locks the renewal, checks the receipt and commits the balance and receipt
together. A matching duplicate returns the same receipt. A different amount for the key
fails. [Tests](examples/writes/DiscountStoreTest.kt) also race four deliveries and inject
a failure between the two database changes.

Call budgets reset per attempt. The service must enforce any cross-attempt limit. Use a
stable business key that survives a new worker, a changed program and a reordered list.
For an external effect, the destination needs its own duplicate handling or an authoritative
way to check completion. If the effect remains unknown and repeating it could cause harm,
stop for reconciliation. An annotation alone cannot make a write safe to retry.

## One transaction for a generated program

For the [native Action](README.md#two-services-in-one-transaction), configure
`SpringServiceSandbox` and call `transactional()`. The provider grants the writes.
The Action selects the services and checks their results. Spring suspends an existing
transaction while the model writes the program, then runs it in a new or joined transaction.

You can also supply the program yourself. The lower-level
[TransactionalServiceSandbox](main/spring/TransactionalServiceSandbox.kt) wraps `run`.
The examples below assume there is no active transaction when you call
`ServicePrograms.write`. That method has no transaction manager to suspend one.

```kotlin
val sandbox = TransactionalServiceSandbox(provider, transactionManager)
val program = ServicePrograms(context).write(environment, task)
val outcome = sandbox.run(environment, program, Renewal("C41"))
```

```java
var sandbox = new TransactionalServiceSandbox(provider, transactionManager);
var program = new ServicePrograms(context).write(environment, task);
var outcome = sandbox.run(environment, program, new Renewal("C41"));
```

Here `environment` contains the selected proxies, argument-specific write grants and
a host assessment. `run` uses a Spring `TransactionTemplate` and forces caller-thread
dispatch. The transaction covers worker startup, service calls, result validation
and assessment. Each participating service uses the same transaction manager.
A `REFUSED` result before launch leaves the caller's rollback status alone. Once
execution starts, only `ACCEPTED` with a committable transaction can return a value.
An unsuccessful execution marks the transaction rollback-only. This includes a
lost worker that returns `INDETERMINATE`. Partial results become `REJECTED` with their gaps and receipts
preserved. An assessment exception produces a failed outcome with receipts. A
completion exception after an observed attempt returns `INDETERMINATE` with receipts.
The owner of an outer transaction remains responsible for its later commit.

With no ambient transaction the template completes before returning. With an existing
transaction, Spring's default `REQUIRED` joins it. Its owner controls final commit,
and a rejected program marks that shared transaction rollback-only. Keep the authoring
Action outside an enclosing transaction to avoid holding a connection during generation.

### Remote rollback evidence

An Embabel Action generated [one program](flows/transactions.js) from the
[service catalog and task](flows/transactions.prompt.txt). A transaction listener
observed zero begins during generation. [The test](examples/aop/TransactionalRenewalTest.kt)
reused the same source in nine fresh Docker containers. Each case began with empty
discount and ledger tables. A separate JDBC connection counted committed rows.

| After execution | Program status | Discount rows | Ledger rows |
|---|---|---:|---:|
| Both service calls and assessment succeed | ACCEPTED | 1 | 1 |
| Second service throws after its insert | FAILED | 0 | 0 |
| Same exception with per-service transactions | FAILED | 1 | 0 |
| Docker kills the worker after the first write | INDETERMINATE | 0 | 0 |
| Same kill with per-service transactions | INDETERMINATE | 1 | 0 |
| Docker kills the worker after both writes | INDETERMINATE | 0 | 0 |
| Host rejects the result | REJECTED | 0 | 0 |
| Host finds a partial result | REJECTED | 0 | 0 |
| Worker deadline expires during the first service call | TIMED_OUT | 0 | 0 |

The first service saw its own $10 insert while the independent connection saw no
committed rows. The ledger then read that discount and inserted its own row before
the injected exception. The test compared Spring's bound JDBC resource by reference.
The successful case also used that resource in the assessment.

For each abrupt exit the host issued Docker `SIGKILL` against the new test container's
full ID from its local cidfile, after the service returned and before sending its reply.
It checked the Docker command, EOF and exit 137. The guest received no crash request.
The host retained its call receipts. `RELEASED` records the decision to answer, and
`INDETERMINATE` describes loss of the worker. The database independently established
the rollback.

The guarantee covers synchronous work enlisted in this transaction. An independent
transaction, external API, separate datastore or already-committed effect can survive.
This experiment did not kill the host or database during commit. There is no automatic
retry. A blocked method can still outlast the guest deadline and hold database locks.

[Remote trace](flows/transactions_remote-live.txt) · [Local trace](flows/transactions_local.txt) ·
[Action API controls](examples/aop/TransactionPolicyTest.kt) ·
[Docker fault injection](examples/remote/RemoteProvider.kt)

### Reproduce the rollback test

Run `mvn -o -Dtest=TransactionalRenewalTest,TransactionPolicyTest test` in the module
with cached dependencies. The local test uses a scripted draft. Configure the
[remote Docker settings](remote.md#reproduce-on-another-machine) to include the remote test.
This explicitly kills three containers created by the test. Set `CODE_MODE_TX_AUTHOR` to the
absolute path of a trusted author executable to request fresh JavaScript. Otherwise
the remote test also uses the scripted draft. Inspect `target/live-transactions/`
and `target/flows/transactions_remote-live.txt` to verify a live request.

[Calling services](README.md) · [Security and failure handling](../docs/hardening.md)
