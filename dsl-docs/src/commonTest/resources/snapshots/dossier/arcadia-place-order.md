# Arcadia Editions - Place an order

## Contents

- [PlaceOrderFlow](#placeorderflow)
  - [Happy path](#happy-path)
  - [Outcomes](#outcomes)
  - [Systems](#systems)
- [Arcadia Editions - Orders Checkout](#arcadia-editions---orders-checkout)
  - [Aggregates](#aggregates)
  - [Commands](#commands)
  - [Glossary](#glossary)
- [Arcadia Editions - Fulfillment Shipping](#arcadia-editions---fulfillment-shipping)
  - [Commands](#commands-1)
  - [Services](#services)

## PlaceOrderFlow

Covers the full lifecycle of a customer order during a limited edition drop,  
from the moment the customer submits their intent through payment capture and  
shipping confirmation — or cancellation if any step fails.  

Stock reservation happens before payment. In a scarcity-driven drop, inventory  
is the binding constraint. We hold the item first and charge second.  

Payment runs in two phases. Authorization at checkout places a hold on the  
customer's funds without moving money. Capture happens later, at fulfillment  
time, when the order is physically ready to ship. If fulfillment fails after  
authorization but before capture, the hold is voided — no charge ever appears  
on the customer's statement.  

Transient payment errors are retried within the reservation window. A hard  
decline from the processor is not retried — it goes straight to cancellation.  

Reservation expiry is owned by the Scheduler, not the payment service. If  
payment is not resolved within ten minutes of the order being created, the  
Scheduler fires ReservationExpired and the stock is returned to the pool.

### Happy path

Starts with `StartOrderCheckout` and ends with the outcome `completed`.

```mermaid
sequenceDiagram
    %% PlaceOrderFlow: from StartOrderCheckout → StockReservedResult → authorized → FulfillmentScheduled → PaymentCaptured to completed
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

### Outcomes

How the flow can end, the events that end it and the paths that lead there.

| Outcome | Terminal events | Paths |
| --- | --- | --- |
| `completed` | `OrderConfirmationSent` | [Happy path](#happy-path)<br>from StartOrderCheckout → StockReservedResult → failed → retried → authorized → FulfillmentScheduled → PaymentCaptured to completed |
| `stockGone` | `StockUnavailableNotificationSent` | from StartOrderCheckout → StockUnavailableResult to stockGone |
| `orderCancelled` | `OrderCancelledNotificationSent` | from StartOrderCheckout → StockReservedResult → declined to orderCancelled<br>from StartOrderCheckout → StockReservedResult → authorized → FulfillmentFailed to orderCancelled<br>from StartOrderCheckout → StockReservedResult → authorized → FulfillmentScheduled → PaymentCaptureFailed to orderCancelled<br>from StartOrderCheckout → StockReservedResult → failed → retried → declined to orderCancelled<br>from StartOrderCheckout → StockReservedResult → failed → retried → authorized → FulfillmentFailed to orderCancelled<br>from StartOrderCheckout → StockReservedResult → failed → loop retryPayment → retry-exhausted to orderCancelled<br>from StartOrderCheckout → StockReservedResult → failed → retried → authorized → FulfillmentScheduled → PaymentCaptureFailed to orderCancelled<br>from ReservationExpired to orderCancelled |

### Systems

The systems that take part, the services they expose in this flow and the commands they run.

| System | Services | Commands |
| --- | --- | --- |
| `OrdersCheckout` | `OrdersCheckoutService` | `startOrderCheckout`, `confirmOrder`, `cancelOrder` |
| `CatalogInventory` | `InventoryService` | `reserveStock`, `confirmStockReservation`, `releaseStock` |
| `PaymentsProcessing` | `PaymentsProcessingService` | `authorizePayment`, `retryPayment`, `capturePayment`, `voidPayment` |
| `FulfillmentShipping` | `FulfillmentShippingService` | `scheduleFulfillment` |
| `NotificationsConsumer` | `NotificationsConsumerService` | `sendOrderConfirmation`, `sendStockUnavailableNotification`, `sendOrderCancelledNotification` |

## Arcadia Editions - Orders Checkout

### Aggregates

Each aggregate root with the entities and enums it owns, and how they relate.

#### Order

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
        String[] items
        Instant createdAt
        Instant confirmedAt
        Instant cancelledAt
    }
    class OrderStatus {
        <<enumeration>>
        CREATED
        CONFIRMED
        CANCELLED
    }
    Order --> OrderStatus : status
    style Order fill:#fbd3ee,stroke:#333333,color:#111111
    style OrderStatus fill:#f2f2f2,stroke:#333333,color:#111111
```

##### Lifecycle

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

Field `status`, initial `CREATED`.

#### Inputs

Inputs and the entities and enums they reach.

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
    class StartOrderCheckoutInput {
        <<input>>
        String[] items
    }
    class ConfirmOrderInput {
        <<input>>
        String orderId
    }
    class CancelOrderInput {
        <<input>>
        String orderId
    }
    style StartOrderCheckoutInput fill:#ffffff,stroke:#333333,color:#111111
    style ConfirmOrderInput fill:#ffffff,stroke:#333333,color:#111111
    style CancelOrderInput fill:#ffffff,stroke:#333333,color:#111111
```

### Commands

The methods of the module's services, the events each one emits and what triggers it.

| Command | Input | Returns | Events | Triggered by | Description |
| --- | --- | --- | --- | --- | --- |
| startOrderCheckout | [StartOrderCheckoutInput](#startordercheckoutinput) | [Order](#order-1) | [OrderCreated](#ordercreated) \| [StockUnavailable](#stockunavailable) | `POST /orders` |  |
| confirmOrder | [ConfirmOrderInput](#confirmorderinput) | [Order](#order-1) | [OrderConfirmed](#orderconfirmed) | asyncapi `payment-authorized-event-v1` (PaymentsProcessingApi) |  |
| cancelOrder | [CancelOrderInput](#cancelorderinput) | [Order](#order-1) | [OrderCancelled](#ordercancelled) | asyncapi `stock-released-event-v1` (CatalogInventoryApi) |  |

### Glossary

Every named type of this module, by kind.

#### Aggregates

##### Order

Aggregate root

| Field | Type | Description |
| --- | --- | --- |
| orderId | String |  |
| status | [OrderStatus](#orderstatus) |  |
| items | String[] |  |
| createdAt | Instant |  |
| confirmedAt | Instant |  |
| cancelledAt | Instant |  |

#### Enums

##### OrderStatus

| Value | Description |
| --- | --- |
| CREATED |  |
| CONFIRMED |  |
| CANCELLED |  |

#### Inputs

##### StartOrderCheckoutInput

| Field | Type | Description |
| --- | --- | --- |
| items | String[] |  |

##### ConfirmOrderInput

| Field | Type | Description |
| --- | --- | --- |
| orderId | String |  |

##### CancelOrderInput

| Field | Type | Description |
| --- | --- | --- |
| orderId | String |  |

#### Domain events

##### OrderCreated

Channel: `order-created-event-v1`. Topic: `orders-checkout.order-created.event.avro.v1`.

| Field | Type | Description |
| --- | --- | --- |
| orderId | String |  |
| version | Integer |  |

##### StockUnavailable

Channel: `stock-unavailable-event-v1`. Topic: `orders-checkout.stock-unavailable.event.avro.v1`.

| Field | Type | Description |
| --- | --- | --- |
| productId | String |  |
| requestedQuantity | Integer |  |

##### OrderConfirmed

Channel: `order-confirmed-event-v1`. Topic: `orders-checkout.order-confirmed.event.avro.v1`.

| Field | Type | Description |
| --- | --- | --- |
| orderId | String |  |
| version | Integer |  |
| confirmedAt | Instant |  |

##### OrderCancelled

Channel: `order-cancelled-event-v1`. Topic: `orders-checkout.order-cancelled.event.avro.v1`.

| Field | Type | Description |
| --- | --- | --- |
| orderId | String |  |
| version | Integer |  |
| cancelledAt | Instant |  |

## Arcadia Editions - Fulfillment Shipping

### Commands

The methods of the module's services, the events each one emits and what triggers it.

| Command | Input | Returns | Events | Triggered by | Description |
| --- | --- | --- | --- | --- | --- |
| scheduleFulfillment | ScheduleFulfillmentInput | Fulfillment | FulfillmentScheduled \| FulfillmentFailed | listener OrderConfirmed |  |
| markReadyToShip | id | Fulfillment | FulfillmentReadyToShip |  |  |

### Services

Each service with its commands (blue), queries (pale yellow) and the events commands emit (orange), inside the aggregate it works on.

#### FulfillmentShippingService

```mermaid
---
config:
  themeVariables:
    titleColor: "#111111"
---
flowchart LR
  classDef command fill:#a7c7f2,stroke:#3b6fb6,color:#111
  classDef query fill:#fefce8,stroke:#ca8a04,color:#111
  classDef event fill:#ffb76b,stroke:#d9822b,color:#111
  subgraph agg_FulfillmentShippingService["service FulfillmentShippingService for Fulfillment"]
    direction LR
    cmd_scheduleFulfillment["scheduleFulfillment"]
    cmd_markReadyToShip["markReadyToShip"]
    evt_FulfillmentScheduled["FulfillmentScheduled"]
    evt_FulfillmentFailed["FulfillmentFailed"]
    evt_FulfillmentReadyToShip["FulfillmentReadyToShip"]
  end
  style agg_FulfillmentShippingService fill:#fbd3ee,stroke:#c2569b,color:#111
  class cmd_scheduleFulfillment command
  class cmd_markReadyToShip command
  class evt_FulfillmentScheduled event
  class evt_FulfillmentFailed event
  class evt_FulfillmentReadyToShip event
  cmd_scheduleFulfillment --> evt_FulfillmentScheduled
  cmd_scheduleFulfillment --> evt_FulfillmentFailed
  cmd_markReadyToShip --> evt_FulfillmentReadyToShip
```
