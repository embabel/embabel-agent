# Venue and shipment Actions check business outcomes before returning a result

The venue Action must report an unverified entrance. The shipment Action must reconcile a booking when the carrier loses the reply. Each requires business checks beyond the result type.

Each example uses an isolated Embabel Action, one live model request and a fresh remote
container per execution. The first execution runs inside the Action. Subsequent executions
use `ServiceSandbox.run` with the original program and current service instances.
The [test harness](examples/scenarios/ScenarioProof.kt) matches the remote operations
to Spring proxy advice and host receipts, and checks that the linked source hash stays
the same within each scenario. All inputs and service responses are synthetic.

## Tripper and an unverified entrance

Find step-free venues within a walking limit, nearest first. The [generated program](flows/tripper.js)
reads the nearby venues and checks entrances only within the requested time. The
[host assessment](examples/scenarios/Tripper.kt) verifies every required lookup, including
negative answers, and derives gaps from explicit `UNKNOWN` responses.

| Same program, four runs | Execution status | What the caller can use |
|---|---|---|
| 12 minutes, V31 unverified | `PARTIAL` | V23 and V52 confirmed. V31 is listed separately. |
| V31 verified on a later run | `ACCEPTED` | V23, V31 and V52 in walking order. |
| Limit reduced to 2 minutes | `ACCEPTED` | Empty list. No entrance lookups were needed. |
| Entrance service throws | `FAILED` | No plan. The host has a failed call receipt. |

The [tests](examples/scenarios/TripperTest.kt) reject a correct-looking plan with skipped
or repeated checks, a hidden unknown and an unfamiliar provider code. The service owner
decides which gaps can be represented as ordinary data. A failed callback prevents the
assessment from publishing a partial value in this prototype. This distinction requires
an application check. The short `createObject` form alone checks structure.

[Author prompt](flows/tripper.prompt.txt) · [Four-worker trace](flows/tripper_remote-live.txt)

## Hold stock, then book a shipment

The [second program](flows/fulfillment.js) passes the stock hold ID into the carrier call.
The [host](examples/scenarios/Fulfillment.kt) grants both writes for one order and keeps
lookup and release outside the guest catalog. The carrier is an in-memory simulator.

| Carrier behavior | Code mode outcome | Host decision |
|---|---|---|
| Booking returned | `ACCEPTED` with `BOOKED` | Confirm the booking and retain the hold. |
| Explicit decline returned | `ACCEPTED` with `DECLINED` | Verify the decision and release only the matching hold. |
| Booking recorded, service throws | `FAILED` without a value | Keep the hold while lookup is unavailable. Confirm the existing booking when lookup recovers. |

The carrier failure happens inside a host callback. The renewal experiment lost
the worker after the host returned successfully. Both can leave a committed effect.
The [fulfillment tests](examples/scenarios/FulfillmentTest.kt) also try an unauthorized
order, another order's hold and a fabricated decline after catching a failed call.
The fixture demonstrates the decision to reconcile. It supplies no durable recovery
after JVM loss, distributed transaction or automatic compensation.

[Author prompt](flows/fulfillment.prompt.txt) · [Three-worker trace](flows/fulfillment_remote-live.txt)

## Application requirements

Keep the execution status, typed business decision and host evidence separate. An Action
that receives a verified decline has a reliable answer. An Action with no report may
still have work to reconcile. The order ID and status lookup belong to the host, so the
host can investigate even if JavaScript never returns.

The application still has to encode its evidence rules, which can repeat part of the
selection logic. The carrier's service-level read is optional. A [write-only label
printer](examples/aop/ShipmentRetryTest.kt) demonstrates explicit grants without any read method.
See [the qualification results](../docs/qualification.md) for the split payout and retry cases.

For local runs with the recorded drafts, leave `CODE_MODE_SCENARIO_AUTHOR` unset and run
`mvn -o -Dtest=TripperTest,FulfillmentTest,SplitPayoutTest test`. For live runs, follow the
[remote setup](remote.md#reproduce-on-another-machine).

[Calling services](README.md) · [Security and failure handling](../docs/hardening.md)
