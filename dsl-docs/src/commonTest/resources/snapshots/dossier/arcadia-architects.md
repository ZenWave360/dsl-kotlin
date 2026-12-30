# Arcadia Editions

Architects · 2026-12-24

| Source | Tag | Commit |
| --- | --- | --- |
| `arcadia-editions-architecture` | `website-docs/2026-12` | `28b8c6d` |
| `arcadia-editions-modulith-api` | `website-docs/2026-12` | `e9ed953` |

## Contents

- [Use cases](#use-cases)
- [Place order flow](#place-order-flow)
- [Blueprints](#blueprints)
  - [Orders Checkout](#orders-checkout)
  - [Catalog Inventory](#catalog-inventory)
  - [Payments Processing](#payments-processing)
  - [Fulfillment Shipping](#fulfillment-shipping)
  - [Notifications Consumer](#notifications-consumer)
  - [Product Catalog](#product-catalog)
- [Glossary](#glossary)

## Use cases

### Place an order

- **Actor:** Customer
- **Goal:** get a piece of a limited edition before it sells out, and pay only if the order goes ahead
- **Outcomes:**
  - the order is confirmed, paid and scheduled for shipping, and the customer is told
  - the edition is sold out: no order is created and nothing is charged
  - the order is cancelled, because the payment, the shipping or the time to pay failed: nothing is charged
  - the order ends in one of these ways, but the message to the customer cannot be delivered
- **Model:** [Place order flow](#place-order-flow). Contexts: [Orders Checkout](#orders-checkout), [Catalog Inventory](#catalog-inventory), [Payments Processing](#payments-processing), [Fulfillment Shipping](#fulfillment-shipping), [Notifications Consumer](#notifications-consumer)
- **Source:** [`arcadia-editions-architecture/use-cases/place-an-order.md`](arcadia-editions-architecture/use-cases/place-an-order.md)

### Put a product on sale

- **Actor:** Catalog manager
- **Goal:** let customers buy a limited edition from its launch date
- **Outcomes:**
  - the product is published, and is on sale from its launch date
  - it is refused, because the product is already published or is retired
- **Model:** [`publishProduct`](#publishproduct), in [Product Catalog](#product-catalog)
- **Source:** [`arcadia-editions-architecture/use-cases/put-a-product-on-sale.md`](arcadia-editions-architecture/use-cases/put-a-product-on-sale.md)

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

Starts with `StartOrderCheckout` and ends with the outcome `completed`.

```mermaid
sequenceDiagram
    %% PlaceOrderFlow: from StartOrderCheckout → StockReservedResult → authorizePayment → authorized → StockReservationConfirmed → confirmed → FulfillmentScheduled → PaymentCaptured → sendOrderConfirmation → sent to completed
    actor Customer
    participant OrdersCheckoutService as OrdersCheckoutService
    participant InventoryService as InventoryService
    participant PaymentsProcessingService as PaymentsProcessingService
    participant FulfillmentShippingService as FulfillmentShippingService
    participant NotificationsConsumerService as NotificationsConsumerService
    Customer->>OrdersCheckoutService: startOrderCheckout
    OrdersCheckoutService->>InventoryService: reserveStock
    InventoryService-->>OrdersCheckoutService: StockReservedResult
    OrdersCheckoutService-->>PaymentsProcessingService: OrderCreated
    PaymentsProcessingService->>PaymentsProcessingService: authorizePayment
    PaymentsProcessingService-->>OrdersCheckoutService: PaymentAuthorized
    OrdersCheckoutService->>OrdersCheckoutService: confirmOrder
    OrdersCheckoutService->>InventoryService: confirmStockReservation
    InventoryService-->>OrdersCheckoutService: StockReservationConfirmed
    OrdersCheckoutService-->>FulfillmentShippingService: OrderConfirmed
    FulfillmentShippingService->>FulfillmentShippingService: scheduleFulfillment
    FulfillmentShippingService-->>PaymentsProcessingService: FulfillmentScheduled
    PaymentsProcessingService->>PaymentsProcessingService: capturePayment
    PaymentsProcessingService-->>NotificationsConsumerService: PaymentCaptured
    NotificationsConsumerService->>NotificationsConsumerService: sendOrderConfirmation
    NotificationsConsumerService-->>NotificationsConsumerService: OrderConfirmationSent
    Note over NotificationsConsumerService: end completed
```

### Alternative paths

| Starts at | Path | End |
| --- | --- | --- |
| [`startOrderCheckout`](#startordercheckout) | `StockUnavailable` → `sendStockUnavailableNotification` | `stockGone` |
| [`authorizePayment`](#authorizepayment) | `PaymentDeclined` → `releaseStock` → `StockReleased` → `cancelOrder` → `OrderCancelled` → `sendOrderCancelledNotification` | `orderCancelled` |
| [`authorizePayment`](#authorizepayment) | `PaymentFailed` → `retryPayment` → `PaymentRetried` → `reauthorizePayment` → `PaymentAuthorized` | back to `confirmOrder` |
| [`confirmOrder`](#confirmorder) | `OrderConfirmationRejected` → `voidPayment` → `PaymentVoided` → `releaseStock` → `StockReleased` → `cancelOrder` → `OrderCancelled` → `sendOrderCancelledNotification` | `orderCancelled` |
| [`scheduleFulfillment`](#schedulefulfillment) | `FulfillmentFailed` → `voidPayment` → `PaymentVoided` → `releaseStock` → `StockReleased` → `cancelOrder` → `OrderCancelled` → `sendOrderCancelledNotification` | `orderCancelled` |
| [`capturePayment`](#capturepayment) | `PaymentCaptureFailed` → `voidPayment` → `PaymentVoided` → `releaseStock` → `StockReleased` → `cancelOrder` → `OrderCancelled` → `sendOrderCancelledNotification` | `orderCancelled` |
| [`sendOrderConfirmation`](#sendorderconfirmation) | `NotificationDeliveryFailed` | `notificationFailed` |
| [`retryPayment`](#retrypayment) | `PaymentRetryExhausted` → `releaseStock` → `StockReleased` → `cancelOrder` → `OrderCancelled` → `sendOrderCancelledNotification` | `orderCancelled` |
| [`reauthorizePayment`](#reauthorizepayment) | `PaymentDeclined` → `releaseStock` → `StockReleased` → `cancelOrder` → `OrderCancelled` → `sendOrderCancelledNotification` | `orderCancelled` |
| [`reauthorizePayment`](#reauthorizepayment) | `PaymentFailed` → `retryPayment` → `PaymentRetried` | back to `reauthorizePayment` |
| [`sendStockUnavailableNotification`](#sendstockunavailablenotification) | `NotificationDeliveryFailed` | `notificationFailed` |
| [`voidPayment`](#voidpayment) | `PaymentVoidFailed` → `releaseStock` → `StockReleased` → `cancelOrder` → `OrderCancelled` → `sendOrderCancelledNotification` | `orderCancelled` |
| [`expireReservation`](#expirereservation), 10 minutes after `OrderCreated` | `StockReleased` → `cancelOrder` → `OrderCancelled` → `sendOrderCancelledNotification` | `orderCancelled` |
| [`sendOrderCancelledNotification`](#sendordercancellednotification) | `NotificationDeliveryFailed` | `notificationFailed` |

### Ends

| End | Event | State |
| --- | --- | --- |
| `completed` | `OrderConfirmationSent` | Order: CONFIRMED, Payment: CAPTURED |
| `stockGone` | `StockUnavailableNotificationSent` | no Order, no Payment |
| `orderCancelled` | `OrderCancelledNotificationSent` | Order: CANCELLED, Payment: none, DECLINED, FAILED, RETRY_EXHAUSTED, VOIDED or VOID_FAILED, StockReservation: RELEASED |
| `notificationFailed` | `NotificationDeliveryFailed` |  |

notificationFailed hides the business outcome: NotificationDeliveryFailed.type
says which one (ORDER_CONFIRMATION, STOCK_UNAVAILABLE, ORDER_CANCELLED).

### Systems

| System | Commands in this flow | Blueprint |
| --- | --- | --- |
| `OrdersCheckout` | [`startOrderCheckout`](#startordercheckout), [`confirmOrder`](#confirmorder), [`cancelOrder`](#cancelorder) | [Orders Checkout](#orders-checkout) |
| `CatalogInventory` | [`reserveStock`](#reservestock), [`confirmStockReservation`](#confirmstockreservation), [`releaseStock`](#releasestock), [`expireReservation`](#expirereservation) | [Catalog Inventory](#catalog-inventory) |
| `PaymentsProcessing` | [`authorizePayment`](#authorizepayment), [`capturePayment`](#capturepayment), [`retryPayment`](#retrypayment), [`reauthorizePayment`](#reauthorizepayment), [`voidPayment`](#voidpayment), [`getPaymentStatus`](#getpaymentstatus) | [Payments Processing](#payments-processing) |
| `FulfillmentShipping` | [`scheduleFulfillment`](#schedulefulfillment), [`recordPaymentCaptured`](#recordpaymentcaptured), [`cancelFulfillment`](#cancelfulfillment) | [Fulfillment Shipping](#fulfillment-shipping) |
| `NotificationsConsumer` | [`sendOrderConfirmation`](#sendorderconfirmation), [`sendStockUnavailableNotification`](#sendstockunavailablenotification), [`sendOrderCancelledNotification`](#sendordercancellednotification) | [Notifications Consumer](#notifications-consumer) |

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

## Blueprints

### Orders Checkout

Used by [Place an order](#place-an-order). Source: [`arcadia-editions-modulith-api/orders-checkout-domain-model.zdl`](arcadia-editions-modulith-api/orders-checkout-domain-model.zdl).

Left out: `getOrder`.

#### APIs

| Operation | Command |
| --- | --- |
| `POST /orders/start-checkout` | [`startOrderCheckout`](#startordercheckout) |

#### Aggregate `Order`

Source: [`arcadia-editions-modulith-api/orders-checkout-domain-model.zdl:27`](arcadia-editions-modulith-api/orders-checkout-domain-model.zdl#L27).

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
classDiagram
    class Order {
        <<aggregate>>
        String orderId
        OrderStatus status
        String customerId
        String customerEmail
        String paymentMethodId
        @json OrderItem[] items
        @json ShippingAddress shippingAddress
        BigDecimal totalAmount
        String currency
        Instant createdAt
        Instant confirmedAt
        Instant cancelledAt
        String cancellationReason
    }
    class OrderItem {
        <<embedded>>
        String sku
        Integer quantity
        BigDecimal unitPrice
    }
    class ShippingAddress {
        <<embedded>>
        String name
        String line1
        String line2
        String city
        String region
        String postalCode
        String country
    }
    class OrderStatus {
        <<enumeration>>
        CREATED = 1
        CONFIRMED = 2
        CANCELLED = 3
    }
    Order --> OrderStatus : status
    Order *-- "*" OrderItem : items
    Order *-- ShippingAddress : shippingAddress
    style Order fill:#fbd3ee,stroke:#333333,color:#111111
    style OrderItem fill:#ffffff,stroke:#333333,color:#111111
    style ShippingAddress fill:#ffffff,stroke:#333333,color:#111111
    style OrderStatus fill:#f2f2f2,stroke:#333333,color:#111111
```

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

<details>
<summary>Fields of Order (13)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` | yes |  |
| `status` | `OrderStatus` | yes |  |
| `customerId` | `String` | yes | Customer snapshot taken at checkout (there is no customers bounded context yet). |
| `customerEmail` | `String` | yes |  |
| `paymentMethodId` | `String` | yes |  |
| `items` | `OrderItem[]` | yes |  |
| `shippingAddress` | `ShippingAddress` | yes |  |
| `totalAmount` | `BigDecimal` | yes |  |
| `currency` | `String` | yes |  |
| `createdAt` | `Instant` |  |  |
| `confirmedAt` | `Instant` |  |  |
| `cancelledAt` | `Instant` |  |  |
| `cancellationReason` | `String` |  |  |

`OrderItem`

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `sku` | `String` | yes |  |
| `quantity` | `Integer` | yes |  |
| `unitPrice` | `BigDecimal` | yes |  |

`ShippingAddress`

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `name` | `String` | yes |  |
| `line1` | `String` | yes |  |
| `line2` | `String` |  |  |
| `city` | `String` | yes |  |
| `region` | `String` |  |  |
| `postalCode` | `String` | yes |  |
| `country` | `String` | yes |  |

`OrderStatus`

| Value |
| --- |
| `CREATED` |
| `CONFIRMED` |
| `CANCELLED` |

</details>

#### Commands

##### `startOrderCheckout`

Persists the Order only on OrderCreated; StockUnavailable answers 409 and persists nothing (P-03 A).

- Triggered by: `POST /orders/start-checkout`
- Calls: [`InventoryService.reserveStock`](#reservestock), in [Catalog Inventory](#catalog-inventory)
- Emits: [`OrderCreated`](#ordercreated) or [`StockUnavailable`](#stockunavailable)
- Output: [`Order`](#aggregate-order)
- Source: [`arcadia-editions-modulith-api/orders-checkout-domain-model.zdl:111`](arcadia-editions-modulith-api/orders-checkout-domain-model.zdl#L111)

<details>
<summary>Diagram of startOrderCheckout</summary>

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
classDiagram
    direction LR
    class input["StartOrderCheckoutInput"]
    class input {
        <<input>>
        customerId String
        customerEmail String
        paymentMethodId String
        currency String
        items OrderItemInput#91;#93;
        shippingAddress ShippingAddressInput
    }
    class service["OrdersCheckoutService"]
    class service {
        <<service>>
        @post#40;"/start-checkout"#41;
        @transition#40;to: CREATED#41;
        startOrderCheckout(StartOrderCheckoutInput) Order
    }
    class called_0["InventoryService"]
    class called_0 {
        <<inventory>>
        reserveStock(ReserveStockInput) ReserveStockResult
    }
    class output["Order"]
    class output {
        <<output>>
        orderId String
        status OrderStatus
        customerId String
        customerEmail String
        paymentMethodId String
        items OrderItem#91;#93;
        shippingAddress ShippingAddress
        totalAmount BigDecimal
        currency String
        createdAt Instant
        confirmedAt Instant
        cancelledAt Instant
        cancellationReason String
    }
    class event_0["OrderCreated"]
    class event_0 {
        <<event>>
        orderId String
        version Integer
        customerId String
        customerEmail String
        paymentMethodId String
        amount BigDecimal
        currency String
    }
    class event_1["StockUnavailable"]
    class event_1 {
        <<event>>
        orderId String
        customerId String
        customerEmail String
        unavailableItems StockUnavailableItem#91;#93;
    }
    class type_4["OrderItemInput"]
    class type_4 {
        <<embedded>>
        sku String
        quantity Integer
        unitPrice BigDecimal
    }
    class type_5["ShippingAddressInput"]
    class type_5 {
        <<embedded>>
        name String
        line1 String
        line2 String
        city String
        region String
        postalCode String
        country String
    }
    class type_6["OrderStatus"]
    class type_6 {
        <<enumeration>>
        CREATED
        CONFIRMED
        CANCELLED
    }
    class type_7["OrderItem"]
    class type_7 {
        <<embedded>>
        sku String
        quantity Integer
        unitPrice BigDecimal
    }
    class type_8["ShippingAddress"]
    class type_8 {
        <<embedded>>
        name String
        line1 String
        line2 String
        city String
        region String
        postalCode String
        country String
    }
    class type_9["StockUnavailableItem"]
    class type_9 {
        <<embedded>>
        sku String
        requestedQuantity Integer
        availableQuantity Integer
    }
    input --> service
    service ..> called_0 : 1. calls
    service --> output : returns
    service --> event_0 : publishes
    service --> event_1 : publishes
    type_4 "*" <-- input : items
    type_5 <-- input : shippingAddress
    output --> type_6 : status
    output --> "*" type_7 : items
    output --> type_8 : shippingAddress
    event_1 --> "*" type_9 : unavailableItems
    style input fill:#dcfce7,stroke:#15803d,color:#111111
    style service fill:#dbeafe,stroke:#1d4ed8,color:#111111
    style called_0 fill:#f3f4f6,stroke:#888888,color:#111111
    style output fill:#ffffff,stroke:#333333,color:#111111
    style event_0 fill:#ffedd5,stroke:#c2410c,color:#111111
    style event_1 fill:#ffedd5,stroke:#c2410c,color:#111111
    style type_4 fill:#ffffff,stroke:#333333,color:#111111
    style type_5 fill:#ffffff,stroke:#333333,color:#111111
    style type_6 fill:#f2f2f2,stroke:#333333,color:#111111
    style type_7 fill:#ffffff,stroke:#333333,color:#111111
    style type_8 fill:#ffffff,stroke:#333333,color:#111111
    style type_9 fill:#ffffff,stroke:#333333,color:#111111
```

</details>

<details>
<summary>Input StartOrderCheckoutInput (6)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `customerId` | `String` | yes |  |
| `customerEmail` | `String` | yes |  |
| `paymentMethodId` | `String` | yes |  |
| `currency` | `String` | yes |  |
| `items` | `OrderItemInput[]` | yes |  |
| `shippingAddress` | `ShippingAddressInput` | yes |  |

`OrderItemInput`

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `sku` | `String` | yes |  |
| `quantity` | `Integer` | yes |  |
| `unitPrice` | `BigDecimal` | yes |  |

`ShippingAddressInput`

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `name` | `String` | yes |  |
| `line1` | `String` | yes |  |
| `line2` | `String` |  |  |
| `city` | `String` | yes |  |
| `region` | `String` |  |  |
| `postalCode` | `String` | yes |  |
| `country` | `String` | yes |  |

</details>

##### `confirmOrder`

No-op on CONFIRMED (redelivery). On CANCELLED, or when the stock is no longer
held (NOT_HELD), the Order is not confirmed and OrderConfirmationRejected asks payments to void.

- Triggered by: event [`PaymentAuthorized`](#paymentauthorized), in [Payments Processing](#payments-processing)
- Calls: [`InventoryService.confirmStockReservation`](#confirmstockreservation), in [Catalog Inventory](#catalog-inventory)
- Emits: [`OrderConfirmed`](#orderconfirmed) or [`OrderConfirmationRejected`](#orderconfirmationrejected)
- Output: [`Order`](#aggregate-order)
- Source: [`arcadia-editions-modulith-api/orders-checkout-domain-model.zdl:120`](arcadia-editions-modulith-api/orders-checkout-domain-model.zdl#L120)

<details>
<summary>Diagram of confirmOrder</summary>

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
classDiagram
    direction LR
    class input["ConfirmOrderInput"]
    class input {
        <<input>>
        orderId String
    }
    class service["OrdersCheckoutService"]
    class service {
        <<service>>
        @listener#40;zdl: PaymentsProcessingZdl, event: PaymentAuthorized#41;
        @transition#40;from: CREATED, to: CONFIRMED#41;
        confirmOrder(ConfirmOrderInput) Order
    }
    class called_0["InventoryService"]
    class called_0 {
        <<inventory>>
        confirmStockReservation(ConfirmStockReservationInput) ConfirmStockReservationResult
    }
    class output["Order"]
    class output {
        <<output>>
        orderId String
        status OrderStatus
        customerId String
        customerEmail String
        paymentMethodId String
        items OrderItem#91;#93;
        shippingAddress ShippingAddress
        totalAmount BigDecimal
        currency String
        createdAt Instant
        confirmedAt Instant
        cancelledAt Instant
        cancellationReason String
    }
    class event_0["OrderConfirmed"]
    class event_0 {
        <<event>>
        orderId String
        version Integer
        customerId String
        confirmedAt Instant
        items OrderConfirmedItem#91;#93;
        shippingAddress OrderConfirmedShippingAddress
    }
    class event_1["OrderConfirmationRejected"]
    class event_1 {
        <<event>>
        orderId String
        customerId String
        reason String
        rejectedAt Instant
    }
    class type_4["OrderStatus"]
    class type_4 {
        <<enumeration>>
        CREATED
        CONFIRMED
        CANCELLED
    }
    class type_5["OrderItem"]
    class type_5 {
        <<embedded>>
        sku String
        quantity Integer
        unitPrice BigDecimal
    }
    class type_6["ShippingAddress"]
    class type_6 {
        <<embedded>>
        name String
        line1 String
        line2 String
        city String
        region String
        postalCode String
        country String
    }
    class type_7["OrderConfirmedItem"]
    class type_7 {
        <<embedded>>
        sku String
        quantity Integer
    }
    class type_8["OrderConfirmedShippingAddress"]
    class type_8 {
        <<embedded>>
        name String
        line1 String
        line2 String
        city String
        region String
        postalCode String
        country String
    }
    input --> service
    service ..> called_0 : 1. calls
    service --> output : returns
    service --> event_0 : publishes
    service --> event_1 : publishes
    output --> type_4 : status
    output --> "*" type_5 : items
    output --> type_6 : shippingAddress
    event_0 --> "*" type_7 : items
    event_0 --> type_8 : shippingAddress
    style input fill:#dcfce7,stroke:#15803d,color:#111111
    style service fill:#dbeafe,stroke:#1d4ed8,color:#111111
    style called_0 fill:#f3f4f6,stroke:#888888,color:#111111
    style output fill:#ffffff,stroke:#333333,color:#111111
    style event_0 fill:#ffedd5,stroke:#c2410c,color:#111111
    style event_1 fill:#ffedd5,stroke:#c2410c,color:#111111
    style type_4 fill:#f2f2f2,stroke:#333333,color:#111111
    style type_5 fill:#ffffff,stroke:#333333,color:#111111
    style type_6 fill:#ffffff,stroke:#333333,color:#111111
    style type_7 fill:#ffffff,stroke:#333333,color:#111111
    style type_8 fill:#ffffff,stroke:#333333,color:#111111
```

</details>

<details>
<summary>Input ConfirmOrderInput (1)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` | yes |  |

</details>

##### `cancelOrder`

No-op, no event, on CANCELLED (redelivered StockReleased).

- Triggered by: event [`StockReleased`](#stockreleased), in [Catalog Inventory](#catalog-inventory)
- Emits: [`OrderCancelled`](#ordercancelled)
- Output: [`Order`](#aggregate-order)
- Source: [`arcadia-editions-modulith-api/orders-checkout-domain-model.zdl:125`](arcadia-editions-modulith-api/orders-checkout-domain-model.zdl#L125)

<details>
<summary>Diagram of cancelOrder</summary>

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
classDiagram
    direction LR
    class input["CancelOrderInput"]
    class input {
        <<input>>
        orderId String
        reason String
    }
    class service["OrdersCheckoutService"]
    class service {
        <<service>>
        @listener#40;zdl: CatalogInventoryZdl, event: StockReleased#41;
        @transition#40;from: #91;CREATED, CONFIRMED#93;, to: CANCELLED#41;
        cancelOrder(CancelOrderInput) Order
    }
    class output["Order"]
    class output {
        <<output>>
        orderId String
        status OrderStatus
        customerId String
        customerEmail String
        paymentMethodId String
        items OrderItem#91;#93;
        shippingAddress ShippingAddress
        totalAmount BigDecimal
        currency String
        createdAt Instant
        confirmedAt Instant
        cancelledAt Instant
        cancellationReason String
    }
    class event_0["OrderCancelled"]
    class event_0 {
        <<event>>
        orderId String
        version Integer
        customerId String
        customerEmail String
        reason String
        cancelledAt Instant
    }
    class type_3["OrderStatus"]
    class type_3 {
        <<enumeration>>
        CREATED
        CONFIRMED
        CANCELLED
    }
    class type_4["OrderItem"]
    class type_4 {
        <<embedded>>
        sku String
        quantity Integer
        unitPrice BigDecimal
    }
    class type_5["ShippingAddress"]
    class type_5 {
        <<embedded>>
        name String
        line1 String
        line2 String
        city String
        region String
        postalCode String
        country String
    }
    input --> service
    service --> output : returns
    service --> event_0 : publishes
    output --> type_3 : status
    output --> "*" type_4 : items
    output --> type_5 : shippingAddress
    style input fill:#dcfce7,stroke:#15803d,color:#111111
    style service fill:#dbeafe,stroke:#1d4ed8,color:#111111
    style output fill:#ffffff,stroke:#333333,color:#111111
    style event_0 fill:#ffedd5,stroke:#c2410c,color:#111111
    style type_3 fill:#f2f2f2,stroke:#333333,color:#111111
    style type_4 fill:#ffffff,stroke:#333333,color:#111111
    style type_5 fill:#ffffff,stroke:#333333,color:#111111
```

</details>

<details>
<summary>Input CancelOrderInput (2)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` | yes |  |
| `reason` | `String` | yes | From StockReleased.reason (StockReleaseReason name). |

</details>

#### Events

##### `OrderCreated`

- Emitted by: [`startOrderCheckout`](#startordercheckout)
- Source: [`arcadia-editions-modulith-api/orders-checkout-domain-model.zdl:141`](arcadia-editions-modulith-api/orders-checkout-domain-model.zdl#L141)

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
classDiagram
    class OrderCreated {
        <<event>>
        String orderId
        Integer version
        String customerId
        String customerEmail
        String paymentMethodId
        BigDecimal amount
        String currency
    }
    style OrderCreated fill:#ffe0bf,stroke:#333333,color:#111111
```

<details>
<summary>Fields of OrderCreated (7)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` |  |  |
| `version` | `Integer` |  |  |
| `customerId` | `String` |  |  |
| `customerEmail` | `String` |  |  |
| `paymentMethodId` | `String` |  |  |
| `amount` | `BigDecimal` |  | Order total (Order.totalAmount), named to match AuthorizePaymentInput. |
| `currency` | `String` |  |  |

</details>

##### `StockUnavailable`

- Emitted by: [`startOrderCheckout`](#startordercheckout)
- Source: [`arcadia-editions-modulith-api/orders-checkout-domain-model.zdl:153`](arcadia-editions-modulith-api/orders-checkout-domain-model.zdl#L153)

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
classDiagram
    class StockUnavailable {
        <<event>>
        String orderId
        String customerId
        String customerEmail
        StockUnavailableItem[] unavailableItems
    }
    class StockUnavailableItem {
        <<embedded>>
        String sku
        Integer requestedQuantity
        Integer availableQuantity
    }
    StockUnavailable *-- "*" StockUnavailableItem : unavailableItems
    style StockUnavailable fill:#ffe0bf,stroke:#333333,color:#111111
    style StockUnavailableItem fill:#ffffff,stroke:#333333,color:#111111
```

<details>
<summary>Fields of StockUnavailable (4)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` |  |  |
| `customerId` | `String` |  |  |
| `customerEmail` | `String` |  |  |
| `unavailableItems` | `StockUnavailableItem[]` |  |  |

`StockUnavailableItem`

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `sku` | `String` |  |  |
| `requestedQuantity` | `Integer` |  |  |
| `availableQuantity` | `Integer` |  |  |

</details>

##### `OrderConfirmed`

- Emitted by: [`confirmOrder`](#confirmorder)
- Source: [`arcadia-editions-modulith-api/orders-checkout-domain-model.zdl:165`](arcadia-editions-modulith-api/orders-checkout-domain-model.zdl#L165)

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
classDiagram
    class OrderConfirmed {
        <<event>>
        String orderId
        Integer version
        String customerId
        Instant confirmedAt
        OrderConfirmedItem[] items
        OrderConfirmedShippingAddress shippingAddress
    }
    class OrderConfirmedItem {
        <<embedded>>
        String sku
        Integer quantity
    }
    class OrderConfirmedShippingAddress {
        <<embedded>>
        String name
        String line1
        String line2
        String city
        String region
        String postalCode
        String country
    }
    OrderConfirmed *-- "*" OrderConfirmedItem : items
    OrderConfirmed *-- OrderConfirmedShippingAddress : shippingAddress
    style OrderConfirmed fill:#ffe0bf,stroke:#333333,color:#111111
    style OrderConfirmedItem fill:#ffffff,stroke:#333333,color:#111111
    style OrderConfirmedShippingAddress fill:#ffffff,stroke:#333333,color:#111111
```

<details>
<summary>Fields of OrderConfirmed (6)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` |  |  |
| `version` | `Integer` |  |  |
| `customerId` | `String` |  |  |
| `confirmedAt` | `Instant` |  |  |
| `items` | `OrderConfirmedItem[]` |  |  |
| `shippingAddress` | `OrderConfirmedShippingAddress` |  |  |

`OrderConfirmedItem`

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `sku` | `String` |  |  |
| `quantity` | `Integer` |  |  |

`OrderConfirmedShippingAddress`

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `name` | `String` |  |  |
| `line1` | `String` |  |  |
| `line2` | `String` |  |  |
| `city` | `String` |  |  |
| `region` | `String` |  |  |
| `postalCode` | `String` |  |  |
| `country` | `String` |  |  |

</details>

##### `OrderConfirmationRejected`

The authorization arrived for an order that is cancelled or whose stock is no longer held; payments voids it.

- Emitted by: [`confirmOrder`](#confirmorder)
- Source: [`arcadia-editions-modulith-api/orders-checkout-domain-model.zdl:198`](arcadia-editions-modulith-api/orders-checkout-domain-model.zdl#L198)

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
classDiagram
    class OrderConfirmationRejected {
        <<event>>
        String orderId
        String customerId
        String reason
        Instant rejectedAt
    }
    style OrderConfirmationRejected fill:#ffe0bf,stroke:#333333,color:#111111
```

<details>
<summary>Fields of OrderConfirmationRejected (4)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` |  |  |
| `customerId` | `String` |  |  |
| `reason` | `String` |  | ORDER_CANCELLED or STOCK_NOT_HELD |
| `rejectedAt` | `Instant` |  |  |

</details>

##### `OrderCancelled`

- Emitted by: [`cancelOrder`](#cancelorder)
- Source: [`arcadia-editions-modulith-api/orders-checkout-domain-model.zdl:186`](arcadia-editions-modulith-api/orders-checkout-domain-model.zdl#L186)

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
classDiagram
    class OrderCancelled {
        <<event>>
        String orderId
        Integer version
        String customerId
        String customerEmail
        String reason
        Instant cancelledAt
    }
    style OrderCancelled fill:#ffe0bf,stroke:#333333,color:#111111
```

<details>
<summary>Fields of OrderCancelled (6)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` |  |  |
| `version` | `Integer` |  |  |
| `customerId` | `String` |  |  |
| `customerEmail` | `String` |  |  |
| `reason` | `String` |  | Order.cancellationReason |
| `cancelledAt` | `Instant` |  |  |

</details>

#### Rules

- `orderTotal`: totalAmount equals the sum of quantity * unitPrice over all items, in the order's currency
- `checkoutSnapshotFixed`: customerId, customerEmail, paymentMethodId, items, shippingAddress, totalAmount and currency are fixed at checkout and never change
- `orderOnlyWithReservedStock`: An Order exists only if its stock was reserved: StockUnavailable persists nothing
- `cancelledIsFinal`: CANCELLED is terminal: no command takes an Order out of it
- `cancelledNeverConfirmed`: A CANCELLED Order is never confirmed: a late authorization is answered with OrderConfirmationRejected
- `confirmationData`: confirmedAt is set exactly when the Order reaches CONFIRMED and is never cleared
- `cancellationData`: cancelledAt and cancellationReason are set if and only if the Order is CANCELLED
- `singleCancellation`: An Order is cancelled at most once: a redelivered cancellation is a no-op with no event
- `reserveBeforePersist`: startOrderCheckout reserves stock (InventoryService.reserveStock) before persisting the Order; all lines are reserved or none
- `confirmOnlyWithHeldStock`: An Order is confirmed only if InventoryService.confirmStockReservation answers CONFIRMED: every line is still RESERVED
- `rejectedConfirmationVoids`: A confirmation refused because the Order is CANCELLED or its stock is NOT_HELD emits OrderConfirmationRejected, so payments voids the authorization
- `cancellationOwner`: OrdersCheckout is the only owner of OrderCancelled: it cancels only in reaction to StockReleased
- `cancellationReasonFromRelease`: cancellationReason is the StockReleaseReason carried by StockReleased
- `orderCreatedCarriesAmount`: OrderCreated.amount and currency are Order.totalAmount and currency: they are the amount payments authorizes

### Catalog Inventory

Used by [Place an order](#place-an-order). Source: [`arcadia-editions-modulith-api/catalog-inventory-domain-model.zdl`](arcadia-editions-modulith-api/catalog-inventory-domain-model.zdl).

Left out: `createInventoryPosition`, `receiveStock`, `adjustStock`, `InventoryPosition`, `StockReceived`, `StockAdjusted`, 5 rules.

#### Aggregate `StockReservation`

Source: [`arcadia-editions-modulith-api/catalog-inventory-domain-model.zdl:25`](arcadia-editions-modulith-api/catalog-inventory-domain-model.zdl#L25).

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
classDiagram
    class StockReservation {
        <<aggregate>>
        String reservationId
        String orderId
        String sku
        Integer quantity
        ReservationStatus status
        Instant reservedAt
        Instant expiresAt
        Instant confirmedAt
        Instant releasedAt
        StockReleaseReason releaseReason
    }
    class ReservationStatus {
        <<enumeration>>
        RESERVED = 1
        RELEASED = 2
        CONFIRMED = 3
    }
    class StockReleaseReason {
        <<enumeration>>
        PAYMENT_DECLINED = 1
        PAYMENT_RETRY_EXHAUSTED = 2
        PAYMENT_VOIDED = 3
        PAYMENT_VOID_FAILED = 4
        RESERVATION_EXPIRED = 5
    }
    StockReservation --> ReservationStatus : status
    StockReservation --> StockReleaseReason : releaseReason
    style StockReservation fill:#fbd3ee,stroke:#333333,color:#111111
    style ReservationStatus fill:#f2f2f2,stroke:#333333,color:#111111
    style StockReleaseReason fill:#f2f2f2,stroke:#333333,color:#111111
```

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

<details>
<summary>Fields of StockReservation (10)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `reservationId` | `String` | yes |  |
| `orderId` | `String` | yes | One reservation per order line: an order has as many reservations as items. |
| `sku` | `String` | yes |  |
| `quantity` | `Integer` | yes |  |
| `status` | `ReservationStatus` | yes |  |
| `reservedAt` | `Instant` | yes |  |
| `expiresAt` | `Instant` | yes |  |
| `confirmedAt` | `Instant` |  |  |
| `releasedAt` | `Instant` |  |  |
| `releaseReason` | `StockReleaseReason` |  |  |

`ReservationStatus`

| Value |
| --- |
| `RESERVED` |
| `RELEASED` |
| `CONFIRMED` |

`StockReleaseReason`

| Value |
| --- |
| `PAYMENT_DECLINED` |
| `PAYMENT_RETRY_EXHAUSTED` |
| `PAYMENT_VOIDED` |
| `PAYMENT_VOID_FAILED` |
| `RESERVATION_EXPIRED` |

</details>

#### Commands

##### `reserveStock`

- Source: [`arcadia-editions-modulith-api/catalog-inventory-domain-model.zdl:152`](arcadia-editions-modulith-api/catalog-inventory-domain-model.zdl#L152)

<details>
<summary>Diagram of reserveStock</summary>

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
classDiagram
    direction LR
    class input["ReserveStockInput"]
    class input {
        <<input>>
        orderId String
        items ReserveStockItemInput#91;#93;
    }
    class service["InventoryService"]
    class service {
        <<service>>
        @transition#40;to: RESERVED#41;
        reserveStock(ReserveStockInput) ReserveStockResult
    }
    class output["ReserveStockResult"]
    class output {
        <<output>>
        outcome ReserveStockOutcome
        reserved StockReservedResult
        unavailable StockUnavailableResult
    }
    class type_2["ReserveStockItemInput"]
    class type_2 {
        <<embedded>>
        sku String
        quantity Integer
    }
    class type_3["ReserveStockOutcome"]
    class type_3 {
        <<enumeration>>
        RESERVED
        UNAVAILABLE
    }
    class type_4["StockReservedResult"]
    class type_4 {
        <<output>>
        orderId String
        expiresAt Instant
        reservations StockReservedLine#91;#93;
    }
    class type_5["StockUnavailableResult"]
    class type_5 {
        <<output>>
        orderId String
        unavailableItems StockUnavailableLine#91;#93;
    }
    class type_6["StockReservedLine"]
    class type_6 {
        <<embedded>>
        reservationId String
        sku String
        quantity Integer
        reservedAt Instant
    }
    class type_7["StockUnavailableLine"]
    class type_7 {
        <<embedded>>
        sku String
        requestedQuantity Integer
        availableQuantity Integer
    }
    input --> service
    service --> output : returns
    type_2 "*" <-- input : items
    output --> type_3 : outcome
    output --> type_4 : reserved
    output --> type_5 : unavailable
    type_4 --> "*" type_6 : reservations
    type_5 --> "*" type_7 : unavailableItems
    style input fill:#dcfce7,stroke:#15803d,color:#111111
    style service fill:#dbeafe,stroke:#1d4ed8,color:#111111
    style output fill:#ffffff,stroke:#333333,color:#111111
    style type_2 fill:#ffffff,stroke:#333333,color:#111111
    style type_3 fill:#f2f2f2,stroke:#333333,color:#111111
    style type_4 fill:#ffffff,stroke:#333333,color:#111111
    style type_5 fill:#ffffff,stroke:#333333,color:#111111
    style type_6 fill:#ffffff,stroke:#333333,color:#111111
    style type_7 fill:#ffffff,stroke:#333333,color:#111111
```

</details>

<details>
<summary>Input ReserveStockInput (2)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` | yes |  |
| `items` | `ReserveStockItemInput[]` | yes |  |

`ReserveStockItemInput`

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `sku` | `String` | yes |  |
| `quantity` | `Integer` | yes |  |

</details>

<details>
<summary>Output ReserveStockResult (3)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `outcome` | `ReserveStockOutcome` | yes |  |
| `reserved` | `StockReservedResult` |  |  |
| `unavailable` | `StockUnavailableResult` |  |  |

`ReserveStockOutcome`

| Value |
| --- |
| `RESERVED` |
| `UNAVAILABLE` |

`StockReservedResult`

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` |  |  |
| `expiresAt` | `Instant` |  |  |
| `reservations` | `StockReservedLine[]` |  |  |

`StockReservedLine`

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `reservationId` | `String` |  |  |
| `sku` | `String` |  |  |
| `quantity` | `Integer` |  |  |
| `reservedAt` | `Instant` |  |  |

`StockUnavailableResult`

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` |  |  |
| `unavailableItems` | `StockUnavailableLine[]` |  |  |

`StockUnavailableLine`

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `sku` | `String` |  |  |
| `requestedQuantity` | `Integer` |  |  |
| `availableQuantity` | `Integer` |  |  |

</details>

##### `confirmStockReservation`

Returns CONFIRMED with no change when every line is already CONFIRMED (redelivery).

- Emits: [`StockReservationConfirmed`](#stockreservationconfirmed)
- Source: [`arcadia-editions-modulith-api/catalog-inventory-domain-model.zdl:175`](arcadia-editions-modulith-api/catalog-inventory-domain-model.zdl#L175)

<details>
<summary>Diagram of confirmStockReservation</summary>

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
classDiagram
    direction LR
    class input["ConfirmStockReservationInput"]
    class input {
        <<input>>
        orderId String
    }
    class service["InventoryService"]
    class service {
        <<service>>
        @transition#40;from: RESERVED, to: CONFIRMED#41;
        confirmStockReservation(ConfirmStockReservationInput) ConfirmStockReservationResult
    }
    class output["ConfirmStockReservationResult"]
    class output {
        <<output>>
        outcome ConfirmStockReservationOutcome
        confirmed StockReservationConfirmedResult
        notHeld StockReservationNotHeldResult
    }
    class event_0["StockReservationConfirmed"]
    class event_0 {
        <<event>>
        orderId String
        confirmedAt Instant
        items StockReservationConfirmedItem#91;#93;
    }
    class type_3["ConfirmStockReservationOutcome"]
    class type_3 {
        <<enumeration>>
        CONFIRMED
        NOT_HELD
    }
    class type_4["StockReservationConfirmedResult"]
    class type_4 {
        <<output>>
        orderId String
        confirmedAt Instant
    }
    class type_5["StockReservationNotHeldResult"]
    class type_5 {
        <<output>>
        orderId String
    }
    class type_6["StockReservationConfirmedItem"]
    class type_6 {
        <<embedded>>
        reservationId String
        sku String
        quantity Integer
    }
    input --> service
    service --> output : returns
    service --> event_0 : publishes
    output --> type_3 : outcome
    output --> type_4 : confirmed
    output --> type_5 : notHeld
    event_0 --> "*" type_6 : items
    style input fill:#dcfce7,stroke:#15803d,color:#111111
    style service fill:#dbeafe,stroke:#1d4ed8,color:#111111
    style output fill:#ffffff,stroke:#333333,color:#111111
    style event_0 fill:#ffedd5,stroke:#c2410c,color:#111111
    style type_3 fill:#f2f2f2,stroke:#333333,color:#111111
    style type_4 fill:#ffffff,stroke:#333333,color:#111111
    style type_5 fill:#ffffff,stroke:#333333,color:#111111
    style type_6 fill:#ffffff,stroke:#333333,color:#111111
```

</details>

<details>
<summary>Input ConfirmStockReservationInput (1)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` | yes |  |

</details>

<details>
<summary>Output ConfirmStockReservationResult (3)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `outcome` | `ConfirmStockReservationOutcome` | yes |  |
| `confirmed` | `StockReservationConfirmedResult` |  |  |
| `notHeld` | `StockReservationNotHeldResult` |  |  |

`ConfirmStockReservationOutcome`

| Value |
| --- |
| `CONFIRMED` |
| `NOT_HELD` |

`StockReservationConfirmedResult`

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` |  |  |
| `confirmedAt` | `Instant` |  |  |

`StockReservationNotHeldResult`

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` |  |  |

</details>

##### `releaseStock`

The type of the triggering event sets the reason. No-op, no event, when already RELEASED.

- Triggered by: event [`PaymentDeclined`](#paymentdeclined), in [Payments Processing](#payments-processing), event [`PaymentRetryExhausted`](#paymentretryexhausted), in [Payments Processing](#payments-processing), event [`PaymentVoided`](#paymentvoided), in [Payments Processing](#payments-processing), event [`PaymentVoidFailed`](#paymentvoidfailed), in [Payments Processing](#payments-processing)
- Emits: [`StockReleased`](#stockreleased)
- Output: [`StockReservation`](#aggregate-stockreservation) (list)
- Source: [`arcadia-editions-modulith-api/catalog-inventory-domain-model.zdl:160`](arcadia-editions-modulith-api/catalog-inventory-domain-model.zdl#L160)

<details>
<summary>Diagram of releaseStock</summary>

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
classDiagram
    direction LR
    class input["ReleaseStockInput"]
    class input {
        <<input>>
        orderId String
        reason StockReleaseReason
    }
    class service["InventoryService"]
    class service {
        <<service>>
        @listener#40;zdl: PaymentsProcessingZdl, event: PaymentDeclined#41;
        @listener#40;zdl: PaymentsProcessingZdl, event: PaymentRetryExhausted#41;
        @listener#40;zdl: PaymentsProcessingZdl, event: PaymentVoided#41;
        @listener#40;zdl: PaymentsProcessingZdl, event: PaymentVoidFailed#41;
        @transition#40;from: #91;RESERVED, CONFIRMED#93;, to: RELEASED#41;
        releaseStock(ReleaseStockInput) StockReservation#91;#93;
    }
    class output["StockReservation"]
    class output {
        <<output>>
        reservationId String
        orderId String
        sku String
        quantity Integer
        status ReservationStatus
        reservedAt Instant
        expiresAt Instant
        confirmedAt Instant
        releasedAt Instant
        releaseReason StockReleaseReason
    }
    class event_0["StockReleased"]
    class event_0 {
        <<event>>
        orderId String
        reason StockReleaseReason
        releasedAt Instant
        items StockReleasedItem#91;#93;
    }
    class type_3["StockReleaseReason"]
    class type_3 {
        <<enumeration>>
        PAYMENT_DECLINED
        PAYMENT_RETRY_EXHAUSTED
        PAYMENT_VOIDED
        PAYMENT_VOID_FAILED
        RESERVATION_EXPIRED
    }
    class type_4["ReservationStatus"]
    class type_4 {
        <<enumeration>>
        RESERVED
        RELEASED
        CONFIRMED
    }
    class type_5["StockReleaseReason"]
    class type_5 {
        <<enumeration>>
        PAYMENT_DECLINED
        PAYMENT_RETRY_EXHAUSTED
        PAYMENT_VOIDED
        PAYMENT_VOID_FAILED
        RESERVATION_EXPIRED
    }
    class type_6["StockReleasedItem"]
    class type_6 {
        <<embedded>>
        reservationId String
        sku String
        quantity Integer
    }
    input --> service
    service --> output : returns
    service --> event_0 : publishes
    type_3 <-- input : reason
    output --> type_4 : status
    event_0 --> "*" type_6 : items
    output --> type_5 : releaseReason
    event_0 --> type_5 : reason
    style input fill:#dcfce7,stroke:#15803d,color:#111111
    style service fill:#dbeafe,stroke:#1d4ed8,color:#111111
    style output fill:#ffffff,stroke:#333333,color:#111111
    style event_0 fill:#ffedd5,stroke:#c2410c,color:#111111
    style type_3 fill:#f2f2f2,stroke:#333333,color:#111111
    style type_4 fill:#f2f2f2,stroke:#333333,color:#111111
    style type_5 fill:#f2f2f2,stroke:#333333,color:#111111
    style type_6 fill:#ffffff,stroke:#333333,color:#111111
```

</details>

<details>
<summary>Input ReleaseStockInput (2)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` | yes |  |
| `reason` | `StockReleaseReason` | yes | Set by the listener from the triggering event type; never from the event's free-text reason. |

`StockReleaseReason`

| Value |
| --- |
| `PAYMENT_DECLINED` |
| `PAYMENT_RETRY_EXHAUSTED` |
| `PAYMENT_VOIDED` |
| `PAYMENT_VOID_FAILED` |
| `RESERVATION_EXPIRED` |

</details>

##### `expireReservation`

Reservation timer, 10 minutes after OrderCreated. No-op, no event, when no line of the order
is RESERVED. Releases them (RESERVATION_EXPIRED) only when payments answers NO_PAYMENT;
on STARTED, payment owns the end and nothing happens.

- Triggered by: timer `reservation-expired-event-v1`
- Calls: [`PaymentsProcessingService.getPaymentStatus`](#getpaymentstatus), in [Payments Processing](#payments-processing)
- Emits: [`StockReleased`](#stockreleased)
- Output: [`StockReservation`](#aggregate-stockreservation) (list)
- Source: [`arcadia-editions-modulith-api/catalog-inventory-domain-model.zdl:170`](arcadia-editions-modulith-api/catalog-inventory-domain-model.zdl#L170)

<details>
<summary>Diagram of expireReservation</summary>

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
classDiagram
    direction LR
    class input["ExpireReservationInput"]
    class input {
        <<input>>
        orderId String
    }
    class service["InventoryService"]
    class service {
        <<service>>
        @timer#40;api: SchedulerApi, channel: "reservation-expired-event-v1"#41;
        @transition#40;from: RESERVED, to: RELEASED#41;
        expireReservation(ExpireReservationInput) StockReservation#91;#93;
    }
    class called_0["PaymentsProcessingService"]
    class called_0 {
        <<processing>>
        getPaymentStatus(GetPaymentStatusInput) GetPaymentStatusResult
    }
    class output["StockReservation"]
    class output {
        <<output>>
        reservationId String
        orderId String
        sku String
        quantity Integer
        status ReservationStatus
        reservedAt Instant
        expiresAt Instant
        confirmedAt Instant
        releasedAt Instant
        releaseReason StockReleaseReason
    }
    class event_0["StockReleased"]
    class event_0 {
        <<event>>
        orderId String
        reason StockReleaseReason
        releasedAt Instant
        items StockReleasedItem#91;#93;
    }
    class type_3["ReservationStatus"]
    class type_3 {
        <<enumeration>>
        RESERVED
        RELEASED
        CONFIRMED
    }
    class type_4["StockReleaseReason"]
    class type_4 {
        <<enumeration>>
        PAYMENT_DECLINED
        PAYMENT_RETRY_EXHAUSTED
        PAYMENT_VOIDED
        PAYMENT_VOID_FAILED
        RESERVATION_EXPIRED
    }
    class type_5["StockReleasedItem"]
    class type_5 {
        <<embedded>>
        reservationId String
        sku String
        quantity Integer
    }
    input --> service
    service ..> called_0 : 1. calls
    service --> output : returns
    service --> event_0 : publishes
    output --> type_3 : status
    event_0 --> "*" type_5 : items
    output --> type_4 : releaseReason
    event_0 --> type_4 : reason
    style input fill:#dcfce7,stroke:#15803d,color:#111111
    style service fill:#dbeafe,stroke:#1d4ed8,color:#111111
    style called_0 fill:#f3f4f6,stroke:#888888,color:#111111
    style output fill:#ffffff,stroke:#333333,color:#111111
    style event_0 fill:#ffedd5,stroke:#c2410c,color:#111111
    style type_3 fill:#f2f2f2,stroke:#333333,color:#111111
    style type_4 fill:#f2f2f2,stroke:#333333,color:#111111
    style type_5 fill:#ffffff,stroke:#333333,color:#111111
```

</details>

<details>
<summary>Input ExpireReservationInput (1)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` | yes |  |

</details>

#### Events

##### `StockReservationConfirmed`

Published on purpose (inventory projections); no step of place-order-flow consumes it.

- Emitted by: [`confirmStockReservation`](#confirmstockreservation)
- Source: [`arcadia-editions-modulith-api/catalog-inventory-domain-model.zdl:201`](arcadia-editions-modulith-api/catalog-inventory-domain-model.zdl#L201)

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
classDiagram
    class StockReservationConfirmed {
        <<event>>
        String orderId
        Instant confirmedAt
        StockReservationConfirmedItem[] items
    }
    class StockReservationConfirmedItem {
        <<embedded>>
        String reservationId
        String sku
        Integer quantity
    }
    StockReservationConfirmed *-- "*" StockReservationConfirmedItem : items
    style StockReservationConfirmed fill:#ffe0bf,stroke:#333333,color:#111111
    style StockReservationConfirmedItem fill:#ffffff,stroke:#333333,color:#111111
```

<details>
<summary>Fields of StockReservationConfirmed (3)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` |  |  |
| `confirmedAt` | `Instant` |  |  |
| `items` | `StockReservationConfirmedItem[]` |  |  |

`StockReservationConfirmedItem`

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `reservationId` | `String` |  |  |
| `sku` | `String` |  |  |
| `quantity` | `Integer` |  |  |

</details>

##### `StockReleased`

- Emitted by: [`releaseStock`](#releasestock), [`expireReservation`](#expirereservation)
- Source: [`arcadia-editions-modulith-api/catalog-inventory-domain-model.zdl:188`](arcadia-editions-modulith-api/catalog-inventory-domain-model.zdl#L188)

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
classDiagram
    class StockReleased {
        <<event>>
        String orderId
        StockReleaseReason reason
        Instant releasedAt
        StockReleasedItem[] items
    }
    class StockReleaseReason {
        <<enumeration>>
        PAYMENT_DECLINED
        PAYMENT_RETRY_EXHAUSTED
        PAYMENT_VOIDED
        PAYMENT_VOID_FAILED
        RESERVATION_EXPIRED
    }
    class StockReleasedItem {
        <<embedded>>
        String reservationId
        String sku
        Integer quantity
    }
    StockReleased --> StockReleaseReason : reason
    StockReleased *-- "*" StockReleasedItem : items
    style StockReleased fill:#ffe0bf,stroke:#333333,color:#111111
    style StockReleaseReason fill:#f2f2f2,stroke:#333333,color:#111111
    style StockReleasedItem fill:#ffffff,stroke:#333333,color:#111111
```

<details>
<summary>Fields of StockReleased (4)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` |  |  |
| `reason` | `StockReleaseReason` |  |  |
| `releasedAt` | `Instant` |  |  |
| `items` | `StockReleasedItem[]` |  |  |

`StockReleaseReason`

| Value |
| --- |
| `PAYMENT_DECLINED` |
| `PAYMENT_RETRY_EXHAUSTED` |
| `PAYMENT_VOIDED` |
| `PAYMENT_VOID_FAILED` |
| `RESERVATION_EXPIRED` |

`StockReleasedItem`

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `reservationId` | `String` |  |  |
| `sku` | `String` |  |  |
| `quantity` | `Integer` |  |  |

</details>

#### Rules

- `oneReservationPerLine`: One StockReservation per order line: (orderId, sku) is unique
- `positiveQuantity`: quantity is at least 1
- `reservationWindow`: expiresAt is reservedAt + 10 minutes
- `releasedIsFinal`: RELEASED is terminal: a released line never goes back to RESERVED or CONFIRMED
- `confirmationData`: confirmedAt is set exactly when the line reaches CONFIRMED
- `releaseData`: releasedAt and releaseReason are set if and only if the line is RELEASED
- `expiryReleasesOnlyReserved`: The reservation timer releases only RESERVED lines, with reason RESERVATION_EXPIRED; it never touches a CONFIRMED line
- `expiryOnlyWithoutPayment`: The timer releases nothing once a payment exists for the order: payment owns the end
- `releaseReasonFromEventType`: releaseReason comes from the type of the triggering event, never from its free-text reason
- `noOversell`: A line is reserved only if InventoryPosition.availableQuantity of its sku covers its quantity: stock is never oversold
- `allOrNothingReservation`: reserveStock reserves every line of the order or none: if one sku is short, nothing is reserved and the answer is StockUnavailableResult
- `allOrNothingConfirmation`: confirmStockReservation confirms every line of the order or none: NOT_HELD when any line is not RESERVED
- `reservedMatchesPosition`: InventoryPosition.reservedQuantity of a sku is the sum of quantity over its RESERVED lines
- `soldMatchesPosition`: InventoryPosition.soldQuantity of a sku includes the quantity of its CONFIRMED lines
- `reservationMovesStock`: Reserving moves quantity from available to reserved; confirming moves it from reserved to sold; releasing returns it to available
- `limitedEdition`: availableQuantity + reservedQuantity + soldQuantity of a sku never exceeds the editionSize of its Product
- `intakeOnlyThroughBackoffice`: Stock enters or leaves the pool outside an order only through receiveStock and adjustStock

### Payments Processing

Used by [Place an order](#place-an-order). Source: [`arcadia-editions-modulith-api/payments-processing-domain-model.zdl`](arcadia-editions-modulith-api/payments-processing-domain-model.zdl).

#### Aggregate `Payment`

Source: [`arcadia-editions-modulith-api/payments-processing-domain-model.zdl:26`](arcadia-editions-modulith-api/payments-processing-domain-model.zdl#L26).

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
classDiagram
    class Payment {
        <<aggregate>>
        String orderId
        String customerId
        String paymentMethodId
        String customerEmail
        BigDecimal amount
        String currency
        PaymentStatus status
        String providerReference
        Integer attemptCount
        Instant authorizedAt
        Instant declinedAt
        Instant failedAt
        Instant capturedAt
        Instant voidedAt
        Instant voidFailedAt
        String failureReason
    }
    class PaymentStatus {
        <<enumeration>>
        AUTHORIZATION_REQUESTED = 1
        AUTHORIZED = 2
        DECLINED = 3
        FAILED = 4
        RETRY_EXHAUSTED = 5
        CAPTURED = 6
        CAPTURE_FAILED = 7
        VOIDED = 8
        VOID_FAILED = 9
    }
    Payment --> PaymentStatus : status
    style Payment fill:#fbd3ee,stroke:#333333,color:#111111
    style PaymentStatus fill:#f2f2f2,stroke:#333333,color:#111111
```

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

<details>
<summary>Fields of Payment (16)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` | yes |  |
| `customerId` | `String` | yes |  |
| `paymentMethodId` | `String` | yes |  |
| `customerEmail` | `String` | yes | Carried so PaymentCaptured can drive the order confirmation e-mail. |
| `amount` | `BigDecimal` | yes |  |
| `currency` | `String` | yes |  |
| `status` | `PaymentStatus` | yes |  |
| `providerReference` | `String` |  |  |
| `attemptCount` | `Integer` | yes |  |
| `authorizedAt` | `Instant` |  |  |
| `declinedAt` | `Instant` |  |  |
| `failedAt` | `Instant` |  |  |
| `capturedAt` | `Instant` |  |  |
| `voidedAt` | `Instant` |  |  |
| `voidFailedAt` | `Instant` |  |  |
| `failureReason` | `String` |  |  |

`PaymentStatus`

| Value | Description |
| --- | --- |
| `AUTHORIZATION_REQUESTED` |  |
| `AUTHORIZED` |  |
| `DECLINED` |  |
| `FAILED` |  |
| `RETRY_EXHAUSTED` |  |
| `CAPTURED` |  |
| `CAPTURE_FAILED` |  |
| `VOIDED` |  |
| `VOID_FAILED` | The processor refused the void; ops release the hold by hand. Terminal. |

</details>

#### Commands

##### `authorizePayment`

Creation only: no-op when a Payment for orderId exists, in any state (supersedes P-01 D).
Saves AUTHORIZATION_REQUESTED (attemptCount = 1) and commits before calling the processor,
so getPaymentStatus sees a call in flight; then saves the outcome.
The processor call times out after 30 seconds and becomes PaymentFailed.

- Triggered by: event [`OrderCreated`](#ordercreated), in [Orders Checkout](#orders-checkout)
- Emits: [`PaymentAuthorized`](#paymentauthorized) or [`PaymentDeclined`](#paymentdeclined) or [`PaymentFailed`](#paymentfailed)
- Output: [`Payment`](#aggregate-payment)
- Source: [`arcadia-editions-modulith-api/payments-processing-domain-model.zdl:144`](arcadia-editions-modulith-api/payments-processing-domain-model.zdl#L144)

<details>
<summary>Diagram of authorizePayment</summary>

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
classDiagram
    direction LR
    class input["AuthorizePaymentInput"]
    class input {
        <<input>>
        orderId String
        customerId String
        customerEmail String
        amount BigDecimal
        currency String
        paymentMethodId String
    }
    class service["PaymentsProcessingService"]
    class service {
        <<service>>
        @listener#40;zdl: OrdersCheckoutZdl, event: OrderCreated#41;
        @transition#40;to: AUTHORIZATION_REQUESTED#41;
        @transition#40;from: AUTHORIZATION_REQUESTED, to: #91;AUTHORIZED, DECLINED, FAILED#93;#41;
        authorizePayment(AuthorizePaymentInput) Payment
    }
    class output["Payment"]
    class output {
        <<output>>
        orderId String
        customerId String
        paymentMethodId String
        customerEmail String
        amount BigDecimal
        currency String
        status PaymentStatus
        providerReference String
        attemptCount Integer
        authorizedAt Instant
        declinedAt Instant
        failedAt Instant
        capturedAt Instant
        voidedAt Instant
        voidFailedAt Instant
        failureReason String
    }
    class event_0["PaymentAuthorized"]
    class event_0 {
        <<event>>
        orderId String
        customerId String
        amount BigDecimal
        currency String
        providerReference String
        authorizedAt Instant
    }
    class event_1["PaymentDeclined"]
    class event_1 {
        <<event>>
        orderId String
        customerId String
        amount BigDecimal
        currency String
        reason String
        declinedAt Instant
    }
    class event_2["PaymentFailed"]
    class event_2 {
        <<event>>
        orderId String
        customerId String
        attemptCount Integer
        reason String
        failedAt Instant
    }
    class type_5["PaymentStatus"]
    class type_5 {
        <<enumeration>>
        AUTHORIZATION_REQUESTED
        AUTHORIZED
        DECLINED
        FAILED
        RETRY_EXHAUSTED
        CAPTURED
        CAPTURE_FAILED
        VOIDED
        VOID_FAILED
    }
    input --> service
    service --> output : returns
    service --> event_0 : publishes
    service --> event_1 : publishes
    service --> event_2 : publishes
    output --> type_5 : status
    style input fill:#dcfce7,stroke:#15803d,color:#111111
    style service fill:#dbeafe,stroke:#1d4ed8,color:#111111
    style output fill:#ffffff,stroke:#333333,color:#111111
    style event_0 fill:#ffedd5,stroke:#c2410c,color:#111111
    style event_1 fill:#ffedd5,stroke:#c2410c,color:#111111
    style event_2 fill:#ffedd5,stroke:#c2410c,color:#111111
    style type_5 fill:#f2f2f2,stroke:#333333,color:#111111
```

</details>

<details>
<summary>Input AuthorizePaymentInput (6)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` | yes |  |
| `customerId` | `String` | yes |  |
| `customerEmail` | `String` | yes |  |
| `amount` | `BigDecimal` | yes |  |
| `currency` | `String` | yes |  |
| `paymentMethodId` | `String` | yes |  |

</details>

##### `capturePayment`

No-op, no event, when CAPTURED, CAPTURE_FAILED or VOIDED (redelivery).

- Triggered by: event [`FulfillmentScheduled`](#fulfillmentscheduled), in [Fulfillment Shipping](#fulfillment-shipping)
- Emits: [`PaymentCaptured`](#paymentcaptured) or [`PaymentCaptureFailed`](#paymentcapturefailed)
- Output: [`Payment`](#aggregate-payment)
- Source: [`arcadia-editions-modulith-api/payments-processing-domain-model.zdl:169`](arcadia-editions-modulith-api/payments-processing-domain-model.zdl#L169)

<details>
<summary>Diagram of capturePayment</summary>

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
classDiagram
    direction LR
    class input["CapturePaymentInput"]
    class input {
        <<input>>
        orderId String
    }
    class service["PaymentsProcessingService"]
    class service {
        <<service>>
        @listener#40;zdl: FulfillmentShippingZdl, event: FulfillmentScheduled#41;
        @transition#40;from: AUTHORIZED, to: #91;CAPTURED, CAPTURE_FAILED#93;#41;
        capturePayment(CapturePaymentInput) Payment
    }
    class output["Payment"]
    class output {
        <<output>>
        orderId String
        customerId String
        paymentMethodId String
        customerEmail String
        amount BigDecimal
        currency String
        status PaymentStatus
        providerReference String
        attemptCount Integer
        authorizedAt Instant
        declinedAt Instant
        failedAt Instant
        capturedAt Instant
        voidedAt Instant
        voidFailedAt Instant
        failureReason String
    }
    class event_0["PaymentCaptured"]
    class event_0 {
        <<event>>
        orderId String
        customerId String
        customerEmail String
        amount BigDecimal
        currency String
        providerReference String
        capturedAt Instant
    }
    class event_1["PaymentCaptureFailed"]
    class event_1 {
        <<event>>
        orderId String
        customerId String
        reason String
        failedAt Instant
    }
    class type_4["PaymentStatus"]
    class type_4 {
        <<enumeration>>
        AUTHORIZATION_REQUESTED
        AUTHORIZED
        DECLINED
        FAILED
        RETRY_EXHAUSTED
        CAPTURED
        CAPTURE_FAILED
        VOIDED
        VOID_FAILED
    }
    input --> service
    service --> output : returns
    service --> event_0 : publishes
    service --> event_1 : publishes
    output --> type_4 : status
    style input fill:#dcfce7,stroke:#15803d,color:#111111
    style service fill:#dbeafe,stroke:#1d4ed8,color:#111111
    style output fill:#ffffff,stroke:#333333,color:#111111
    style event_0 fill:#ffedd5,stroke:#c2410c,color:#111111
    style event_1 fill:#ffedd5,stroke:#c2410c,color:#111111
    style type_4 fill:#f2f2f2,stroke:#333333,color:#111111
```

</details>

<details>
<summary>Input CapturePaymentInput (1)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` | yes |  |

</details>

##### `retryPayment`

No-op, no event, when there is no Payment (P-12 A), or unless FAILED and input.attemptCount == attemptCount.
Never increments attemptCount.
At most 3 attempts in all (authorize + reauthorize); backoff before the next attempt: 5 seconds
before attempt 2, 15 seconds before attempt 3. RETRY_EXHAUSTED at the limit.

- Triggered by: event [`PaymentFailed`](#paymentfailed)
- Emits: [`PaymentRetried`](#paymentretried) or [`PaymentRetryExhausted`](#paymentretryexhausted)
- Output: [`Payment`](#aggregate-payment) (optional)
- Source: [`arcadia-editions-modulith-api/payments-processing-domain-model.zdl:164`](arcadia-editions-modulith-api/payments-processing-domain-model.zdl#L164)

<details>
<summary>Diagram of retryPayment</summary>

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
classDiagram
    direction LR
    class input["RetryPaymentInput"]
    class input {
        <<input>>
        orderId String
        attemptCount Integer
    }
    class service["PaymentsProcessingService"]
    class service {
        <<service>>
        @listener#40;event: PaymentFailed#41;
        @transition#40;from: FAILED, to: #91;FAILED, RETRY_EXHAUSTED#93;#41;
        retryPayment(RetryPaymentInput) Payment?
    }
    class output["Payment"]
    class output {
        <<output>>
        orderId String
        customerId String
        paymentMethodId String
        customerEmail String
        amount BigDecimal
        currency String
        status PaymentStatus
        providerReference String
        attemptCount Integer
        authorizedAt Instant
        declinedAt Instant
        failedAt Instant
        capturedAt Instant
        voidedAt Instant
        voidFailedAt Instant
        failureReason String
    }
    class event_0["PaymentRetried"]
    class event_0 {
        <<event>>
        orderId String
        customerId String
        attemptCount Integer
        retriedAt Instant
    }
    class event_1["PaymentRetryExhausted"]
    class event_1 {
        <<event>>
        orderId String
        customerId String
        attemptCount Integer
        reason String
        exhaustedAt Instant
    }
    class type_4["PaymentStatus"]
    class type_4 {
        <<enumeration>>
        AUTHORIZATION_REQUESTED
        AUTHORIZED
        DECLINED
        FAILED
        RETRY_EXHAUSTED
        CAPTURED
        CAPTURE_FAILED
        VOIDED
        VOID_FAILED
    }
    input --> service
    service --> output : returns
    service --> event_0 : publishes
    service --> event_1 : publishes
    output --> type_4 : status
    style input fill:#dcfce7,stroke:#15803d,color:#111111
    style service fill:#dbeafe,stroke:#1d4ed8,color:#111111
    style output fill:#ffffff,stroke:#333333,color:#111111
    style event_0 fill:#ffedd5,stroke:#c2410c,color:#111111
    style event_1 fill:#ffedd5,stroke:#c2410c,color:#111111
    style type_4 fill:#f2f2f2,stroke:#333333,color:#111111
```

</details>

<details>
<summary>Input RetryPaymentInput (2)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` | yes |  |
| `attemptCount` | `Integer` | yes | PaymentFailed.attemptCount: the attempt that failed. |

</details>

##### `reauthorizePayment`

No-op, no event, when there is no Payment (P-12 A), or unless FAILED and input.attemptCount == attemptCount. Saves AUTHORIZATION_REQUESTED with
attemptCount + 1 and commits before calling the processor, as authorizePayment (P-11 A); then saves the outcome.
The processor call times out after 30 seconds and becomes PaymentFailed.

- Triggered by: event [`PaymentRetried`](#paymentretried)
- Emits: [`PaymentAuthorized`](#paymentauthorized) or [`PaymentDeclined`](#paymentdeclined) or [`PaymentFailed`](#paymentfailed)
- Output: [`Payment`](#aggregate-payment) (optional)
- Source: [`arcadia-editions-modulith-api/payments-processing-domain-model.zdl:154`](arcadia-editions-modulith-api/payments-processing-domain-model.zdl#L154)

<details>
<summary>Diagram of reauthorizePayment</summary>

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
classDiagram
    direction LR
    class input["ReauthorizePaymentInput"]
    class input {
        <<input>>
        orderId String
        attemptCount Integer
    }
    class service["PaymentsProcessingService"]
    class service {
        <<service>>
        @listener#40;event: PaymentRetried#41;
        @transition#40;from: FAILED, to: AUTHORIZATION_REQUESTED#41;
        @transition#40;from: AUTHORIZATION_REQUESTED, to: #91;AUTHORIZED, DECLINED, FAILED#93;#41;
        reauthorizePayment(ReauthorizePaymentInput) Payment?
    }
    class output["Payment"]
    class output {
        <<output>>
        orderId String
        customerId String
        paymentMethodId String
        customerEmail String
        amount BigDecimal
        currency String
        status PaymentStatus
        providerReference String
        attemptCount Integer
        authorizedAt Instant
        declinedAt Instant
        failedAt Instant
        capturedAt Instant
        voidedAt Instant
        voidFailedAt Instant
        failureReason String
    }
    class event_0["PaymentAuthorized"]
    class event_0 {
        <<event>>
        orderId String
        customerId String
        amount BigDecimal
        currency String
        providerReference String
        authorizedAt Instant
    }
    class event_1["PaymentDeclined"]
    class event_1 {
        <<event>>
        orderId String
        customerId String
        amount BigDecimal
        currency String
        reason String
        declinedAt Instant
    }
    class event_2["PaymentFailed"]
    class event_2 {
        <<event>>
        orderId String
        customerId String
        attemptCount Integer
        reason String
        failedAt Instant
    }
    class type_5["PaymentStatus"]
    class type_5 {
        <<enumeration>>
        AUTHORIZATION_REQUESTED
        AUTHORIZED
        DECLINED
        FAILED
        RETRY_EXHAUSTED
        CAPTURED
        CAPTURE_FAILED
        VOIDED
        VOID_FAILED
    }
    input --> service
    service --> output : returns
    service --> event_0 : publishes
    service --> event_1 : publishes
    service --> event_2 : publishes
    output --> type_5 : status
    style input fill:#dcfce7,stroke:#15803d,color:#111111
    style service fill:#dbeafe,stroke:#1d4ed8,color:#111111
    style output fill:#ffffff,stroke:#333333,color:#111111
    style event_0 fill:#ffedd5,stroke:#c2410c,color:#111111
    style event_1 fill:#ffedd5,stroke:#c2410c,color:#111111
    style event_2 fill:#ffedd5,stroke:#c2410c,color:#111111
    style type_5 fill:#f2f2f2,stroke:#333333,color:#111111
```

</details>

<details>
<summary>Input ReauthorizePaymentInput (2)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` | yes |  |
| `attemptCount` | `Integer` | yes | PaymentRetried.attemptCount: equals the failed attempt; reauthorize increments it. |

</details>

##### `voidPayment`

FulfillmentFailed and PaymentCaptureFailed void after a failure downstream;
OrderConfirmationRejected voids an authorization that arrived after expiry or cancellation.
No-op, no event, when there is no Payment or it is not AUTHORIZED or CAPTURE_FAILED (redelivery).

- Triggered by: event [`OrderConfirmationRejected`](#orderconfirmationrejected), in [Orders Checkout](#orders-checkout), event [`FulfillmentFailed`](#fulfillmentfailed), in [Fulfillment Shipping](#fulfillment-shipping), event [`PaymentCaptureFailed`](#paymentcapturefailed)
- Emits: [`PaymentVoided`](#paymentvoided) or [`PaymentVoidFailed`](#paymentvoidfailed)
- Output: [`Payment`](#aggregate-payment) (optional)
- Source: [`arcadia-editions-modulith-api/payments-processing-domain-model.zdl:180`](arcadia-editions-modulith-api/payments-processing-domain-model.zdl#L180)

<details>
<summary>Diagram of voidPayment</summary>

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
classDiagram
    direction LR
    class input["VoidPaymentInput"]
    class input {
        <<input>>
        orderId String
        reason String
    }
    class service["PaymentsProcessingService"]
    class service {
        <<service>>
        @listener#40;zdl: OrdersCheckoutZdl, event: OrderConfirmationRejected#41;
        @listener#40;zdl: FulfillmentShippingZdl, event: FulfillmentFailed#41;
        @listener#40;event: PaymentCaptureFailed#41;
        @transition#40;from: #91;AUTHORIZED, CAPTURE_FAILED#93;, to: #91;VOIDED, VOID_FAILED#93;#41;
        voidPayment(VoidPaymentInput) Payment?
    }
    class output["Payment"]
    class output {
        <<output>>
        orderId String
        customerId String
        paymentMethodId String
        customerEmail String
        amount BigDecimal
        currency String
        status PaymentStatus
        providerReference String
        attemptCount Integer
        authorizedAt Instant
        declinedAt Instant
        failedAt Instant
        capturedAt Instant
        voidedAt Instant
        voidFailedAt Instant
        failureReason String
    }
    class event_0["PaymentVoided"]
    class event_0 {
        <<event>>
        orderId String
        customerId String
        providerReference String
        reason String
        voidedAt Instant
    }
    class event_1["PaymentVoidFailed"]
    class event_1 {
        <<event>>
        orderId String
        customerId String
        providerReference String
        reason String
        failedAt Instant
    }
    class type_4["PaymentStatus"]
    class type_4 {
        <<enumeration>>
        AUTHORIZATION_REQUESTED
        AUTHORIZED
        DECLINED
        FAILED
        RETRY_EXHAUSTED
        CAPTURED
        CAPTURE_FAILED
        VOIDED
        VOID_FAILED
    }
    input --> service
    service --> output : returns
    service --> event_0 : publishes
    service --> event_1 : publishes
    output --> type_4 : status
    style input fill:#dcfce7,stroke:#15803d,color:#111111
    style service fill:#dbeafe,stroke:#1d4ed8,color:#111111
    style output fill:#ffffff,stroke:#333333,color:#111111
    style event_0 fill:#ffedd5,stroke:#c2410c,color:#111111
    style event_1 fill:#ffedd5,stroke:#c2410c,color:#111111
    style type_4 fill:#f2f2f2,stroke:#333333,color:#111111
```

</details>

<details>
<summary>Input VoidPaymentInput (2)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` | yes |  |
| `reason` | `String` | yes |  |

</details>

##### `getPaymentStatus`

Read only, for the reservation timer. STARTED for any existing Payment.

- Source: [`arcadia-editions-modulith-api/payments-processing-domain-model.zdl:183`](arcadia-editions-modulith-api/payments-processing-domain-model.zdl#L183)

<details>
<summary>Diagram of getPaymentStatus</summary>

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
classDiagram
    direction LR
    class input["GetPaymentStatusInput"]
    class input {
        <<input>>
        orderId String
    }
    class service["PaymentsProcessingService"]
    class service {
        <<service>>
        getPaymentStatus(GetPaymentStatusInput) GetPaymentStatusResult
    }
    class output["GetPaymentStatusResult"]
    class output {
        <<output>>
        outcome GetPaymentStatusOutcome
        noPayment NoPaymentResult
        started PaymentStartedResult
    }
    class type_2["GetPaymentStatusOutcome"]
    class type_2 {
        <<enumeration>>
        NO_PAYMENT
        STARTED
    }
    class type_3["NoPaymentResult"]
    class type_3 {
        <<output>>
        orderId String
    }
    class type_4["PaymentStartedResult"]
    class type_4 {
        <<output>>
        orderId String
        status PaymentStatus
    }
    class type_5["PaymentStatus"]
    class type_5 {
        <<enumeration>>
        AUTHORIZATION_REQUESTED
        AUTHORIZED
        DECLINED
        FAILED
        RETRY_EXHAUSTED
        CAPTURED
        CAPTURE_FAILED
        VOIDED
        VOID_FAILED
    }
    input --> service
    service --> output : returns
    output --> type_2 : outcome
    output --> type_3 : noPayment
    output --> type_4 : started
    type_4 --> type_5 : status
    style input fill:#dcfce7,stroke:#15803d,color:#111111
    style service fill:#dbeafe,stroke:#1d4ed8,color:#111111
    style output fill:#ffffff,stroke:#333333,color:#111111
    style type_2 fill:#f2f2f2,stroke:#333333,color:#111111
    style type_3 fill:#ffffff,stroke:#333333,color:#111111
    style type_4 fill:#ffffff,stroke:#333333,color:#111111
    style type_5 fill:#f2f2f2,stroke:#333333,color:#111111
```

</details>

<details>
<summary>Input GetPaymentStatusInput (1)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` | yes |  |

</details>

<details>
<summary>Output GetPaymentStatusResult (3)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `outcome` | `GetPaymentStatusOutcome` | yes |  |
| `noPayment` | `NoPaymentResult` |  |  |
| `started` | `PaymentStartedResult` |  |  |

`GetPaymentStatusOutcome`

| Value |
| --- |
| `NO_PAYMENT` |
| `STARTED` |

`NoPaymentResult`

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` |  |  |

`PaymentStartedResult`

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` |  |  |
| `status` | `PaymentStatus` |  |  |

`PaymentStatus`

| Value | Description |
| --- | --- |
| `AUTHORIZATION_REQUESTED` |  |
| `AUTHORIZED` |  |
| `DECLINED` |  |
| `FAILED` |  |
| `RETRY_EXHAUSTED` |  |
| `CAPTURED` |  |
| `CAPTURE_FAILED` |  |
| `VOIDED` |  |
| `VOID_FAILED` | The processor refused the void; ops release the hold by hand. Terminal. |

</details>

#### Events

##### `PaymentAuthorized`

- Emitted by: [`authorizePayment`](#authorizepayment), [`reauthorizePayment`](#reauthorizepayment)
- Source: [`arcadia-editions-modulith-api/payments-processing-domain-model.zdl:196`](arcadia-editions-modulith-api/payments-processing-domain-model.zdl#L196)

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
classDiagram
    class PaymentAuthorized {
        <<event>>
        String orderId
        String customerId
        BigDecimal amount
        String currency
        String providerReference
        Instant authorizedAt
    }
    style PaymentAuthorized fill:#ffe0bf,stroke:#333333,color:#111111
```

<details>
<summary>Fields of PaymentAuthorized (6)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` |  |  |
| `customerId` | `String` |  |  |
| `amount` | `BigDecimal` |  |  |
| `currency` | `String` |  |  |
| `providerReference` | `String` |  |  |
| `authorizedAt` | `Instant` |  |  |

</details>

##### `PaymentDeclined`

- Emitted by: [`authorizePayment`](#authorizepayment), [`reauthorizePayment`](#reauthorizepayment)
- Source: [`arcadia-editions-modulith-api/payments-processing-domain-model.zdl:206`](arcadia-editions-modulith-api/payments-processing-domain-model.zdl#L206)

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
classDiagram
    class PaymentDeclined {
        <<event>>
        String orderId
        String customerId
        BigDecimal amount
        String currency
        String reason
        Instant declinedAt
    }
    style PaymentDeclined fill:#ffe0bf,stroke:#333333,color:#111111
```

<details>
<summary>Fields of PaymentDeclined (6)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` |  |  |
| `customerId` | `String` |  |  |
| `amount` | `BigDecimal` |  |  |
| `currency` | `String` |  |  |
| `reason` | `String` |  |  |
| `declinedAt` | `Instant` |  |  |

</details>

##### `PaymentFailed`

- Emitted by: [`authorizePayment`](#authorizepayment), [`reauthorizePayment`](#reauthorizepayment)
- Source: [`arcadia-editions-modulith-api/payments-processing-domain-model.zdl:216`](arcadia-editions-modulith-api/payments-processing-domain-model.zdl#L216)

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
classDiagram
    class PaymentFailed {
        <<event>>
        String orderId
        String customerId
        Integer attemptCount
        String reason
        Instant failedAt
    }
    style PaymentFailed fill:#ffe0bf,stroke:#333333,color:#111111
```

<details>
<summary>Fields of PaymentFailed (5)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` |  |  |
| `customerId` | `String` |  |  |
| `attemptCount` | `Integer` |  |  |
| `reason` | `String` |  |  |
| `failedAt` | `Instant` |  |  |

</details>

##### `PaymentCaptured`

- Emitted by: [`capturePayment`](#capturepayment)
- Source: [`arcadia-editions-modulith-api/payments-processing-domain-model.zdl:242`](arcadia-editions-modulith-api/payments-processing-domain-model.zdl#L242)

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
classDiagram
    class PaymentCaptured {
        <<event>>
        String orderId
        String customerId
        String customerEmail
        BigDecimal amount
        String currency
        String providerReference
        Instant capturedAt
    }
    style PaymentCaptured fill:#ffe0bf,stroke:#333333,color:#111111
```

<details>
<summary>Fields of PaymentCaptured (7)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` |  |  |
| `customerId` | `String` |  |  |
| `customerEmail` | `String` |  |  |
| `amount` | `BigDecimal` |  |  |
| `currency` | `String` |  |  |
| `providerReference` | `String` |  |  |
| `capturedAt` | `Instant` |  |  |

</details>

##### `PaymentCaptureFailed`

- Emitted by: [`capturePayment`](#capturepayment)
- Source: [`arcadia-editions-modulith-api/payments-processing-domain-model.zdl:253`](arcadia-editions-modulith-api/payments-processing-domain-model.zdl#L253)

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
classDiagram
    class PaymentCaptureFailed {
        <<event>>
        String orderId
        String customerId
        String reason
        Instant failedAt
    }
    style PaymentCaptureFailed fill:#ffe0bf,stroke:#333333,color:#111111
```

<details>
<summary>Fields of PaymentCaptureFailed (4)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` |  |  |
| `customerId` | `String` |  |  |
| `reason` | `String` |  |  |
| `failedAt` | `Instant` |  |  |

</details>

##### `PaymentRetried`

- Emitted by: [`retryPayment`](#retrypayment)
- Source: [`arcadia-editions-modulith-api/payments-processing-domain-model.zdl:225`](arcadia-editions-modulith-api/payments-processing-domain-model.zdl#L225)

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
classDiagram
    class PaymentRetried {
        <<event>>
        String orderId
        String customerId
        Integer attemptCount
        Instant retriedAt
    }
    style PaymentRetried fill:#ffe0bf,stroke:#333333,color:#111111
```

<details>
<summary>Fields of PaymentRetried (4)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` |  |  |
| `customerId` | `String` |  |  |
| `attemptCount` | `Integer` |  |  |
| `retriedAt` | `Instant` |  |  |

</details>

##### `PaymentRetryExhausted`

- Emitted by: [`retryPayment`](#retrypayment)
- Source: [`arcadia-editions-modulith-api/payments-processing-domain-model.zdl:233`](arcadia-editions-modulith-api/payments-processing-domain-model.zdl#L233)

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
classDiagram
    class PaymentRetryExhausted {
        <<event>>
        String orderId
        String customerId
        Integer attemptCount
        String reason
        Instant exhaustedAt
    }
    style PaymentRetryExhausted fill:#ffe0bf,stroke:#333333,color:#111111
```

<details>
<summary>Fields of PaymentRetryExhausted (5)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` |  |  |
| `customerId` | `String` |  |  |
| `attemptCount` | `Integer` |  |  |
| `reason` | `String` |  |  |
| `exhaustedAt` | `Instant` |  |  |

</details>

##### `PaymentVoided`

- Emitted by: [`voidPayment`](#voidpayment)
- Source: [`arcadia-editions-modulith-api/payments-processing-domain-model.zdl:261`](arcadia-editions-modulith-api/payments-processing-domain-model.zdl#L261)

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
classDiagram
    class PaymentVoided {
        <<event>>
        String orderId
        String customerId
        String providerReference
        String reason
        Instant voidedAt
    }
    style PaymentVoided fill:#ffe0bf,stroke:#333333,color:#111111
```

<details>
<summary>Fields of PaymentVoided (5)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` |  |  |
| `customerId` | `String` |  |  |
| `providerReference` | `String` |  |  |
| `reason` | `String` |  |  |
| `voidedAt` | `Instant` |  |  |

</details>

##### `PaymentVoidFailed`

Published for ops (manual follow-up) and consumed by releaseStock.

- Emitted by: [`voidPayment`](#voidpayment)
- Source: [`arcadia-editions-modulith-api/payments-processing-domain-model.zdl:271`](arcadia-editions-modulith-api/payments-processing-domain-model.zdl#L271)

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
classDiagram
    class PaymentVoidFailed {
        <<event>>
        String orderId
        String customerId
        String providerReference
        String reason
        Instant failedAt
    }
    style PaymentVoidFailed fill:#ffe0bf,stroke:#333333,color:#111111
```

<details>
<summary>Fields of PaymentVoidFailed (5)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` |  |  |
| `customerId` | `String` |  |  |
| `providerReference` | `String` |  |  |
| `reason` | `String` |  |  |
| `failedAt` | `Instant` |  |  |

</details>

#### Rules

- `onePaymentPerOrder`: At most one Payment per order: authorizePayment never creates a second one, whatever the state of the first
- `amountFixed`: amount, currency, paymentMethodId and orderId never change after creation
- `attemptBounds`: attemptCount is between 1 and 3
- `attemptsOnlyGrow`: attemptCount only grows, by one, and only on reauthorizePayment
- `terminalStates`: DECLINED, RETRY_EXHAUSTED, CAPTURED, VOIDED and VOID_FAILED are terminal
- `capturedNeverVoided`: A CAPTURED Payment is never voided: a void applies only to AUTHORIZED or CAPTURE_FAILED
- `captureOnlyAuthorized`: Only an AUTHORIZED Payment is captured, for its whole amount
- `stateTimestamps`: Each of authorizedAt, declinedAt, failedAt, capturedAt, voidedAt and voidFailedAt is set when the Payment enters that state
- `declineNotRetried`: A hard decline is never retried: the customer must act
- `retryOnlyCurrentAttempt`: retryPayment and reauthorizePayment act only when the Payment is FAILED and input.attemptCount equals attemptCount; otherwise no-op, no event
- `retryBackoff`: Backoff before attempt 2 is 5 seconds, before attempt 3 is 15 seconds; the third failure is RETRY_EXHAUSTED
- `processorTimeout`: A processor call that takes more than 30 seconds is a failure (PaymentFailed)
- `inFlightVisible`: AUTHORIZATION_REQUESTED is committed before calling the processor, so an attempt in flight is visible to getPaymentStatus
- `authorizedAmountIsOrderTotal`: The authorized amount and currency are those of OrderCreated, that is Order.totalAmount and currency
- `authorizeBeforeCapture`: Funds are held at checkout (authorization) and moved only after fulfillment is scheduled (FulfillmentScheduled)
- `voidRatherThanRefund`: When the order cannot be fulfilled after authorization, the hold is voided, never captured and refunded
- `voidFailedToOps`: A refused void (PaymentVoidFailed) is left to ops, who release the hold by hand; the order is cancelled anyway
- `paymentByOrder`: Every command resolves the Payment by orderId; no event of another context carries a paymentId
- `paymentStartedOwnsEnd`: getPaymentStatus answers STARTED for any existing Payment, whatever its state: from then on the reservation timer does nothing

### Fulfillment Shipping

Used by [Place an order](#place-an-order). Source: [`arcadia-editions-modulith-api/fulfillment-shipping-domain-model.zdl`](arcadia-editions-modulith-api/fulfillment-shipping-domain-model.zdl).

Left out: `markReadyToShip`, `FulfillmentReadyToShip`.

#### Aggregate `Fulfillment`

Source: [`arcadia-editions-modulith-api/fulfillment-shipping-domain-model.zdl:26`](arcadia-editions-modulith-api/fulfillment-shipping-domain-model.zdl#L26).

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
classDiagram
    class Fulfillment {
        <<aggregate>>
        String fulfillmentId
        String orderId
        String customerId
        FulfillmentStatus status
        @json ShippingAddress shippingAddress
        @json FulfillmentItem[] items
        String carrierCode
        String trackingNumber
        Instant scheduledAt
        Instant readyAt
        Instant failedAt
        String failureReason
        Instant paymentCapturedAt
        Instant cancelledAt
        String cancellationReason
    }
    class ShippingAddress {
        <<embedded>>
        String name
        String line1
        String line2
        String city
        String region
        String postalCode
        String country
    }
    class FulfillmentItem {
        <<embedded>>
        String sku
        Integer quantity
    }
    class FulfillmentStatus {
        <<enumeration>>
        SCHEDULED = 1
        READY_TO_SHIP = 2
        FAILED = 3
        CANCELLED = 4
    }
    Fulfillment --> FulfillmentStatus : status
    Fulfillment *-- ShippingAddress : shippingAddress
    Fulfillment *-- "*" FulfillmentItem : items
    style Fulfillment fill:#fbd3ee,stroke:#333333,color:#111111
    style ShippingAddress fill:#ffffff,stroke:#333333,color:#111111
    style FulfillmentItem fill:#ffffff,stroke:#333333,color:#111111
    style FulfillmentStatus fill:#f2f2f2,stroke:#333333,color:#111111
```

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

<details>
<summary>Fields of Fulfillment (15)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `fulfillmentId` | `String` | yes |  |
| `orderId` | `String` | yes |  |
| `customerId` | `String` | yes |  |
| `status` | `FulfillmentStatus` | yes |  |
| `shippingAddress` | `ShippingAddress` | yes |  |
| `items` | `FulfillmentItem[]` | yes |  |
| `carrierCode` | `String` |  |  |
| `trackingNumber` | `String` |  |  |
| `scheduledAt` | `Instant` |  |  |
| `readyAt` | `Instant` |  |  |
| `failedAt` | `Instant` |  |  |
| `failureReason` | `String` |  |  |
| `paymentCapturedAt` | `Instant` |  | Set from PaymentCaptured; markReadyToShip requires it. |
| `cancelledAt` | `Instant` |  |  |
| `cancellationReason` | `String` |  |  |

`ShippingAddress`

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `name` | `String` | yes |  |
| `line1` | `String` | yes |  |
| `line2` | `String` |  |  |
| `city` | `String` | yes |  |
| `region` | `String` |  |  |
| `postalCode` | `String` | yes |  |
| `country` | `String` | yes |  |

`FulfillmentItem`

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `sku` | `String` | yes |  |
| `quantity` | `Integer` | yes |  |

`FulfillmentStatus`

| Value |
| --- |
| `SCHEDULED` |
| `READY_TO_SHIP` |
| `FAILED` |
| `CANCELLED` |

</details>

#### Commands

##### `scheduleFulfillment`

No-op, no event, when a Fulfillment exists for orderId (redelivery).

- Triggered by: event [`OrderConfirmed`](#orderconfirmed), in [Orders Checkout](#orders-checkout)
- Emits: [`FulfillmentScheduled`](#fulfillmentscheduled) or [`FulfillmentFailed`](#fulfillmentfailed)
- Output: [`Fulfillment`](#aggregate-fulfillment)
- Source: [`arcadia-editions-modulith-api/fulfillment-shipping-domain-model.zdl:114`](arcadia-editions-modulith-api/fulfillment-shipping-domain-model.zdl#L114)

<details>
<summary>Diagram of scheduleFulfillment</summary>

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
classDiagram
    direction LR
    class input["ScheduleFulfillmentInput"]
    class input {
        <<input>>
        orderId String
        customerId String
        shippingAddress ShippingAddressInput
        items FulfillmentItemInput#91;#93;
    }
    class service["FulfillmentShippingService"]
    class service {
        <<service>>
        @listener#40;zdl: OrdersCheckoutZdl, event: OrderConfirmed#41;
        @transition#40;to: #91;SCHEDULED, FAILED#93;#41;
        scheduleFulfillment(ScheduleFulfillmentInput) Fulfillment
    }
    class output["Fulfillment"]
    class output {
        <<output>>
        fulfillmentId String
        orderId String
        customerId String
        status FulfillmentStatus
        shippingAddress ShippingAddress
        items FulfillmentItem#91;#93;
        carrierCode String
        trackingNumber String
        scheduledAt Instant
        readyAt Instant
        failedAt Instant
        failureReason String
        paymentCapturedAt Instant
        cancelledAt Instant
        cancellationReason String
    }
    class event_0["FulfillmentScheduled"]
    class event_0 {
        <<event>>
        fulfillmentId String
        orderId String
        customerId String
        scheduledAt Instant
    }
    class event_1["FulfillmentFailed"]
    class event_1 {
        <<event>>
        fulfillmentId String
        orderId String
        customerId String
        reason String
        failedAt Instant
    }
    class type_4["ShippingAddressInput"]
    class type_4 {
        <<input>>
        name String
        line1 String
        line2 String
        city String
        region String
        postalCode String
        country String
    }
    class type_5["FulfillmentItemInput"]
    class type_5 {
        <<input>>
        sku String
        quantity Integer
    }
    class type_6["FulfillmentStatus"]
    class type_6 {
        <<enumeration>>
        SCHEDULED
        READY_TO_SHIP
        FAILED
        CANCELLED
    }
    class type_7["ShippingAddress"]
    class type_7 {
        <<embedded>>
        name String
        line1 String
        line2 String
        city String
        region String
        postalCode String
        country String
    }
    class type_8["FulfillmentItem"]
    class type_8 {
        <<embedded>>
        sku String
        quantity Integer
    }
    input --> service
    service --> output : returns
    service --> event_0 : publishes
    service --> event_1 : publishes
    type_4 <-- input : shippingAddress
    type_5 "*" <-- input : items
    output --> type_6 : status
    output --> type_7 : shippingAddress
    output --> "*" type_8 : items
    style input fill:#dcfce7,stroke:#15803d,color:#111111
    style service fill:#dbeafe,stroke:#1d4ed8,color:#111111
    style output fill:#ffffff,stroke:#333333,color:#111111
    style event_0 fill:#ffedd5,stroke:#c2410c,color:#111111
    style event_1 fill:#ffedd5,stroke:#c2410c,color:#111111
    style type_4 fill:#ffffff,stroke:#333333,color:#111111
    style type_5 fill:#ffffff,stroke:#333333,color:#111111
    style type_6 fill:#f2f2f2,stroke:#333333,color:#111111
    style type_7 fill:#ffffff,stroke:#333333,color:#111111
    style type_8 fill:#ffffff,stroke:#333333,color:#111111
```

</details>

<details>
<summary>Input ScheduleFulfillmentInput (4)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` | yes |  |
| `customerId` | `String` | yes |  |
| `shippingAddress` | `ShippingAddressInput` | yes |  |
| `items` | `FulfillmentItemInput[]` | yes |  |

`ShippingAddressInput`

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `name` | `String` | yes |  |
| `line1` | `String` | yes |  |
| `line2` | `String` |  |  |
| `city` | `String` | yes |  |
| `region` | `String` |  |  |
| `postalCode` | `String` | yes |  |
| `country` | `String` | yes |  |

`FulfillmentItemInput`

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `sku` | `String` | yes |  |
| `quantity` | `Integer` | yes |  |

</details>

##### `recordPaymentCaptured`

Money moved: the warehouse may now prepare the parcel. Sets paymentCapturedAt; no state change,
no event. No-op when there is no Fulfillment, it is not SCHEDULED, or paymentCapturedAt is set.

- Triggered by: event [`PaymentCaptured`](#paymentcaptured), in [Payments Processing](#payments-processing)
- Output: [`Fulfillment`](#aggregate-fulfillment) (optional)
- Source: [`arcadia-editions-modulith-api/fulfillment-shipping-domain-model.zdl:121`](arcadia-editions-modulith-api/fulfillment-shipping-domain-model.zdl#L121)

<details>
<summary>Diagram of recordPaymentCaptured</summary>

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
classDiagram
    direction LR
    class input["RecordPaymentCapturedInput"]
    class input {
        <<input>>
        orderId String
        capturedAt Instant
    }
    class service["FulfillmentShippingService"]
    class service {
        <<service>>
        @listener#40;zdl: PaymentsProcessingZdl, event: PaymentCaptured#41;
        recordPaymentCaptured(RecordPaymentCapturedInput) Fulfillment?
    }
    class output["Fulfillment"]
    class output {
        <<output>>
        fulfillmentId String
        orderId String
        customerId String
        status FulfillmentStatus
        shippingAddress ShippingAddress
        items FulfillmentItem#91;#93;
        carrierCode String
        trackingNumber String
        scheduledAt Instant
        readyAt Instant
        failedAt Instant
        failureReason String
        paymentCapturedAt Instant
        cancelledAt Instant
        cancellationReason String
    }
    class type_2["FulfillmentStatus"]
    class type_2 {
        <<enumeration>>
        SCHEDULED
        READY_TO_SHIP
        FAILED
        CANCELLED
    }
    class type_3["ShippingAddress"]
    class type_3 {
        <<embedded>>
        name String
        line1 String
        line2 String
        city String
        region String
        postalCode String
        country String
    }
    class type_4["FulfillmentItem"]
    class type_4 {
        <<embedded>>
        sku String
        quantity Integer
    }
    input --> service
    service --> output : returns
    output --> type_2 : status
    output --> type_3 : shippingAddress
    output --> "*" type_4 : items
    style input fill:#dcfce7,stroke:#15803d,color:#111111
    style service fill:#dbeafe,stroke:#1d4ed8,color:#111111
    style output fill:#ffffff,stroke:#333333,color:#111111
    style type_2 fill:#f2f2f2,stroke:#333333,color:#111111
    style type_3 fill:#ffffff,stroke:#333333,color:#111111
    style type_4 fill:#ffffff,stroke:#333333,color:#111111
```

</details>

<details>
<summary>Input RecordPaymentCapturedInput (2)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` | yes |  |
| `capturedAt` | `Instant` | yes | PaymentCaptured.capturedAt |

</details>

##### `cancelFulfillment`

No-op, no event, when there is no Fulfillment for orderId or it is FAILED or CANCELLED.

- Triggered by: event [`OrderCancelled`](#ordercancelled), in [Orders Checkout](#orders-checkout)
- Emits: [`FulfillmentCancelled`](#fulfillmentcancelled)
- Output: [`Fulfillment`](#aggregate-fulfillment) (optional)
- Source: [`arcadia-editions-modulith-api/fulfillment-shipping-domain-model.zdl:130`](arcadia-editions-modulith-api/fulfillment-shipping-domain-model.zdl#L130)

<details>
<summary>Diagram of cancelFulfillment</summary>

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
classDiagram
    direction LR
    class input["CancelFulfillmentInput"]
    class input {
        <<input>>
        orderId String
        reason String
    }
    class service["FulfillmentShippingService"]
    class service {
        <<service>>
        @listener#40;zdl: OrdersCheckoutZdl, event: OrderCancelled#41;
        @transition#40;from: #91;SCHEDULED, READY_TO_SHIP#93;, to: CANCELLED#41;
        cancelFulfillment(CancelFulfillmentInput) Fulfillment?
    }
    class output["Fulfillment"]
    class output {
        <<output>>
        fulfillmentId String
        orderId String
        customerId String
        status FulfillmentStatus
        shippingAddress ShippingAddress
        items FulfillmentItem#91;#93;
        carrierCode String
        trackingNumber String
        scheduledAt Instant
        readyAt Instant
        failedAt Instant
        failureReason String
        paymentCapturedAt Instant
        cancelledAt Instant
        cancellationReason String
    }
    class event_0["FulfillmentCancelled"]
    class event_0 {
        <<event>>
        fulfillmentId String
        orderId String
        customerId String
        reason String
        cancelledAt Instant
    }
    class type_3["FulfillmentStatus"]
    class type_3 {
        <<enumeration>>
        SCHEDULED
        READY_TO_SHIP
        FAILED
        CANCELLED
    }
    class type_4["ShippingAddress"]
    class type_4 {
        <<embedded>>
        name String
        line1 String
        line2 String
        city String
        region String
        postalCode String
        country String
    }
    class type_5["FulfillmentItem"]
    class type_5 {
        <<embedded>>
        sku String
        quantity Integer
    }
    input --> service
    service --> output : returns
    service --> event_0 : publishes
    output --> type_3 : status
    output --> type_4 : shippingAddress
    output --> "*" type_5 : items
    style input fill:#dcfce7,stroke:#15803d,color:#111111
    style service fill:#dbeafe,stroke:#1d4ed8,color:#111111
    style output fill:#ffffff,stroke:#333333,color:#111111
    style event_0 fill:#ffedd5,stroke:#c2410c,color:#111111
    style type_3 fill:#f2f2f2,stroke:#333333,color:#111111
    style type_4 fill:#ffffff,stroke:#333333,color:#111111
    style type_5 fill:#ffffff,stroke:#333333,color:#111111
```

</details>

<details>
<summary>Input CancelFulfillmentInput (2)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` | yes |  |
| `reason` | `String` | yes | OrderCancelled.reason |

</details>

#### Events

##### `FulfillmentScheduled`

- Emitted by: [`scheduleFulfillment`](#schedulefulfillment)
- Source: [`arcadia-editions-modulith-api/fulfillment-shipping-domain-model.zdl:141`](arcadia-editions-modulith-api/fulfillment-shipping-domain-model.zdl#L141)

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
classDiagram
    class FulfillmentScheduled {
        <<event>>
        String fulfillmentId
        String orderId
        String customerId
        Instant scheduledAt
    }
    style FulfillmentScheduled fill:#ffe0bf,stroke:#333333,color:#111111
```

<details>
<summary>Fields of FulfillmentScheduled (4)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `fulfillmentId` | `String` |  |  |
| `orderId` | `String` |  |  |
| `customerId` | `String` |  |  |
| `scheduledAt` | `Instant` |  |  |

</details>

##### `FulfillmentFailed`

- Emitted by: [`scheduleFulfillment`](#schedulefulfillment)
- Source: [`arcadia-editions-modulith-api/fulfillment-shipping-domain-model.zdl:149`](arcadia-editions-modulith-api/fulfillment-shipping-domain-model.zdl#L149)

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
classDiagram
    class FulfillmentFailed {
        <<event>>
        String fulfillmentId
        String orderId
        String customerId
        String reason
        Instant failedAt
    }
    style FulfillmentFailed fill:#ffe0bf,stroke:#333333,color:#111111
```

<details>
<summary>Fields of FulfillmentFailed (5)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `fulfillmentId` | `String` |  |  |
| `orderId` | `String` |  |  |
| `customerId` | `String` |  |  |
| `reason` | `String` |  |  |
| `failedAt` | `Instant` |  |  |

</details>

##### `FulfillmentCancelled`

Published for the warehouse; no step of place-order-flow consumes it.

- Emitted by: [`cancelFulfillment`](#cancelfulfillment)
- Source: [`arcadia-editions-modulith-api/fulfillment-shipping-domain-model.zdl:169`](arcadia-editions-modulith-api/fulfillment-shipping-domain-model.zdl#L169)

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
classDiagram
    class FulfillmentCancelled {
        <<event>>
        String fulfillmentId
        String orderId
        String customerId
        String reason
        Instant cancelledAt
    }
    style FulfillmentCancelled fill:#ffe0bf,stroke:#333333,color:#111111
```

<details>
<summary>Fields of FulfillmentCancelled (5)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `fulfillmentId` | `String` |  |  |
| `orderId` | `String` |  |  |
| `customerId` | `String` |  |  |
| `reason` | `String` |  |  |
| `cancelledAt` | `Instant` |  |  |

</details>

#### Rules

- `oneFulfillmentPerOrder`: At most one Fulfillment per order
- `readyRequiresCapture`: A Fulfillment is READY_TO_SHIP only if paymentCapturedAt is set: nothing ships before money moves
- `terminalStates`: FAILED and CANCELLED are terminal
- `failureData`: failedAt and failureReason are set if and only if the Fulfillment is FAILED
- `cancellationData`: cancelledAt and cancellationReason are set if and only if the Fulfillment is CANCELLED
- `readyHasTracking`: A READY_TO_SHIP Fulfillment has carrierCode, trackingNumber and readyAt
- `contentsFixed`: items and shippingAddress never change after scheduling
- `paymentCapturedRecordedOnce`: paymentCapturedAt is set once, only while SCHEDULED, and never cleared
- `scheduleOnlyConfirmedOrders`: A Fulfillment is scheduled only for a CONFIRMED order (OrderConfirmed)
- `contentsFromOrder`: items and shippingAddress are those of the confirmed Order
- `cancelFollowsOrder`: A cancelled order stops its Fulfillment: SCHEDULED or READY_TO_SHIP becomes CANCELLED and the warehouse is told (FulfillmentCancelled)
- `failureVoidsPayment`: A Fulfillment that cannot be scheduled (FulfillmentFailed) makes payments void the authorization

### Notifications Consumer

Used by [Place an order](#place-an-order). Source: [`arcadia-editions-modulith-api/notifications-consumer-domain-model.zdl`](arcadia-editions-modulith-api/notifications-consumer-domain-model.zdl).

#### Aggregate `Notification`

Source: [`arcadia-editions-modulith-api/notifications-consumer-domain-model.zdl:26`](arcadia-editions-modulith-api/notifications-consumer-domain-model.zdl#L26).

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
classDiagram
    class Notification {
        <<aggregate>>
        String notificationId
        String customerId
        String orderId
        String[] skus
        NotificationType type
        NotificationChannel channel
        NotificationStatus status
        String subject
        String body
        String recipient
        Instant createdAt
        Instant sentAt
        Instant failedAt
        String failureReason
    }
    class NotificationType {
        <<enumeration>>
        ORDER_CONFIRMATION = 1
        STOCK_UNAVAILABLE = 2
        ORDER_CANCELLED = 3
    }
    class NotificationChannel {
        <<enumeration>>
        EMAIL = 1
        SMS = 2
        PUSH = 3
    }
    class NotificationStatus {
        <<enumeration>>
        PENDING = 1
        SENT = 2
        FAILED = 3
    }
    Notification --> NotificationType : type
    Notification --> NotificationChannel : channel
    Notification --> NotificationStatus : status
    style Notification fill:#fbd3ee,stroke:#333333,color:#111111
    style NotificationType fill:#f2f2f2,stroke:#333333,color:#111111
    style NotificationChannel fill:#f2f2f2,stroke:#333333,color:#111111
    style NotificationStatus fill:#f2f2f2,stroke:#333333,color:#111111
```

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

<details>
<summary>Fields of Notification (14)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `notificationId` | `String` | yes |  |
| `customerId` | `String` | yes |  |
| `orderId` | `String` |  |  |
| `skus` | `String[]` |  |  |
| `type` | `NotificationType` | yes |  |
| `channel` | `NotificationChannel` | yes |  |
| `status` | `NotificationStatus` | yes |  |
| `subject` | `String` | yes |  |
| `body` | `String` | yes |  |
| `recipient` | `String` | yes |  |
| `createdAt` | `Instant` | yes |  |
| `sentAt` | `Instant` |  |  |
| `failedAt` | `Instant` |  |  |
| `failureReason` | `String` |  |  |

`NotificationType`

| Value |
| --- |
| `ORDER_CONFIRMATION` |
| `STOCK_UNAVAILABLE` |
| `ORDER_CANCELLED` |

`NotificationChannel`

| Value |
| --- |
| `EMAIL` |
| `SMS` |
| `PUSH` |

`NotificationStatus`

| Value |
| --- |
| `PENDING` |
| `SENT` |
| `FAILED` |

</details>

#### Commands

##### `sendOrderConfirmation`

- Triggered by: event [`PaymentCaptured`](#paymentcaptured), in [Payments Processing](#payments-processing)
- Emits: [`OrderConfirmationSent`](#orderconfirmationsent) or [`NotificationDeliveryFailed`](#notificationdeliveryfailed)
- Output: [`Notification`](#aggregate-notification)
- Source: [`arcadia-editions-modulith-api/notifications-consumer-domain-model.zdl:100`](arcadia-editions-modulith-api/notifications-consumer-domain-model.zdl#L100)

<details>
<summary>Diagram of sendOrderConfirmation</summary>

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
classDiagram
    direction LR
    class input["SendOrderConfirmationInput"]
    class input {
        <<input>>
        orderId String
        customerId String
        customerEmail String
    }
    class service["NotificationsConsumerService"]
    class service {
        <<service>>
        @listener#40;zdl: PaymentsProcessingZdl, event: PaymentCaptured#41;
        @transition#40;to: #91;SENT, FAILED#93;#41;
        sendOrderConfirmation(SendOrderConfirmationInput) Notification
    }
    class output["Notification"]
    class output {
        <<output>>
        notificationId String
        customerId String
        orderId String
        skus String#91;#93;
        type NotificationType
        channel NotificationChannel
        status NotificationStatus
        subject String
        body String
        recipient String
        createdAt Instant
        sentAt Instant
        failedAt Instant
        failureReason String
    }
    class event_0["OrderConfirmationSent"]
    class event_0 {
        <<event>>
        notificationId String
        orderId String
        customerId String
        channel NotificationChannel
        recipient String
        sentAt Instant
    }
    class event_1["NotificationDeliveryFailed"]
    class event_1 {
        <<event>>
        notificationId String
        orderId String
        customerId String
        skus String#91;#93;
        type NotificationType
        channel NotificationChannel
        recipient String
        reason String
        failedAt Instant
    }
    class type_4["NotificationType"]
    class type_4 {
        <<enumeration>>
        ORDER_CONFIRMATION
        STOCK_UNAVAILABLE
        ORDER_CANCELLED
    }
    class type_5["NotificationChannel"]
    class type_5 {
        <<enumeration>>
        EMAIL
        SMS
        PUSH
    }
    class type_6["NotificationStatus"]
    class type_6 {
        <<enumeration>>
        PENDING
        SENT
        FAILED
    }
    input --> service
    service --> output : returns
    service --> event_0 : publishes
    service --> event_1 : publishes
    output --> type_6 : status
    output --> type_4 : type
    output --> type_5 : channel
    event_0 --> type_5 : channel
    event_1 --> type_4 : type
    event_1 --> type_5 : channel
    style input fill:#dcfce7,stroke:#15803d,color:#111111
    style service fill:#dbeafe,stroke:#1d4ed8,color:#111111
    style output fill:#ffffff,stroke:#333333,color:#111111
    style event_0 fill:#ffedd5,stroke:#c2410c,color:#111111
    style event_1 fill:#ffedd5,stroke:#c2410c,color:#111111
    style type_4 fill:#f2f2f2,stroke:#333333,color:#111111
    style type_5 fill:#f2f2f2,stroke:#333333,color:#111111
    style type_6 fill:#f2f2f2,stroke:#333333,color:#111111
```

</details>

<details>
<summary>Input SendOrderConfirmationInput (3)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` | yes |  |
| `customerId` | `String` | yes |  |
| `customerEmail` | `String` | yes |  |

</details>

##### `sendStockUnavailableNotification`

- Triggered by: event [`StockUnavailable`](#stockunavailable), in [Orders Checkout](#orders-checkout)
- Emits: [`StockUnavailableNotificationSent`](#stockunavailablenotificationsent) or [`NotificationDeliveryFailed`](#notificationdeliveryfailed)
- Output: [`Notification`](#aggregate-notification)
- Source: [`arcadia-editions-modulith-api/notifications-consumer-domain-model.zdl:104`](arcadia-editions-modulith-api/notifications-consumer-domain-model.zdl#L104)

<details>
<summary>Diagram of sendStockUnavailableNotification</summary>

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
classDiagram
    direction LR
    class input["SendStockUnavailableNotificationInput"]
    class input {
        <<input>>
        orderId String
        customerId String
        customerEmail String
        unavailableItems StockUnavailableItemInput#91;#93;
    }
    class service["NotificationsConsumerService"]
    class service {
        <<service>>
        @listener#40;zdl: OrdersCheckoutZdl, event: StockUnavailable#41;
        @transition#40;to: #91;SENT, FAILED#93;#41;
        sendStockUnavailableNotification(SendStockUnavailableNotificationInput) Notification
    }
    class output["Notification"]
    class output {
        <<output>>
        notificationId String
        customerId String
        orderId String
        skus String#91;#93;
        type NotificationType
        channel NotificationChannel
        status NotificationStatus
        subject String
        body String
        recipient String
        createdAt Instant
        sentAt Instant
        failedAt Instant
        failureReason String
    }
    class event_0["StockUnavailableNotificationSent"]
    class event_0 {
        <<event>>
        notificationId String
        orderId String
        customerId String
        skus String#91;#93;
        channel NotificationChannel
        recipient String
        sentAt Instant
    }
    class event_1["NotificationDeliveryFailed"]
    class event_1 {
        <<event>>
        notificationId String
        orderId String
        customerId String
        skus String#91;#93;
        type NotificationType
        channel NotificationChannel
        recipient String
        reason String
        failedAt Instant
    }
    class type_4["StockUnavailableItemInput"]
    class type_4 {
        <<embedded>>
        sku String
        requestedQuantity Integer
        availableQuantity Integer
    }
    class type_5["NotificationType"]
    class type_5 {
        <<enumeration>>
        ORDER_CONFIRMATION
        STOCK_UNAVAILABLE
        ORDER_CANCELLED
    }
    class type_6["NotificationChannel"]
    class type_6 {
        <<enumeration>>
        EMAIL
        SMS
        PUSH
    }
    class type_7["NotificationStatus"]
    class type_7 {
        <<enumeration>>
        PENDING
        SENT
        FAILED
    }
    input --> service
    service --> output : returns
    service --> event_0 : publishes
    service --> event_1 : publishes
    type_4 "*" <-- input : unavailableItems
    output --> type_7 : status
    output --> type_5 : type
    output --> type_6 : channel
    event_0 --> type_6 : channel
    event_1 --> type_5 : type
    event_1 --> type_6 : channel
    style input fill:#dcfce7,stroke:#15803d,color:#111111
    style service fill:#dbeafe,stroke:#1d4ed8,color:#111111
    style output fill:#ffffff,stroke:#333333,color:#111111
    style event_0 fill:#ffedd5,stroke:#c2410c,color:#111111
    style event_1 fill:#ffedd5,stroke:#c2410c,color:#111111
    style type_4 fill:#ffffff,stroke:#333333,color:#111111
    style type_5 fill:#f2f2f2,stroke:#333333,color:#111111
    style type_6 fill:#f2f2f2,stroke:#333333,color:#111111
    style type_7 fill:#f2f2f2,stroke:#333333,color:#111111
```

</details>

<details>
<summary>Input SendStockUnavailableNotificationInput (4)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` | yes |  |
| `customerId` | `String` | yes |  |
| `customerEmail` | `String` | yes |  |
| `unavailableItems` | `StockUnavailableItemInput[]` | yes |  |

`StockUnavailableItemInput`

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `sku` | `String` | yes |  |
| `requestedQuantity` | `Integer` |  |  |
| `availableQuantity` | `Integer` |  |  |

</details>

##### `sendOrderCancelledNotification`

- Triggered by: event [`OrderCancelled`](#ordercancelled), in [Orders Checkout](#orders-checkout)
- Emits: [`OrderCancelledNotificationSent`](#ordercancellednotificationsent) or [`NotificationDeliveryFailed`](#notificationdeliveryfailed)
- Output: [`Notification`](#aggregate-notification)
- Source: [`arcadia-editions-modulith-api/notifications-consumer-domain-model.zdl:108`](arcadia-editions-modulith-api/notifications-consumer-domain-model.zdl#L108)

<details>
<summary>Diagram of sendOrderCancelledNotification</summary>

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
classDiagram
    direction LR
    class input["SendOrderCancelledNotificationInput"]
    class input {
        <<input>>
        orderId String
        customerId String
        reason String
        customerEmail String
    }
    class service["NotificationsConsumerService"]
    class service {
        <<service>>
        @listener#40;zdl: OrdersCheckoutZdl, event: OrderCancelled#41;
        @transition#40;to: #91;SENT, FAILED#93;#41;
        sendOrderCancelledNotification(SendOrderCancelledNotificationInput) Notification
    }
    class output["Notification"]
    class output {
        <<output>>
        notificationId String
        customerId String
        orderId String
        skus String#91;#93;
        type NotificationType
        channel NotificationChannel
        status NotificationStatus
        subject String
        body String
        recipient String
        createdAt Instant
        sentAt Instant
        failedAt Instant
        failureReason String
    }
    class event_0["OrderCancelledNotificationSent"]
    class event_0 {
        <<event>>
        notificationId String
        orderId String
        customerId String
        reason String
        channel NotificationChannel
        recipient String
        sentAt Instant
    }
    class event_1["NotificationDeliveryFailed"]
    class event_1 {
        <<event>>
        notificationId String
        orderId String
        customerId String
        skus String#91;#93;
        type NotificationType
        channel NotificationChannel
        recipient String
        reason String
        failedAt Instant
    }
    class type_4["NotificationType"]
    class type_4 {
        <<enumeration>>
        ORDER_CONFIRMATION
        STOCK_UNAVAILABLE
        ORDER_CANCELLED
    }
    class type_5["NotificationChannel"]
    class type_5 {
        <<enumeration>>
        EMAIL
        SMS
        PUSH
    }
    class type_6["NotificationStatus"]
    class type_6 {
        <<enumeration>>
        PENDING
        SENT
        FAILED
    }
    input --> service
    service --> output : returns
    service --> event_0 : publishes
    service --> event_1 : publishes
    output --> type_6 : status
    output --> type_4 : type
    output --> type_5 : channel
    event_0 --> type_5 : channel
    event_1 --> type_4 : type
    event_1 --> type_5 : channel
    style input fill:#dcfce7,stroke:#15803d,color:#111111
    style service fill:#dbeafe,stroke:#1d4ed8,color:#111111
    style output fill:#ffffff,stroke:#333333,color:#111111
    style event_0 fill:#ffedd5,stroke:#c2410c,color:#111111
    style event_1 fill:#ffedd5,stroke:#c2410c,color:#111111
    style type_4 fill:#f2f2f2,stroke:#333333,color:#111111
    style type_5 fill:#f2f2f2,stroke:#333333,color:#111111
    style type_6 fill:#f2f2f2,stroke:#333333,color:#111111
```

</details>

<details>
<summary>Input SendOrderCancelledNotificationInput (4)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `orderId` | `String` | yes |  |
| `customerId` | `String` | yes |  |
| `reason` | `String` | yes |  |
| `customerEmail` | `String` | yes |  |

</details>

#### Events

##### `OrderConfirmationSent`

- Emitted by: [`sendOrderConfirmation`](#sendorderconfirmation)
- Source: [`arcadia-editions-modulith-api/notifications-consumer-domain-model.zdl:120`](arcadia-editions-modulith-api/notifications-consumer-domain-model.zdl#L120)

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
classDiagram
    class OrderConfirmationSent {
        <<event>>
        String notificationId
        String orderId
        String customerId
        NotificationChannel channel
        String recipient
        Instant sentAt
    }
    class NotificationChannel {
        <<enumeration>>
        EMAIL
        SMS
        PUSH
    }
    OrderConfirmationSent --> NotificationChannel : channel
    style OrderConfirmationSent fill:#ffe0bf,stroke:#333333,color:#111111
    style NotificationChannel fill:#f2f2f2,stroke:#333333,color:#111111
```

<details>
<summary>Fields of OrderConfirmationSent (6)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `notificationId` | `String` |  |  |
| `orderId` | `String` |  |  |
| `customerId` | `String` |  |  |
| `channel` | `NotificationChannel` |  |  |
| `recipient` | `String` |  |  |
| `sentAt` | `Instant` |  |  |

`NotificationChannel`

| Value |
| --- |
| `EMAIL` |
| `SMS` |
| `PUSH` |

</details>

##### `NotificationDeliveryFailed`

Ends place-order-flow as notificationFailed; `type` tells which business outcome the customer was not told.

- Emitted by: [`sendOrderConfirmation`](#sendorderconfirmation), [`sendStockUnavailableNotification`](#sendstockunavailablenotification), [`sendOrderCancelledNotification`](#sendordercancellednotification)
- Source: [`arcadia-editions-modulith-api/notifications-consumer-domain-model.zdl:153`](arcadia-editions-modulith-api/notifications-consumer-domain-model.zdl#L153)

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
classDiagram
    class NotificationDeliveryFailed {
        <<event>>
        String notificationId
        String orderId
        String customerId
        String[] skus
        NotificationType type
        NotificationChannel channel
        String recipient
        String reason
        Instant failedAt
    }
    class NotificationType {
        <<enumeration>>
        ORDER_CONFIRMATION
        STOCK_UNAVAILABLE
        ORDER_CANCELLED
    }
    class NotificationChannel {
        <<enumeration>>
        EMAIL
        SMS
        PUSH
    }
    NotificationDeliveryFailed --> NotificationType : type
    NotificationDeliveryFailed --> NotificationChannel : channel
    style NotificationDeliveryFailed fill:#ffe0bf,stroke:#333333,color:#111111
    style NotificationType fill:#f2f2f2,stroke:#333333,color:#111111
    style NotificationChannel fill:#f2f2f2,stroke:#333333,color:#111111
```

<details>
<summary>Fields of NotificationDeliveryFailed (9)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `notificationId` | `String` |  |  |
| `orderId` | `String` |  |  |
| `customerId` | `String` |  |  |
| `skus` | `String[]` |  |  |
| `type` | `NotificationType` |  |  |
| `channel` | `NotificationChannel` |  |  |
| `recipient` | `String` |  |  |
| `reason` | `String` |  |  |
| `failedAt` | `Instant` |  |  |

`NotificationType`

| Value |
| --- |
| `ORDER_CONFIRMATION` |
| `STOCK_UNAVAILABLE` |
| `ORDER_CANCELLED` |

`NotificationChannel`

| Value |
| --- |
| `EMAIL` |
| `SMS` |
| `PUSH` |

</details>

##### `StockUnavailableNotificationSent`

- Emitted by: [`sendStockUnavailableNotification`](#sendstockunavailablenotification)
- Source: [`arcadia-editions-modulith-api/notifications-consumer-domain-model.zdl:130`](arcadia-editions-modulith-api/notifications-consumer-domain-model.zdl#L130)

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
classDiagram
    class StockUnavailableNotificationSent {
        <<event>>
        String notificationId
        String orderId
        String customerId
        String[] skus
        NotificationChannel channel
        String recipient
        Instant sentAt
    }
    class NotificationChannel {
        <<enumeration>>
        EMAIL
        SMS
        PUSH
    }
    StockUnavailableNotificationSent --> NotificationChannel : channel
    style StockUnavailableNotificationSent fill:#ffe0bf,stroke:#333333,color:#111111
    style NotificationChannel fill:#f2f2f2,stroke:#333333,color:#111111
```

<details>
<summary>Fields of StockUnavailableNotificationSent (7)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `notificationId` | `String` |  |  |
| `orderId` | `String` |  |  |
| `customerId` | `String` |  |  |
| `skus` | `String[]` |  |  |
| `channel` | `NotificationChannel` |  |  |
| `recipient` | `String` |  |  |
| `sentAt` | `Instant` |  |  |

`NotificationChannel`

| Value |
| --- |
| `EMAIL` |
| `SMS` |
| `PUSH` |

</details>

##### `OrderCancelledNotificationSent`

- Emitted by: [`sendOrderCancelledNotification`](#sendordercancellednotification)
- Source: [`arcadia-editions-modulith-api/notifications-consumer-domain-model.zdl:141`](arcadia-editions-modulith-api/notifications-consumer-domain-model.zdl#L141)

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
classDiagram
    class OrderCancelledNotificationSent {
        <<event>>
        String notificationId
        String orderId
        String customerId
        String reason
        NotificationChannel channel
        String recipient
        Instant sentAt
    }
    class NotificationChannel {
        <<enumeration>>
        EMAIL
        SMS
        PUSH
    }
    OrderCancelledNotificationSent --> NotificationChannel : channel
    style OrderCancelledNotificationSent fill:#ffe0bf,stroke:#333333,color:#111111
    style NotificationChannel fill:#f2f2f2,stroke:#333333,color:#111111
```

<details>
<summary>Fields of OrderCancelledNotificationSent (7)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `notificationId` | `String` |  |  |
| `orderId` | `String` |  |  |
| `customerId` | `String` |  |  |
| `reason` | `String` |  |  |
| `channel` | `NotificationChannel` |  |  |
| `recipient` | `String` |  |  |
| `sentAt` | `Instant` |  |  |

`NotificationChannel`

| Value |
| --- |
| `EMAIL` |
| `SMS` |
| `PUSH` |

</details>

#### Rules

- `terminalStates`: SENT and FAILED are terminal: a Notification is never sent again
- `sentData`: sentAt is set if and only if the Notification is SENT
- `failureData`: failedAt and failureReason are set if and only if the Notification is FAILED
- `contentFixed`: recipient, subject and body never change after creation
- `orderBound`: ORDER_CONFIRMATION and ORDER_CANCELLED notifications always carry orderId
- `unavailableSkus`: A STOCK_UNAVAILABLE notification lists at least one sku
- `onePerOrderAndType`: At most one Notification per (orderId, type): a redelivered event does not notify twice
- `confirmationOnlyAfterCapture`: The order confirmation is sent only after the payment is captured (PaymentCaptured), never at authorization
- `recipientIsCustomer`: The recipient of every notification is the customerEmail given at checkout
- `cancellationTellsWhy`: An order cancelled notification says why the order was cancelled
- `voidFailedWarnsHold`: When the reason is PAYMENT_VOID_FAILED, the cancellation message says the hold may still show until it is released
- `failureNamesOutcome`: NotificationDeliveryFailed.type says which business outcome the customer was not told

### Product Catalog

Used by [Put a product on sale](#put-a-product-on-sale). Source: [`arcadia-editions-modulith-api/catalog-products-domain-model.zdl`](arcadia-editions-modulith-api/catalog-products-domain-model.zdl).

Left out: `createProduct`, `updateProduct`, `retireProduct`, `ProductRetired`.

#### APIs

| Operation | Command |
| --- | --- |
| `POST /products/{id}/publish` | [`publishProduct`](#publishproduct) |

#### Aggregate `Product`

Source: [`arcadia-editions-modulith-api/catalog-products-domain-model.zdl:21`](arcadia-editions-modulith-api/catalog-products-domain-model.zdl#L21).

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
classDiagram
    class Product {
        <<aggregate>>
        String sku
        String name
        String description
        BigDecimal price
        String currency
        Integer editionSize
        InventoryTrackingMode trackingMode
        Instant launchAt
        ProductStatus status
    }
    class InventoryTrackingMode {
        <<enumeration>>
        QUANTITY = 1
        SERIALIZED = 2
    }
    class ProductStatus {
        <<enumeration>>
        DRAFT = 1
        PUBLISHED = 2
        RETIRED = 3
    }
    Product --> InventoryTrackingMode : trackingMode
    Product --> ProductStatus : status
    style Product fill:#fbd3ee,stroke:#333333,color:#111111
    style InventoryTrackingMode fill:#f2f2f2,stroke:#333333,color:#111111
    style ProductStatus fill:#f2f2f2,stroke:#333333,color:#111111
```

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

<details>
<summary>Fields of Product (9)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `sku` | `String` | yes |  |
| `name` | `String` | yes |  |
| `description` | `String` |  |  |
| `price` | `BigDecimal` | yes |  |
| `currency` | `String` | yes |  |
| `editionSize` | `Integer` | yes |  |
| `trackingMode` | `InventoryTrackingMode` | yes |  |
| `launchAt` | `Instant` |  |  |
| `status` | `ProductStatus` | yes |  |

`InventoryTrackingMode`

| Value |
| --- |
| `QUANTITY` |
| `SERIALIZED` |

`ProductStatus`

| Value |
| --- |
| `DRAFT` |
| `PUBLISHED` |
| `RETIRED` |

</details>

#### Commands

##### `publishProduct`

- Triggered by: `POST /products/{id}/publish`
- Emits: [`ProductPublished`](#productpublished)
- Input: `id`
- Output: [`Product`](#aggregate-product)
- Source: [`arcadia-editions-modulith-api/catalog-products-domain-model.zdl:90`](arcadia-editions-modulith-api/catalog-products-domain-model.zdl#L90)

<details>
<summary>Diagram of publishProduct</summary>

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
classDiagram
    direction LR
    class service["ProductCatalogService"]
    class service {
        <<service>>
        @post#40;"/#123;id#125;/publish"#41;
        @transition#40;from: DRAFT, to: PUBLISHED#41;
        publishProduct(id) Product
    }
    class output["Product"]
    class output {
        <<output>>
        sku String
        name String
        description String
        price BigDecimal
        currency String
        editionSize Integer
        trackingMode InventoryTrackingMode
        launchAt Instant
        status ProductStatus
    }
    class event_0["ProductPublished"]
    class event_0 {
        <<event>>
        productId String
        sku String
        name String
        price BigDecimal
        currency String
        editionSize Integer
        trackingMode InventoryTrackingMode
        launchAt Instant
        publishedAt Instant
    }
    class type_2["InventoryTrackingMode"]
    class type_2 {
        <<enumeration>>
        QUANTITY
        SERIALIZED
    }
    class type_3["ProductStatus"]
    class type_3 {
        <<enumeration>>
        DRAFT
        PUBLISHED
        RETIRED
    }
    service --> output : returns
    service --> event_0 : publishes
    output --> type_3 : status
    output --> type_2 : trackingMode
    event_0 --> type_2 : trackingMode
    style service fill:#dbeafe,stroke:#1d4ed8,color:#111111
    style output fill:#ffffff,stroke:#333333,color:#111111
    style event_0 fill:#ffedd5,stroke:#c2410c,color:#111111
    style type_2 fill:#f2f2f2,stroke:#333333,color:#111111
    style type_3 fill:#f2f2f2,stroke:#333333,color:#111111
```

</details>

#### Events

##### `ProductPublished`

- Emitted by: [`publishProduct`](#publishproduct)
- Source: [`arcadia-editions-modulith-api/catalog-products-domain-model.zdl:103`](arcadia-editions-modulith-api/catalog-products-domain-model.zdl#L103)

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
classDiagram
    class ProductPublished {
        <<event>>
        String productId
        String sku
        String name
        BigDecimal price
        String currency
        Integer editionSize
        InventoryTrackingMode trackingMode
        Instant launchAt
        Instant publishedAt
    }
    class InventoryTrackingMode {
        <<enumeration>>
        QUANTITY
        SERIALIZED
    }
    ProductPublished --> InventoryTrackingMode : trackingMode
    style ProductPublished fill:#ffe0bf,stroke:#333333,color:#111111
    style InventoryTrackingMode fill:#f2f2f2,stroke:#333333,color:#111111
```

<details>
<summary>Fields of ProductPublished (9)</summary>

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `productId` | `String` |  |  |
| `sku` | `String` |  |  |
| `name` | `String` |  |  |
| `price` | `BigDecimal` |  |  |
| `currency` | `String` |  |  |
| `editionSize` | `Integer` |  |  |
| `trackingMode` | `InventoryTrackingMode` |  |  |
| `launchAt` | `Instant` |  |  |
| `publishedAt` | `Instant` |  |  |

`InventoryTrackingMode`

| Value |
| --- |
| `QUANTITY` |
| `SERIALIZED` |

</details>

#### Rules

- `positiveEditionSize`: editionSize is at least 1
- `nonNegativePrice`: price is not negative
- `identityFixed`: sku, editionSize and trackingMode never change after creation
- `retiredIsFinal`: RETIRED is terminal: a retired Product is never edited or published again
- `editUnpublishes`: Editing a PUBLISHED Product takes it back to DRAFT: it must be published again
- `onlyPublishedIsSold`: Only a PUBLISHED Product can be ordered; DRAFT and RETIRED products are not on sale
- `noSaleBeforeLaunch`: A Product with launchAt is not on sale before launchAt

## Glossary

| Term | Context | Description |
| --- | --- | --- |
| [`Fulfillment`](#aggregate-fulfillment) | Fulfillment Shipping |  |
| [`Notification`](#aggregate-notification) | Notifications Consumer |  |
| [`Order`](#aggregate-order) | Orders Checkout |  |
| [`Payment`](#aggregate-payment) | Payments Processing |  |
| [`Product`](#aggregate-product) | Product Catalog |  |
| [`StockReservation`](#aggregate-stockreservation) | Catalog Inventory |  |
