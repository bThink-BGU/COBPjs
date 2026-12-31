/* global ctx, bthread, sync, Event, bp */

// The old scenario checked that each of two contextual b-threads runs only while its own context is active.
// Each context entity is a row with an in_context column, which its own toggle event flips.

ctx.schema(`CREATE TABLE entity(id VARCHAR PRIMARY KEY, in_context BOOLEAN)`)
ctx.populate('entity', [{id: 'Context1', in_context: true}, {id: 'Context2', in_context: true}])
ctx.query('Context1', `SELECT * FROM entity WHERE id = 'Context1' AND in_context`)
ctx.query('Context2', `SELECT * FROM entity WHERE id = 'Context2' AND in_context`)
ctx.effect('ToggleContext1', `UPDATE entity SET in_context = NOT in_context WHERE id = 'Context1'`)
ctx.effect('ToggleContext2', `UPDATE entity SET in_context = NOT in_context WHERE id = 'Context2'`)

bthread('ToggleContext1', function () {
    while (true) {
        sync({request: Event('ToggleContext1')})
    }
})
bthread('ToggleContext2', function () {
    while (true) {
        sync({request: Event('ToggleContext2')})
    }
})

ctx.bthread('a in context1', 'Context1', function (entity) {
    while (true) {
        sync({request: Event('a')})
        bp.ASSERT(entity.in_context, 'a in context')
    }
})
ctx.bthread('a in context2', 'Context2', function (entity) {
    while (true) {
        sync({request: Event('a')})
        bp.ASSERT(entity.in_context, 'a in context')
    }
})

bthread('alwaysOn', function () {
    while (true) {
        sync({request: Event('b')})
    }
})
