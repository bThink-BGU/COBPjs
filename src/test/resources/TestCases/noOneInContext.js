/* global ctx, sync, Event, bp */

// The old scenario checked that when no context is active, no b-thread is.
// The only query selects a row whose in_context is false and that no effect changes.

ctx.schema(`CREATE TABLE entity(id VARCHAR PRIMARY KEY, in_context BOOLEAN)`)
ctx.populate('entity', [{id: 'Always Off', in_context: false}])
ctx.query('Always Off', `SELECT * FROM entity WHERE id = 'Always Off' AND in_context`)

ctx.bthread('a in context Always Off', 'Always Off', function () {
    while (true) {
        sync({request: Event('a')})
        bp.ASSERT(false, 'bthread is live but context is off')
    }
})
