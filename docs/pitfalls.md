# Limits and pitfalls

## SQL checks

The checks on SQL text exist to catch mistakes: a statement that would keep state outside the context, or change the context outside an effect. They are not a sandbox. They read the text with their own scanner, and SQL written so that H2 reads it differently can get past them; a program that does this is no longer verified soundly. Treat the SQL of a program as you treat its JavaScript: as trusted code.

## Interrupt handlers and event sets

* Interrupt handlers of live copies that ended with their context can read the context as it is after the effect, and the key columns of their seed. `bp.store` is not available there.
* Handlers of ordinary BPjs interrupts, and event-set predicates, cannot read the context.
* BPjs does not report every error thrown inside an interrupt handler. A failed `bp.ASSERT` there is lost.

## Effects

* `bp.store` is not available inside an effect. The store key `COBP.context` is reserved.
* `ctx.runQuery` cannot be called while an SQL effect is applied, for example from a getter in the event data. Use a function effect to read.
* A `bp.ASSERT` that fails inside a `try` block whose `catch` swallows the error is not reported, in an effect as in a b-thread; do not wrap assertions in `try / catch`.

## The program store

A b-thread's own `bp.store` keys live next to the context and never affect it. Writing `COBP.context` from the body of a b-thread is an error, reported at the next synchronization, before another event is selected; a read of the context fails at once if the key was removed or holds no context. Code that writes every key, such as a loop over `bp.store.keys()` that removes the entries or puts them back unchanged, writes `COBP.context` too, and is refused. In the handlers of ordinary interrupts (an `interrupt:` in a sync) and in the event-set predicates that BPjs calls, `bp.store` is not the program's current store: a read there does not see what b-threads wrote, and what is written there never reaches b-threads, without an error. In the handler of a live copy that is ended because its result left the context, `bp.store` is not available: using it is an error, which a run reports, and goes on, and verification reports as a violation.

## Names, rows and numbers

* Do not start the name of your own b-threads with `Live copy: `. Live copies are named `Live copy: <name> [<identity>]` and are ended by name.
* Rows and seeds are not ordinary JS objects: `Object.defineProperty` and similar fail on them.
* Integers beyond 2^53 lose precision in JS.

## JavaScript pitfalls of Rhino and BPjs

* `e.name === 'x'` is always `false`, because the name is a Java string. Use `==`.
* A `const` declared inside a loop keeps its first value on later passes. Use `var` or `let`.
* `Event('x')` does not equal an `x` event that carries data. Wait for it with an event set: `bp.EventSet('x', function (e) { return e.name == 'x' })`.
* Event data that other b-threads match by value should be a plain object built from column values, such as `{room: visit.room}`, not a row or a seed.
