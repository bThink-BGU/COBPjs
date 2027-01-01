/* global ctx, bthread, sync, Event, ROOMS */

// ROOMS rooms, exactly one of them active. Selecting 'advance' moves the activity to the next room.

ctx.schema('CREATE TABLE room(id INT PRIMARY KEY, active BOOLEAN)')

const rooms = []
for (let i = 0; i < ROOMS; i++) {
  rooms.push({ id: i, active: i === 0 })
}
ctx.populate('room', rooms)

ctx.query('Room.Active', 'SELECT * FROM room WHERE active')

ctx.effect('advance', function (db) {
  const id = db.query('SELECT id FROM room WHERE active')[0].id
  db.exec('UPDATE room SET active = FALSE WHERE id = :id', { id: id })
  db.exec('UPDATE room SET active = TRUE WHERE id = :id', { id: (id + 1) % ROOMS })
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
