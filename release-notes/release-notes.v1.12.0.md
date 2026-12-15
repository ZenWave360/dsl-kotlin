## What's Changed

Release **1.12.0** of `dsl-kotlin`, `dsl-views` and `dsl-docs` (`io.zenwave360.dsl`), and of the `@zenwave360/dsl` npm package.

## What's New

### Command results: return type, errors and commit policy

- A service method returns a type or `void`, followed by its errors: `voidPayment(id, VoidPaymentInput) Payment | VoidFailed | PaymentNotFound`, `cancel(id) void | NotCancellable`. `void` is optional when there are no errors, so existing models are unchanged.
- An error is an `output`, which carries its data, or a name declared nowhere, which carries only a message.
- `@commitOn(VoidFailed, Other)` names the errors that commit the transaction; every other error rolls back.
- A return type may be a standard field type: `count() Long`, `exists(id) Boolean`.
- The model of each method has `errors` (`{ name, output }`) and `commitOn`.

### Experimental: command outcomes

- `@success` and `@failure` declare the branches of a command: `from`, `to`, `returns` or `error`, and the events emitted together. They narrow `@transition`, which stays the product of its `from` and `to`. They are optional and are read only by the checks, the walk, the explorer and the diagrams, never by code generators.
- Warnings when an outcome does not fit the signature, the transition or `withEvents`, when a method with outcomes leaves a state pair, event or error uncovered, and when a failure that changes state rolls back.
- The walk and the explorer take a command's branch from its outcomes; a `@failure` with no `to` declares what a command does outside its `from`.
- A branch that emits nothing takes an outcome that declares no events; a declared rejection emits the events its branch emits.
- Each explored step and graph edge carries the outcomes it took, as `voidPayment failure (VoidFailed)`.
- The state machine diagram labels edges by outcome.

### Experimental: state machines

- Lifecycle checks from the ZDL alone: unreachable states, states outside the enum, a method leaving one state twice; terminal states as information.
- A walk of each ZFL flow variant over the lifecycles of its view: a command run outside its `from`, a member in the wrong state at rest. Armed timers fire early as bounded extra walks. Findings come from the cross-file linter.
- `@transition` rows that chain run as separate steps, so the state in between is visible.
- `dsl-views` draws an aggregate's lifecycle as a styled state diagram, with unreachable and faulty marks and its problems.

### Experimental: flow explorer

- An explicit-state explorer for one instance of a ZFL flow and its ZDLs: every interleaving of deliveries, timers and calls, breadth first, with a state cap and a stable order.
- Checks E1 to E8 with shortest traces anchored on source lines; a JSON result; the explored state graph as JSON with stable ids.
- Every point the languages leave open is a named `Semantics` switch with a default; the result prints the switches that differ.
- A `DataExtension` interface, keyed by the hash of the flow's `rules` text, with no implementation yet.
- `dsl-views` draws a counterexample trace as a Mermaid sequence diagram.
- Runs in common code, on JVM and in JavaScript.

The state machine and explorer features may change or be removed in a later release.

## Fixes

- `@pattern` validation keeps the last character of the pattern and strips only `/` delimiters.
- An initial state with no outgoing transition is drawn as terminal.
