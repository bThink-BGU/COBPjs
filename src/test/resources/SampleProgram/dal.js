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
  {id: 'alice', name: 'Alice'}
  // more rows...
])

/**
 * Define what will happen when event 'haha' is selected.
 * The effect is an SQL statement, and :data is the data of the event.
 */
ctx.effect('haha', `INSERT INTO b(id, hahaData, owner, done) VALUES ('a' || CAST(:data AS INT), :data, 'alice', FALSE)`)

/**
 * Define what will happen when event 'doB' is selected.
 * The effect is a function, which can read the context and change it.
 */
ctx.effect('doB', function (db, e) {
  // a function and not an SQL string, since which statement runs depends on what it reads
  const small = db.query(`SELECT id FROM b WHERE NOT done AND hahaData < 5`)
  if (small.length > 0) {
    db.exec(`UPDATE b SET done = TRUE WHERE hahaData < 5`)
  } else {
    db.exec(`UPDATE b SET done = TRUE`)
  }
})

/**
 * Define queries
 */
ctx.query('B.All', `SELECT * FROM b`)
ctx.query('B.<5', `SELECT * FROM b WHERE hahaData < 5`)
