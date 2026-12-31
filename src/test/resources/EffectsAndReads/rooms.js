/* global ctx, bthread, sync, Event */

ctx.schema(`CREATE TABLE room(id VARCHAR PRIMARY KEY, occupied BOOLEAN)`)
ctx.populate('room', [{id: 'r1', occupied: false}])
ctx.effect('enter', `UPDATE room SET occupied = TRUE WHERE id = :room`)

bthread('bt', function () {
    sync({request: Event('enter', {room: 'r1'})})
    sync({request: Event('n=' + ctx.runQuery('SELECT * FROM room WHERE occupied').length)})
})
