# Arcadia Editions

Stakeholders · 2026-12-24

| Source | Tag | Commit |
| --- | --- | --- |
| `arcadia-editions-architecture` | `website-docs/2026-12` | `28b8c6d` |
| `arcadia-editions-modulith-api` | `website-docs/2026-12` | `e9ed953` |

## Contents

- [Use cases](#use-cases)
- [Glossary](#glossary)
- [Place order flow](#place-order-flow)
- [Lifecycles](#lifecycles)

## Use cases

### Place an order

- **Actor:** Customer
- **Goal:** get a piece of a limited edition before it sells out, and pay only if the order goes ahead
- **Outcomes:**
  - the order is confirmed, paid and scheduled for shipping, and the customer is told
  - the edition is sold out: no order is created and nothing is charged
  - the order is cancelled, because the payment, the shipping or the time to pay failed: nothing is charged
  - the order ends in one of these ways, but the message to the customer cannot be delivered
- **Model:** [Place order flow](#place-order-flow)
- **Source:** [`arcadia-editions-architecture/use-cases/place-an-order.md`](arcadia-editions-architecture/use-cases/place-an-order.md)

### Put a product on sale

- **Actor:** Catalog manager
- **Goal:** let customers buy a limited edition from its launch date
- **Outcomes:**
  - the product is published, and is on sale from its launch date
  - it is refused, because the product is already published or is retired
- **Model:** [`publishProduct`](arcadia-editions-modulith-api/catalog-products-domain-model.zdl#L90), in Product Catalog
- **Source:** [`arcadia-editions-architecture/use-cases/put-a-product-on-sale.md`](arcadia-editions-architecture/use-cases/put-a-product-on-sale.md)

## Glossary

| Term | Context | Description |
| --- | --- | --- |
| `Fulfillment` | Fulfillment Shipping |  |
| `Notification` | Notifications Consumer |  |
| `Order` | Orders Checkout |  |
| `Payment` | Payments Processing |  |
| `Product` | Product Catalog |  |
| `StockReservation` | Catalog Inventory |  |

## Place order flow

Covers the full lifecycle of a customer order during a limited edition drop,
from the moment the customer submits their intent through payment capture and
shipping confirmation — or cancellation if any step fails.

Stock reservation happens before payment. In a scarcity-driven drop, inventory
is the binding constraint. We hold the item first and charge second.

Payment runs in two phases. Authorization at checkout places a hold on the
customer's funds without moving money. Capture happens later, as soon as
fulfillment is scheduled (FulfillmentScheduled); the warehouse may mark the
order ready to ship only after capture. If fulfillment fails after
authorization but before capture, the hold is voided — no charge ever appears
on the customer's statement.

Transient payment errors are retried a bounded number of times. A hard
decline from the processor is not retried — it goes straight to cancellation.

Reservation expiry is owned by the Scheduler. If payment has not started ten
minutes after the order was created, the stock is returned to the pool. Once
payment has started, payment owns the end: at most 3 attempts of at most
30 seconds each, with 5 and 15 seconds of backoff between them.

Redelivery: every policy is a no-op, with no event, when the aggregate is
already in a target state of that command.

Source: [`arcadia-editions-architecture/business-flows/place-order-flow.zfl:70`](arcadia-editions-architecture/business-flows/place-order-flow.zfl#L70).

### Happy path

1. **Customer**: `startOrderCheckout`. The customer submits their intent to purchase. This is the command that opens the flow. Stock is reserved first. The Order is persisted only when the stock is reserved (OrderCreated); otherwise the customer gets 409 (StockUnavailable) and no order record is created.
2. `reserveStock`. Stock is reserved immediately on receipt of the customer's request. In a limited edition drop, inventory sells out in seconds. Holding the item now, before payment, is what guarantees the customer gets what they came for. If stock is gone, we tell the customer immediately and stop here.
3. `authorizePayment`. We place an authorization hold on the customer's payment method. Funds are reserved at the processor but not yet transferred to us. A decline means the processor rejected the card outright and we will not retry — the customer needs to act. A failure means a technical error on our side or the processor's, which we will retry a bounded number of times.
4. `confirmOrder`. Authorization succeeded. We update the order status so the rest of the system knows this order is payment-backed and ready for fulfillment. An authorization that arrives for a cancelled order, or after the timer released the stock, is rejected: OrderConfirmationRejected asks payments to void it.
5. `confirmStockReservation`. Stock Reservation is confirmed. NOT_HELD when some line is no longer RESERVED. StockReservationConfirmed is published on purpose; no step of this flow consumes it.
6. `scheduleFulfillment`. The confirmed order is handed to the fulfillment team for picking, packing, and dispatch scheduling. If fulfillment cannot be arranged — warehouse issue, carrier problem, item damage — we void the payment authorization rather than capturing it.
7. `capturePayment`. Money moves here, not at checkout. We capture the authorization hold once fulfillment is scheduled, before the order is ready to ship. If capture fails, we void the authorization; the cancellation that follows also cancels the fulfillment.
8. `sendOrderConfirmation`. Payment has been captured and the order is on its way. Only now do we send the customer their order confirmation. Sending it earlier — at authorization — would risk confirming an order we later have to cancel.
9. `recordPaymentCaptured`. Capture succeeded: the warehouse may now mark the order ready to ship. markReadyToShip is refused until this is recorded.

Ends with `completed`.

### Ends

| End | Event | State |
| --- | --- | --- |
| `completed` | `OrderConfirmationSent` | Order: CONFIRMED, Payment: CAPTURED |
| `stockGone` | `StockUnavailableNotificationSent` | no Order, no Payment |
| `orderCancelled` | `OrderCancelledNotificationSent` | Order: CANCELLED, Payment: none, DECLINED, FAILED, RETRY_EXHAUSTED, VOIDED or VOID_FAILED, StockReservation: RELEASED |
| `notificationFailed` | `NotificationDeliveryFailed` |  |

notificationFailed hides the business outcome: NotificationDeliveryFailed.type
says which one (ORDER_CONFIRMATION, STOCK_UNAVAILABLE, ORDER_CANCELLED).

### Rules

- `stockBeforePayment`: Stock is reserved before any payment is attempted: inventory is the binding constraint of a drop
- `authorizeThenCapture`: Funds are held at checkout and captured only once fulfillment is scheduled
- `voidNotRefund`: If the order fails after authorization and before capture, the hold is voided: no charge ever appears on the statement
- `reservationExpiry`: Stock reserved for an order with no payment started after 10 minutes goes back to the pool and the order is cancelled
- `paymentOwnsEnd`: Once payment has started, payment decides the end: at most 3 attempts of 30 seconds, 5 and 15 seconds apart
- `singleOutcome`: Every order ends in exactly one outcome: completed, stockGone, orderCancelled or notificationFailed
- `customerToldOnce`: The customer is told the outcome of the order exactly once, and the confirmation only after capture
- `cancelOnce`: An order is cancelled at most once, however many paths lead to the release of its stock
- `idempotentSteps`: Every step is a no-op, with no event, when its aggregate is already in a target state of that command

Always true:

- `neverChargedAndCancelled`: An order is never both CANCELLED and with a CAPTURED Payment
- `confirmedHoldsStock`: A CONFIRMED Order has every StockReservation line CONFIRMED
- `cancelledReleasesStock`: A CANCELLED Order has every StockReservation line RELEASED and no READY_TO_SHIP Fulfillment
- `noShipWithoutCapture`: A Fulfillment is READY_TO_SHIP only if the Payment is CAPTURED
- `noCaptureWithoutFulfillment`: A Payment is CAPTURED only if the Order is CONFIRMED and has a Fulfillment
- `noOrderWithoutStock`: When stock is unavailable there is neither an Order nor a Payment
- `amountsMatch`: Payment.amount and currency equal Order.totalAmount and currency
- `contentsMatch`: Fulfillment.items and shippingAddress equal those of the Order

## Lifecycles

### `Order`

In Orders Checkout. Source: [`arcadia-editions-modulith-api/orders-checkout-domain-model.zdl:27`](arcadia-editions-modulith-api/orders-checkout-domain-model.zdl#L27).

```mermaid
---
config:
  theme: default
  themeVariables:
    lineColor: "#888888"
    edgeLabelBackground: "#ffffff"
    transitionColor: "#888888"
    transitionLabelColor: "#111111"
---
stateDiagram-v2
    [*] --> CREATED : startOrderCheckout
    CREATED --> CONFIRMED : confirmOrder
    CREATED --> CANCELLED : cancelOrder
    CONFIRMED --> CANCELLED : cancelOrder
    CANCELLED --> [*]
```

### `StockReservation`

In Catalog Inventory. Source: [`arcadia-editions-modulith-api/catalog-inventory-domain-model.zdl:25`](arcadia-editions-modulith-api/catalog-inventory-domain-model.zdl#L25).

```mermaid
---
config:
  theme: default
  themeVariables:
    lineColor: "#888888"
    edgeLabelBackground: "#ffffff"
    transitionColor: "#888888"
    transitionLabelColor: "#111111"
---
stateDiagram-v2
    [*] --> RESERVED : reserveStock
    RESERVED --> RELEASED : releaseStock, expireReservation
    CONFIRMED --> RELEASED : releaseStock
    RESERVED --> CONFIRMED : confirmStockReservation
    RELEASED --> [*]
```

### `Payment`

In Payments Processing. Source: [`arcadia-editions-modulith-api/payments-processing-domain-model.zdl:26`](arcadia-editions-modulith-api/payments-processing-domain-model.zdl#L26).

```mermaid
---
config:
  theme: default
  themeVariables:
    lineColor: "#888888"
    edgeLabelBackground: "#ffffff"
    transitionColor: "#888888"
    transitionLabelColor: "#111111"
---
stateDiagram-v2
    [*] --> AUTHORIZATION_REQUESTED
    AUTHORIZATION_REQUESTED --> AUTHORIZED : authorizePayment, reauthorizePayment
    AUTHORIZATION_REQUESTED --> DECLINED : authorizePayment, reauthorizePayment
    AUTHORIZATION_REQUESTED --> FAILED : authorizePayment, reauthorizePayment
    FAILED --> FAILED : retryPayment
    FAILED --> RETRY_EXHAUSTED : retryPayment
    AUTHORIZED --> CAPTURED : capturePayment
    AUTHORIZED --> CAPTURE_FAILED : capturePayment
    AUTHORIZED --> VOIDED : voidPayment
    AUTHORIZED --> VOID_FAILED : voidPayment
    CAPTURE_FAILED --> VOIDED : voidPayment
    CAPTURE_FAILED --> VOID_FAILED : voidPayment
    DECLINED --> [*]
    RETRY_EXHAUSTED --> [*]
    CAPTURED --> [*]
    VOIDED --> [*]
    VOID_FAILED --> [*]
```

### `Fulfillment`

In Fulfillment Shipping. Source: [`arcadia-editions-modulith-api/fulfillment-shipping-domain-model.zdl:26`](arcadia-editions-modulith-api/fulfillment-shipping-domain-model.zdl#L26).

```mermaid
---
config:
  theme: default
  themeVariables:
    lineColor: "#888888"
    edgeLabelBackground: "#ffffff"
    transitionColor: "#888888"
    transitionLabelColor: "#111111"
---
stateDiagram-v2
    [*] --> SCHEDULED : scheduleFulfillment
    [*] --> FAILED : scheduleFulfillment
    SCHEDULED --> READY_TO_SHIP : markReadyToShip
    SCHEDULED --> CANCELLED : cancelFulfillment
    READY_TO_SHIP --> CANCELLED : cancelFulfillment
    FAILED --> [*]
    CANCELLED --> [*]
```

### `Notification`

In Notifications Consumer. Source: [`arcadia-editions-modulith-api/notifications-consumer-domain-model.zdl:26`](arcadia-editions-modulith-api/notifications-consumer-domain-model.zdl#L26).

```mermaid
---
config:
  theme: default
  themeVariables:
    lineColor: "#888888"
    edgeLabelBackground: "#ffffff"
    transitionColor: "#888888"
    transitionLabelColor: "#111111"
---
stateDiagram-v2
    [*] --> PENDING
    [*] --> SENT : sendOrderConfirmation, sendStockUnavailableNotification, sendOrderCancelledNotification
    [*] --> FAILED : sendOrderConfirmation, sendStockUnavailableNotification, sendOrderCancelledNotification
    SENT --> [*]
    FAILED --> [*]
    PENDING --> [*]
```

### `Product`

In Product Catalog. Source: [`arcadia-editions-modulith-api/catalog-products-domain-model.zdl:21`](arcadia-editions-modulith-api/catalog-products-domain-model.zdl#L21).

```mermaid
---
config:
  theme: default
  themeVariables:
    lineColor: "#888888"
    edgeLabelBackground: "#ffffff"
    transitionColor: "#888888"
    transitionLabelColor: "#111111"
---
stateDiagram-v2
    [*] --> DRAFT : createProduct
    DRAFT --> DRAFT : updateProduct
    PUBLISHED --> DRAFT : updateProduct
    DRAFT --> PUBLISHED : publishProduct
    DRAFT --> RETIRED : retireProduct
    PUBLISHED --> RETIRED : retireProduct
    RETIRED --> [*]
```
