/* global ctx */

/**
 * Define the tables of the context
 */
ctx.schema(`
  CREATE TABLE owner(id VARCHAR PRIMARY KEY, name VARCHAR);
  CREATE TABLE b(id VARCHAR PRIMARY KEY, hahaData INT, owner VARCHAR, done BOOLEAN)
`)

/**
 * Populate initial contextual data
 */
ctx.populate('owner', [
  {id: 'id', name: 'type'}
  // more rows...
])

/**
 * Define what will happen when event 'haha' is selected.
 * The effect is an SQL statement, and :data is the data of the event.
 */
ctx.effect('haha', `INSERT INTO b(id, hahaData, owner, done) VALUES ('a' || CAST(:data AS INT), :data, 'id', FALSE)`)

/**
 * Define what will happen when event 'doB' is selected.
 * The effect is a function, which can read the context and change it.
 */
ctx.effect('doB', function (db, e) {
  db.query(`SELECT id FROM b WHERE NOT done ORDER BY id`)
    .forEach(row => db.exec(`UPDATE b SET done = TRUE WHERE id = :id`, row))
})

/**
 * Define queries
 */
ctx.query('B.All', `SELECT * FROM b`)
ctx.query('B.<5', `SELECT * FROM b WHERE hahaData < 5`)
