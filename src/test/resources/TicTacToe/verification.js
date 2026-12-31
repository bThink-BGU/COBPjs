/* global ctx, sync, Event */

ctx.bthread("simulate x", "Cell.All", function (cell) {
  sync({request: Event("X", {i: cell.i, j: cell.j})})
})
