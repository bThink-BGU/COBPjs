/* global ctx */

ctx.schema(`CREATE TABLE room(id VARCHAR PRIMARY KEY, occupied BOOLEAN)`)
ctx.populate('room', [{id: 'r1', occupied: false}])
ctx.query('Occupied', `SELECT * FROM room WHERE occupied`)
ctx.effect('enter', `UPDATE room SET occupied = TRUE WHERE id = :room`)
