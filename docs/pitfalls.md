# Limits and pitfalls

## SQL checks

The checks on SQL text exist to catch mistakes: a statement that would keep state outside the context, or change the context outside an effect. They are not a sandbox. They read the text with their own scanner, and SQL written so that H2 reads it differently can get past them; a program that does this is no longer verified soundly. Treat the SQL of a program as you treat its JavaScript: as trusted code.

## Interrupt handlers and event sets

* Interrupt handlers of live copies that ended with their context can read the context as it is after the effect, and the key columns of their seed.
* Handlers of ordinary BPjs interrupts (an `interrupt:` in a sync) can read the context too, as it is after the effect of the event that interrupts. Event-set predicates cannot read the context.
* An error thrown in an interrupt handler ends the handler, and is reported. A failed `bp.ASSERT` stops the run: the listeners get `assertionFailed`, and verification reports a violation, both with the name of the handler's b-thread (for an ended live copy, the name of the copy). Any other error is passed to the listeners' `error`, the run goes on, and verification reports a violation. This holds for a JavaScript error (such as a `TypeError`, a `throw`, or reading a column other than a key column of a seed whose result left the context), for a Java exception thrown by Java code that the handler calls, and for a BPjs error (such as calling `bp.sync` or `bp.fork` there, or reading a query that is not defined).

## The start

* The context starts when the setup has run the program's sources. A `BProgram` subclass that appends a source inside `setupProgramScope` cannot use the defining calls of `ctx` in it: the context has started by then.

## Effects

* `bp.store` is not available inside an effect. The store key `COBP.context` is reserved.
* `ctx.runQuery` cannot be called while an SQL effect is applied, for example from a getter in the event data. Use a function effect to read.
* A `bp.ASSERT` that fails inside a `try` block whose `catch` swallows the error is not reported, in an effect as in a b-thread; do not wrap assertions in `try / catch`.

## The program store

A b-thread's own `bp.store` keys live next to the context and never affect it. Writing `COBP.context` from the body of a b-thread or from an interrupt handler is an error, reported at the next synchronization, before another event is selected; in a b-thread, a read of the context fails at once if the key was removed or holds no context. Code that writes every key, such as a loop over `bp.store.keys()` that removes the entries or puts them back unchanged, writes `COBP.context` too, and is refused.

`bp.store` works in interrupt handlers, both those of ordinary interrupts and those of ended live copies. A read there sees what b-threads wrote. What a handler writes is merged at the next synchronization, as a b-thread's write is: the b-threads that resume because of the event do not see it before that, and if it conflicts with another write of the same key, that is a storage conflict.

In the event-set predicates that BPjs calls, `bp.store` is not the program's current store: a read there does not see what b-threads wrote, and what is written there never reaches b-threads, without an error.

## Names, rows and numbers

* Do not start the name of your own b-threads with `Live copy: `. Live copies are named `Live copy: <name> [<identity>]` and are ended by name.
* Rows and seeds are not ordinary JS objects: `Object.defineProperty` and similar fail on them.
* Integers beyond 2^53 lose precision in JS.

## JavaScript pitfalls of Rhino and BPjs

* `e.name === 'x'` is always `false`, because the name is a Java string. Use `==`.
* A `const` declared inside a loop keeps its first value on later passes. Use `var` or `let`.
* `Event('x')` does not equal an `x` event that carries data. Wait for it with an event set: `bp.EventSet('x', function (e) { return e.name == 'x' })`.
* Event data that other b-threads match by value should be a plain object built from column values, such as `{room: visit.room}`, not a row or a seed.
