/* global ctx, sync, Event */

// the X player of runs without the UI, and of verification
ctx.bthread("simulate x", "Cell.All", function (cell) {
  sync({request: Event("X", {i: cell.i, j: cell.j})})
})
