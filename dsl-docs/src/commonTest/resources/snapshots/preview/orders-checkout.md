# Arcadia Editions - Orders Checkout

## Contents

- [APIs](#apis)
- [Aggregates](#aggregates)
  - [Order](#order)
- [Inputs](#inputs)
- [Domain events](#domain-events)
- [Services](#services)
  - [OrdersCheckoutService](#orderscheckoutservice)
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

## Aggregates

Each aggregate root with the entities and enums it owns, and how they relate.

<details id="order">
<summary>Order</summary>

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

**Lifecycle**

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

</details>

## Inputs

Each input with the entities and enums it reaches.

<details id="startordercheckoutinput">
<summary>StartOrderCheckoutInput</summary>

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
    style StartOrderCheckoutInput fill:#ffffff,stroke:#333333,color:#111111
```

</details>

<details id="confirmorderinput">
<summary>ConfirmOrderInput</summary>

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
    class ConfirmOrderInput {
        <<input>>
        String orderId
    }
    style ConfirmOrderInput fill:#ffffff,stroke:#333333,color:#111111
```

</details>

<details id="cancelorderinput">
<summary>CancelOrderInput</summary>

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
    class CancelOrderInput {
        <<input>>
        String orderId
    }
    style CancelOrderInput fill:#ffffff,stroke:#333333,color:#111111
```

</details>

## Domain events

The events this module declares, with their fields. Fields copied with `@copy` are included; field descriptions are in the glossary.

<details id="ordercreated">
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

<details id="stockunavailable">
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

<details id="orderconfirmed">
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

<details id="ordercancelled">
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

## Services

Each service with its commands (blue), queries (pale yellow) and the events commands emit (orange), inside the aggregate it works on.

<details id="orderscheckoutservice">
<summary>OrdersCheckoutService</summary>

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

**Commands**

| Command | Input | Returns | Events | Triggered by | Description |
| --- | --- | --- | --- | --- | --- |
| startOrderCheckout | [StartOrderCheckoutInput](#startordercheckoutinput-1) | [Order](#order-1) | [OrderCreated](#ordercreated-1) \| [StockUnavailable](#stockunavailable-1) | `POST /orders` |  |
| confirmOrder | [ConfirmOrderInput](#confirmorderinput-1) | [Order](#order-1) | [OrderConfirmed](#orderconfirmed-1) | asyncapi `payment-authorized-event-v1` (PaymentsProcessingApi) |  |
| cancelOrder | [CancelOrderInput](#cancelorderinput-1) | [Order](#order-1) | [OrderCancelled](#ordercancelled-1) | asyncapi `stock-released-event-v1` (CatalogInventoryApi) |  |

<details id="startordercheckout">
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
        @transition#40;to: CREATED#41;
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

<details id="confirmorder">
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
        @asyncapi#40;api: PaymentsProcessingApi, channel: "payment-authorized-event-v1"#41;
        @transition#40;from: CREATED, to: CONFIRMED#41;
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

<details id="cancelorder">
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
        @asyncapi#40;api: CatalogInventoryApi, channel: "stock-released-event-v1"#41;
        @transition#40;from: #91;CREATED, CONFIRMED#93;, to: CANCELLED#41;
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

</details>

## Glossary

Every named type of this module, by kind.

### Aggregates

<details id="order-1">
<summary>Order</summary>

Aggregate root

| Field | Type | Description |
| --- | --- | --- |
| orderId | String |  |
| status | [OrderStatus](#orderstatus) |  |
| items | String[] |  |
| createdAt | Instant |  |
| confirmedAt | Instant |  |
| cancelledAt | Instant |  |

</details>

### Enums

<details id="orderstatus">
<summary>OrderStatus</summary>

| Value | Description |
| --- | --- |
| CREATED |  |
| CONFIRMED |  |
| CANCELLED |  |

</details>

### Inputs

<details id="startordercheckoutinput-1">
<summary>StartOrderCheckoutInput</summary>

| Field | Type | Description |
| --- | --- | --- |
| items | String[] |  |

</details>

<details id="confirmorderinput-1">
<summary>ConfirmOrderInput</summary>

| Field | Type | Description |
| --- | --- | --- |
| orderId | String |  |

</details>

<details id="cancelorderinput-1">
<summary>CancelOrderInput</summary>

| Field | Type | Description |
| --- | --- | --- |
| orderId | String |  |

</details>

### Domain events

<details id="ordercreated-1">
<summary>OrderCreated</summary>

Channel: `order-created-event-v1`. Topic: `orders-checkout.order-created.event.avro.v1`.

| Field | Type | Description |
| --- | --- | --- |
| orderId | String |  |
| version | Integer |  |

</details>

<details id="stockunavailable-1">
<summary>StockUnavailable</summary>

Channel: `stock-unavailable-event-v1`. Topic: `orders-checkout.stock-unavailable.event.avro.v1`.

| Field | Type | Description |
| --- | --- | --- |
| productId | String |  |
| requestedQuantity | Integer |  |

</details>

<details id="orderconfirmed-1">
<summary>OrderConfirmed</summary>

Channel: `order-confirmed-event-v1`. Topic: `orders-checkout.order-confirmed.event.avro.v1`.

| Field | Type | Description |
| --- | --- | --- |
| orderId | String |  |
| version | Integer |  |
| confirmedAt | Instant |  |

</details>

<details id="ordercancelled-1">
<summary>OrderCancelled</summary>

Channel: `order-cancelled-event-v1`. Topic: `orders-checkout.order-cancelled.event.avro.v1`.

| Field | Type | Description |
| --- | --- | --- |
| orderId | String |  |
| version | Integer |  |
| cancelledAt | Instant |  |

</details>

