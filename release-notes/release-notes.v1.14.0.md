## What's Changed

Release **1.14.0** of `dsl-kotlin`, `dsl-views`, `dsl-docs` and the new `dsl-eventmodeling` (`io.zenwave360.dsl`), and of the `@zenwave360/dsl` npm package. There is no 1.13.

On Maven Central only the `-jvm` artifacts are published. The Kotlin Multiplatform metadata and the `-js` artifacts are in `https://www.zenwave360.io/maven-releases/`.

## What's New

### ZFL

- `noop`: a branch that ends without changing anything.
- Conditions on the state of the aggregates, with `any` and `not any` for `[]` members.
- `call … returns Type` and qualified calls to a command of another system, `call System.Service.command`.
- Warnings when a flow names an answer that the ZDL method cannot give, or omits one that it can give.
- Checks of the services, commands and events that a flow uses and its ZDL lacks.
- A cycle of a flow is drawn once, as a loop.

### ZDL

- Outcomes: once a method has `@success` or `@failure`, each `from` and each `to` of its `@transition` needs one, not every pair. The state diagrams leave out the pairs that lead nowhere.
- Public lookup of services, methods, inputs, events and listeners (`ZdlLookup`).
- **Changed:** the diagram of a command or query has its input, the commands it calls in order, what it returns, its errors and its events, with their fields, enums and entities, and the annotations of the command.
- One diagram per event (`ZdlEventToMermaidClassDiagramTransformer.transformEach`).
- **Changed:** ZDL Docs is a page of folded blocks: aggregates, rules, events, services and the terms of the glossary. The commands, with a diagram each, are inside their service and the rules of an aggregate inside it; the *Commands*, *Inputs* and *Outputs* sections are gone, and the glossary keeps the fields of every input and output.

### Experimental: event models (`dsl-eventmodeling`)

- Reads Mermaid `eventmodeling` diagrams, alone or in Markdown, and Emlang.
- Checks them against the ZDLs and ZFLs: names, data, responses and redirects.
- Navigation map of a folder of event models: screens, buttons and where each one leads, as JSON and as a Mermaid flowchart, also without ZDLs. It has what is behind the screens too: commands, read models and events, the arrows between them, their diagrams, and the flows and listeners of each event.
- The map starts each sequence with its title, can be of a single file, and tells apart the event of a `@failure`.
- `ProjectSpec` reads the `spec` block of a `docs/project.md`: the use cases, event models, ZDLs, ZFLs and API contracts that a project uses, in its folder, in another or at an address. A ZDL of the project goes before other copies with the same `id`.
- Conflicts between the destination in an event model and in a ZDL, with the edit that corrects the ZDL.

### Experimental: dossier (`dsl-docs`)

- One Markdown document with the chosen elements of several ZDL and ZFL files, with presets, and what changed since another version.
- It can be made from a `docs/project.md` or from an iteration. The event models go under their use case, with their outcomes, and the commands that no use case reaches are listed.
- Each preset has its own diagrams, and the sources are links to their file.

### Experimental: flow explorer

- **Changed:** a call takes one transition; `rowChaining=alternatives` is now the default.
- The walk and the explorer give the same result for calls, failures, `noop` and outcomes.
- A complete state graph in JSON, and a story for each finding.

The experimental features may change or be removed in a later release.

## Fixes

- The parser puts the fields of `@copy(Type)` in the `fields` of the type that has it, each with `copiedFrom`, the type that declares it. The linter, `@lifecycle`, the diagrams and the docs see them as written ones. Chains of copies do not depend on the order of the declarations.
- A javadoc after a `//` line belongs to the next declaration.
- The line of a flow, `start`, `when`, `do`, timer or `end` is that of its keyword, not of its doc comment.
- One usage check of a flow that fails does not stop the others.
- The jar built from a clean checkout has the Java parsers.
