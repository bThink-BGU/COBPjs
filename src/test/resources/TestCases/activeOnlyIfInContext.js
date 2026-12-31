/* global ctx, bthread, sync, Event, bp */

// The old scenario checked that a contextual b-thread runs only while its context is active.
// The context entity is a row with an in_context column, which ToggleContext flips.

ctx.schema(`CREATE TABLE entity(id VARCHAR PRIMARY KEY, in_context BOOLEAN)`)
ctx.populate('entity', [{id: 'Context', in_context: true}])
ctx.query('Context', `SELECT * FROM entity WHERE id = 'Context' AND in_context`)
ctx.effect('ToggleContext', `UPDATE entity SET in_context = NOT in_context WHERE id = 'Context'`)

bthread('ToggleContext', function () {
    while (true) {
        sync({request: Event('ToggleContext')})
    }
})

ctx.bthread('a in context', 'Context', function (entity) {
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
