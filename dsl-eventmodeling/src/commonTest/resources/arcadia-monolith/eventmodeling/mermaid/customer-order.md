# Order a piece

What a customer sees and does. "Place an order" hides a saga.

## Customer gets the piece

```mermaid
eventmodeling

tf 01 evt CatalogProducts.ProductPublished
tf 02 rmo CatalogProducts.listProductsOnSale
tf 03 ui Customer.Checkout
tf 04 cmd OrdersCheckout.startOrderCheckout
tf 05 evt PaymentsProcessing.PaymentCaptured
tf 06 rmo OrdersCheckout.getOrder
```

## Customer is too late

```mermaid
eventmodeling

tf 01 evt CatalogProducts.ProductPublished
tf 02 rmo CatalogProducts.listProductsOnSale
tf 03 ui Customer.Checkout
tf 04 cmd OrdersCheckout.startOrderCheckout
tf 05 evt OrdersCheckout.StockUnavailable
tf 06 rmo CatalogProducts.listProductsOnSale
```

## Customer gets the order cancelled

```mermaid
eventmodeling

tf 01 evt CatalogProducts.ProductPublished
tf 02 rmo CatalogProducts.listProductsOnSale
tf 03 ui Customer.Checkout
tf 04 cmd OrdersCheckout.startOrderCheckout
tf 05 evt OrdersCheckout.OrderCancelled
tf 06 rmo OrdersCheckout.getOrder
```

Another diagram, which is not ours:

```mermaid
flowchart LR
  a --> b
```
