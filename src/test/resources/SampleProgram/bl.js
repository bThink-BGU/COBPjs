/* global ctx, bthread, sync, Event, bp */

/**
 * A b-thread that is not bound to any context.
 * It requests haha(5) and then haha(3), whose effect adds the rows a5 and a3 to table b.
 * The live copies below request doB.
 */
bthread("test", function () {
  sync({request: Event("haha", 5)})
  sync({request: Event("haha", 3)})
  let entity = ctx.runQuery(
    `SELECT b.id, b.hahaData, o.name AS ownerName FROM b JOIN owner o ON o.id = b.owner WHERE b.id = :id`,
    {id: 'a5'})[0]
  bp.log.info('entity with id "a5": {0}', entity)
})

/**
 * A b-thread that is bound to the {@name B.All} query.
 * A live copy of this b-thread will be spawned for each new answer to the query 'B.All'.
 * The answer will be passed to the {@param entity} parameter of the function.
 */
ctx.bthread('do something with b objects', 'B.All', function (entity) {
  bp.log.info('{0}: {1}', bp.thread.name, entity)
  bp.log.info('{0}: {1}', bp.thread.name)
  sync({request: Event("doB")})
})

/**
 * A b-thread that is bound to the {@name B.<5} query.
 */
ctx.bthread('do something with b objects with hahaData smaller than 5', 'B.<5', function (entity) {
  bp.log.info('{0}: {1}', bp.thread.name, entity)
  sync({request: Event("doB")})
})
