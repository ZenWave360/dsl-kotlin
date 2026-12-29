# Arcadia Editions - Orders Checkout

## Contents

- [APIs](#apis)
- [Services](#services)
  - [OrdersCheckoutService](#orderscheckoutservice)
- [Aggregates](#aggregates)
  - [Order](#order)
  - [Inputs](#inputs)
- [Domain events](#domain-events)
- [Commands](#commands)
- [Glossary](#glossary)
  - [Aggregates](#aggregates-1)
  - [Enums](#enums)
  - [Inputs](#inputs-1)
  - [Domain events](#domain-events-1)

## APIs

The APIs this model provides or uses.

| API | Kind | Role | Location |
| --- | --- | --- | --- |
| PaymentsProcessingApi | asyncapi | client | [https\://raw.githubusercontent.com/arcadia-editions/payments-processing-api/main/asyncapi.yml](https://raw.githubusercontent.com/arcadia-editions/payments-processing-api/main/asyncapi.yml) |
| CatalogInventoryApi | asyncapi | client | [https\://raw.githubusercontent.com/arcadia-editions/catalog-inventory-api/main/asyncapi.yml](https://raw.githubusercontent.com/arcadia-editions/catalog-inventory-api/main/asyncapi.yml) |
| CatalogInventoryZdl | zdl | client | [https\://raw.githubusercontent.com/arcadia-editions/catalog-inventory-api/main/domain-model.zdl](https://raw.githubusercontent.com/arcadia-editions/catalog-inventory-api/main/domain-model.zdl) |

## Services

Each service with its commands (blue), queries (pale yellow) and the events commands emit (orange), inside the aggregate it works on.

### OrdersCheckoutService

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
  subgraph agg_OrdersCheckoutService["service OrdersCheckoutService for Order"]
    direction LR
    cmd_startOrderCheckout["startOrderCheckout"]
    cmd_confirmOrder["confirmOrder"]
    cmd_cancelOrder["cancelOrder"]
    evt_OrderCreated["OrderCreated"]
    evt_StockUnavailable["StockUnavailable"]
    evt_OrderConfirmed["OrderConfirmed"]
    evt_OrderCancelled["OrderCancelled"]
  end
  style agg_OrdersCheckoutService fill:#fbd3ee,stroke:#c2569b,color:#111
  class cmd_startOrderCheckout command
  class cmd_confirmOrder command
  class cmd_cancelOrder command
  class evt_OrderCreated event
  class evt_StockUnavailable event
  class evt_OrderConfirmed event
  class evt_OrderCancelled event
  cmd_startOrderCheckout --> evt_OrderCreated
  cmd_startOrderCheckout --> evt_StockUnavailable
  cmd_confirmOrder --> evt_OrderConfirmed
  cmd_cancelOrder --> evt_OrderCancelled
```

## Aggregates

Each aggregate root with the entities and enums it owns, and how they relate.

### Order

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

#### Lifecycle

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

### Inputs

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

## Domain events

The events this module declares, with their fields. Fields copied with `@copy` are included; field descriptions are in the glossary.

<details>
<summary>OrderCreated</summary>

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
    }
    style OrderCreated fill:#ffe0bf,stroke:#333333,color:#111111
```

</details>

<details>
<summary>StockUnavailable</summary>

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
        String productId
        Integer requestedQuantity
    }
    style StockUnavailable fill:#ffe0bf,stroke:#333333,color:#111111
```

</details>

<details>
<summary>OrderConfirmed</summary>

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
        Instant confirmedAt
    }
    style OrderConfirmed fill:#ffe0bf,stroke:#333333,color:#111111
```

</details>

<details>
<summary>OrderCancelled</summary>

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
        Instant cancelledAt
    }
    style OrderCancelled fill:#ffe0bf,stroke:#333333,color:#111111
```

</details>

## Commands

The methods of the module's services, the events each one emits and what triggers it.

| Command | Input | Returns | Events | Triggered by | Description |
| --- | --- | --- | --- | --- | --- |
| startOrderCheckout | [StartOrderCheckoutInput](#startordercheckoutinput) | [Order](#order-1) | [OrderCreated](#ordercreated) \| [StockUnavailable](#stockunavailable) | `POST /orders` |  |
| confirmOrder | [ConfirmOrderInput](#confirmorderinput) | [Order](#order-1) | [OrderConfirmed](#orderconfirmed) | asyncapi `payment-authorized-event-v1` (PaymentsProcessingApi) |  |
| cancelOrder | [CancelOrderInput](#cancelorderinput) | [Order](#order-1) | [OrderCancelled](#ordercancelled) | asyncapi `stock-released-event-v1` (CatalogInventoryApi) |  |

<details>
<summary>startOrderCheckout</summary>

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
        items String#91;#93;
    }
    class service["OrdersCheckoutService"]
    class service {
        <<service>>
        @post
        @transition#40;to#58; CREATED#41;
        startOrderCheckout(StartOrderCheckoutInput) Order
    }
    class called_0["InventoryService"]
    class called_0 {
        <<catalog-inventory>>
        reserveStock
    }
    class output["Order"]
    class output {
        <<output>>
        orderId String
        status OrderStatus
        items String#91;#93;
        createdAt Instant
        confirmedAt Instant
        cancelledAt Instant
    }
    class event_0["OrderCreated"]
    class event_0 {
        <<event>>
        orderId String
        version Integer
    }
    class event_1["StockUnavailable"]
    class event_1 {
        <<event>>
        productId String
        requestedQuantity Integer
    }
    class type_4["OrderStatus"]
    class type_4 {
        <<enumeration>>
        CREATED
        CONFIRMED
        CANCELLED
    }
    input --> service
    service ..> called_0 : 1. calls
    service --> output : returns
    service --> event_0 : publishes
    service --> event_1 : publishes
    output --> type_4 : status
    style input fill:#dcfce7,stroke:#15803d,color:#111111
    style service fill:#dbeafe,stroke:#1d4ed8,color:#111111
    style called_0 fill:#f3f4f6,stroke:#888888,color:#111111
    style output fill:#ffffff,stroke:#333333,color:#111111
    style event_0 fill:#ffedd5,stroke:#c2410c,color:#111111
    style event_1 fill:#ffedd5,stroke:#c2410c,color:#111111
    style type_4 fill:#f2f2f2,stroke:#333333,color:#111111
```

</details>

<details>
<summary>confirmOrder</summary>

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
        @asyncapi#40;api#58; PaymentsProcessingApi, channel#58; #34;payment-authorized-event-v1#34;#41;
        @transition#40;from#58; CREATED, to#58; CONFIRMED#41;
        confirmOrder(ConfirmOrderInput) Order
    }
    class called_0["InventoryService"]
    class called_0 {
        <<catalog-inventory>>
        confirmStockReservation
    }
    class output["Order"]
    class output {
        <<output>>
        orderId String
        status OrderStatus
        items String#91;#93;
        createdAt Instant
        confirmedAt Instant
        cancelledAt Instant
    }
    class event_0["OrderConfirmed"]
    class event_0 {
        <<event>>
        orderId String
        version Integer
        confirmedAt Instant
    }
    class type_3["OrderStatus"]
    class type_3 {
        <<enumeration>>
        CREATED
        CONFIRMED
        CANCELLED
    }
    input --> service
    service ..> called_0 : 1. calls
    service --> output : returns
    service --> event_0 : publishes
    output --> type_3 : status
    style input fill:#dcfce7,stroke:#15803d,color:#111111
    style service fill:#dbeafe,stroke:#1d4ed8,color:#111111
    style called_0 fill:#f3f4f6,stroke:#888888,color:#111111
    style output fill:#ffffff,stroke:#333333,color:#111111
    style event_0 fill:#ffedd5,stroke:#c2410c,color:#111111
    style type_3 fill:#f2f2f2,stroke:#333333,color:#111111
```

</details>

<details>
<summary>cancelOrder</summary>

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
    }
    class service["OrdersCheckoutService"]
    class service {
        <<service>>
        @asyncapi#40;api#58; CatalogInventoryApi, channel#58; #34;stock-released-event-v1#34;#41;
        @transition#40;from#58; #91;CREATED, CONFIRMED#93;, to#58; CANCELLED#41;
        cancelOrder(CancelOrderInput) Order
    }
    class output["Order"]
    class output {
        <<output>>
        orderId String
        status OrderStatus
        items String#91;#93;
        createdAt Instant
        confirmedAt Instant
        cancelledAt Instant
    }
    class event_0["OrderCancelled"]
    class event_0 {
        <<event>>
        orderId String
        version Integer
        cancelledAt Instant
    }
    class type_3["OrderStatus"]
    class type_3 {
        <<enumeration>>
        CREATED
        CONFIRMED
        CANCELLED
    }
    input --> service
    service --> output : returns
    service --> event_0 : publishes
    output --> type_3 : status
    style input fill:#dcfce7,stroke:#15803d,color:#111111
    style service fill:#dbeafe,stroke:#1d4ed8,color:#111111
    style output fill:#ffffff,stroke:#333333,color:#111111
    style event_0 fill:#ffedd5,stroke:#c2410c,color:#111111
    style type_3 fill:#f2f2f2,stroke:#333333,color:#111111
```

</details>

## Glossary

Every named type of this module, by kind.

### Aggregates

#### Order

Aggregate root

| Field | Type | Description |
| --- | --- | --- |
| orderId | String |  |
| status | [OrderStatus](#orderstatus) |  |
| items | String[] |  |
| createdAt | Instant |  |
| confirmedAt | Instant |  |
| cancelledAt | Instant |  |

### Enums

#### OrderStatus

| Value | Description |
| --- | --- |
| CREATED |  |
| CONFIRMED |  |
| CANCELLED |  |

### Inputs

#### StartOrderCheckoutInput

| Field | Type | Description |
| --- | --- | --- |
| items | String[] |  |

#### ConfirmOrderInput

| Field | Type | Description |
| --- | --- | --- |
| orderId | String |  |

#### CancelOrderInput

| Field | Type | Description |
| --- | --- | --- |
| orderId | String |  |

### Domain events

#### OrderCreated

Channel: `order-created-event-v1`. Topic: `orders-checkout.order-created.event.avro.v1`.

| Field | Type | Description |
| --- | --- | --- |
| orderId | String |  |
| version | Integer |  |

#### StockUnavailable

Channel: `stock-unavailable-event-v1`. Topic: `orders-checkout.stock-unavailable.event.avro.v1`.

| Field | Type | Description |
| --- | --- | --- |
| productId | String |  |
| requestedQuantity | Integer |  |

#### OrderConfirmed

Channel: `order-confirmed-event-v1`. Topic: `orders-checkout.order-confirmed.event.avro.v1`.

| Field | Type | Description |
| --- | --- | --- |
| orderId | String |  |
| version | Integer |  |
| confirmedAt | Instant |  |

#### OrderCancelled

Channel: `order-cancelled-event-v1`. Topic: `orders-checkout.order-cancelled.event.avro.v1`.

| Field | Type | Description |
| --- | --- | --- |
| orderId | String |  |
| version | Integer |  |
| cancelledAt | Instant |  |

