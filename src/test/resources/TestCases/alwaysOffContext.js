/* global ctx, bthread, sync, Event, bp */

// The old scenario checked that the b-thread of a context that is never active never runs, next to one that does.
// The 'Always Off' query selects a row whose in_context is false and that no effect changes.

ctx.schema(`CREATE TABLE entity(id VARCHAR PRIMARY KEY, in_context BOOLEAN)`)
ctx.populate('entity', [{id: 'Context1', in_context: true}, {id: 'Always Off', in_context: false}])
ctx.query('Context1', `SELECT * FROM entity WHERE id = 'Context1' AND in_context`)
ctx.query('Always Off', `SELECT * FROM entity WHERE id = 'Always Off' AND in_context`)
ctx.effect('ToggleContext1', `UPDATE entity SET in_context = NOT in_context WHERE id = 'Context1'`)

bthread('ToggleContext1', function () {
    while (true) {
        sync({request: Event('ToggleContext1')})
    }
})

ctx.bthread('a in context1', 'Context1', function (entity) {
    while (true) {
        sync({request: Event('a')})
        bp.ASSERT(entity.in_context, 'bthread is live but context is off')
    }
})
ctx.bthread('a in context Always Off', 'Always Off', function () {
    while (true) {
        sync({request: Event('a')})
        bp.ASSERT(false, 'bthread is live but context is off')
    }
})

bthread('alwaysOn', function () {
    while (true) {
        sync({request: Event('b')})
    }
})
