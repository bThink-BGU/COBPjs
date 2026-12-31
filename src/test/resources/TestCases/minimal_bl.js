/* global ctx, bthread, sync, Event */

ctx.bthread('greeter', 'Occupied', function (room) {
    sync({request: Event('welcome ' + room.id)})
})

bthread('visitor', function () {
    sync({request: Event('enter', {room: 'r1'})})
})
