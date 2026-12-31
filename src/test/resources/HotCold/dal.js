/* global ctx */

ctx.schema(`
  CREATE TABLE room(id VARCHAR PRIMARY KEY, subtype VARCHAR);
  CREATE TABLE flag(id VARCHAR PRIMARY KEY, is_on BOOLEAN)
`)

// Add the initial data
ctx.populate('room', [
  // {id: 'r1', subtype: 'kitchen'},
  // {id: 'r2', subtype: 'bedroom'},
  {id: 'r3', subtype: 'bathroom'}
])
ctx.populate('flag', [{id: 'night', is_on: false}])

// Specifies the contexts/layers preconditions
ctx.query('Night', `SELECT * FROM flag WHERE id = 'night' AND is_on`)
ctx.query('Room.WithTaps', `SELECT * FROM room WHERE subtype IN ('kitchen', 'bathroom')`)

// Specify the effect of certain events on the context
ctx.effect('time 21:00', `UPDATE flag SET is_on = TRUE WHERE id = 'night'`)
ctx.effect('time 08:00', `UPDATE flag SET is_on = FALSE WHERE id = 'night'`)

ctx.query('Room.Kitchen', `SELECT * FROM room WHERE subtype = 'kitchen'`)
