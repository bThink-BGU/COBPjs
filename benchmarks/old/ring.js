/* global ctx, bthread, sync, Event, ROOMS */

// The program of src/test/resources/Benchmark/ring.js in the API of the deprecated-master branch:
// ROOMS rooms, exactly one of them active. Selecting 'advance' moves the activity to the next room.

const rooms = []
for (let i = 0; i < ROOMS; i++) {
  rooms.push(ctx.Entity('room' + i, 'room', { index: i, active: i === 0 }))
}
ctx.populateContext(rooms)

ctx.registerQuery('Room.Active', function (entity) {
  return entity.type == 'room' && entity.active
})

ctx.registerEffect('advance', function () {
  const room = ctx.runQuery('Room.Active')[0]
  room.active = false
  ctx.getEntityById('room' + (room.index + 1) % ROOMS).active = true
})

ctx.bthread('Active room', 'Room.Active', function (room) {
  sync({ request: Event('advance') })
})

// b-threads that the context changes do not concern
for (let i = 0; i < ROOMS; i++) {
  bthread('idle ' + i, function () {
    sync({ waitFor: Event('never') })
  })
}