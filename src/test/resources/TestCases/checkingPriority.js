/* global ctx, bthread, sync, Event, bp */

// The old scenario checked, under priority event selection, that a contextual b-thread ends before its
// low-priority 'c' when a higher-priority toggle turns its context off. The context is a row's in_context column.

ctx.schema(`CREATE TABLE entity(id VARCHAR PRIMARY KEY, in_context BOOLEAN)`)
ctx.populate('entity', [{id: 'Context', in_context: true}])
ctx.query('Context', `SELECT * FROM entity WHERE id = 'Context' AND in_context`)
ctx.effect('ToggleContext', `UPDATE entity SET in_context = NOT in_context WHERE id = 'Context'`)

bthread('ToggleContext', function () {
    sync({request: Event('ToggleContext')}, 9)
})

ctx.bthread('a in context', 'Context', function (entity) {
    while (true) {
        sync({request: Event('a')}, 10)
        sync({request: Event('c')}, 1)

        bp.ASSERT(entity.in_context, 'c in context')
    }
})
