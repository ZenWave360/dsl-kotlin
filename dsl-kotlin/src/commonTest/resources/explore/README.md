# Acceptance fixtures of the flow explorer

Copies of real flows and ZDLs for `ArcadiaAcceptanceTest` and `PistaAbertaAcceptanceTest`
(spec:dsl-kotlin/flow-explorer#fx-ac1 to fx-ac6). Nothing here is read from outside the repository at test time.

## arcadia/report-rev

The files the formal-verification report read (spec:dsl-kotlin/flow-explorer#fx-t3).

| File | Source | Edits |
|---|---|---|
| `place-order-flow.zfl` | arcadia-editions-architecture `business-flows/place-order-flow.zfl` at 915d073 | none; it parses with today's grammar, but has no `view` and no states in its `end` |
| `place-order-flow.explorable.zfl` | the file above | a `view PlaceOrderView by Order.orderId { Order, StockReservation[].orderId, Payment.orderId, Fulfillment.orderId }` after `flow PlaceOrderFlow {`; the three `end` outcomes carry the states the report's invariants I2 to I4 ask for (`completed`: Order CONFIRMED, StockReservation CONFIRMED, Payment CAPTURED; `stockGone`: all `none`; `orderCancelled`: Order CANCELLED, StockReservation RELEASED, Payment none/DECLINED/FAILED/RETRY_EXHAUSTED/VOIDED, Fulfillment none/FAILED). The legacy `@time("10 minutes after OrderCreated and not ...")` start is kept as it was (FX-G12) |
| `{catalog-inventory,fulfillment-shipping,notifications-consumer,orders-checkout,payments-processing}-domain-model.zdl` | arcadia-editions-modulith-api at the parent of 3758ff3 | none |
| `payments-processing-domain-model.3758ff3.zdl` | the same file at 3758ff3 | none. Used for the variant "report revision with D4 repaired" (authorizePayment `to: [AUTHORIZED, DECLINED, FAILED]`) |
| `*.repaired.zdl`, `place-order-flow.repaired.zfl` | the report's `repair.py` (`apply_repair`, `apply_repair2`) written as ZFL and ZDL text over the files above | R1: `cancelFulfillment` (`SCHEDULED` to new `CANCELLED`) on `PaymentCaptureFailed`; R2: `expireReservation` (from `RESERVED`) for `ReservationExpired`, which `releaseStock` no longer lists; R3: `OrderConfirmationRejected` triggers `voidPayment`; R4: `confirmStockReservation` answers `ReservationNotHeld` and `confirmOrder` handles it with `on ... emits OrderConfirmationRejected`. The prototype's `rejected:` annotation on `confirmOrder` has no ZDL syntax (FX-G2) and is not written; R4 covers the same case. The `end` of `orderCancelled` also allows Fulfillment CANCELLED |

The prototype is `ivangsa.com/src/content/articles/2026-11-12-...-findings-wild-files/` (`04_explore.py`, `repair.py`).

## arcadia/today

`place-order-flow.zfl` (CRLF as in the repository) and `place-order-flow.experimental.zfl` from arcadia-editions-architecture
`business-flows/` (the experimental one was untracked on 2026-11-27), and the five ZDLs of arcadia-editions-modulith-api at
`2acc3a5`. No edits. The `@zdl` paths in the flows point to other folders; the tests map each system to its ZDL by name.

`payments-processing-domain-model.outcomes.zdl` is `payments-processing-domain-model.zdl` above with `@success`/`@failure` on its five
commands, written from their javadoc: each `to` with its event, and the "no-op, no event" states as rejections
(spec:dsl-kotlin/command-outcomes#co-r4). `orders-checkout-domain-model.outcomes.zdl` does the same for `confirmOrder` (a rejected
confirmation leaves the Order CREATED and emits OrderConfirmationRejected) and `cancelOrder`. The same edits are on
arcadia-editions-modulith-api `feature/command-outcomes`.

## arcadia/noop

The flow migrated to `noop` and `call … returns` (spec:dsl-kotlin/flow-explorer#fx-ac7), for `ArcadiaNoopAcceptanceTest`:
`place-order-flow.experimental.zfl` of arcadia-editions-architecture at aa20178, and the five ZDLs of
arcadia-editions-modulith-api at 37fa3aa (`feature/command-outcomes`). No edits.

## pista-aberta

The six flows of `pista-aberta/architecture/business-flows/*.zfl` and the six ZDLs of `architecture/models/` at 62bbc04. No edits.
`book-slot-flow.zfl` has one semantic error of its own (line 46); the explorer runs on what resolved.

## answers

A command that returns a union, `Reserved | Unavailable`, for `ZflCallAnswersTest` and `ZflCallAnswersLintTest` (spec:dsl-kotlin/zfl-language#zfl-x8):
called by its qualified name (`qualified.zfl`), declared in the flow (`declared.zfl`), and with an `on` it cannot answer (`typo.zfl`).
