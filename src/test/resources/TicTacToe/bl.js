/* global ctx, bthread, sync, Event, bp */

//#region HELPER FUNCTIONS
function getCell(i, j) {
  return { i: i, j: j }
}

function opposite(c) {
  return getCell(2 - c.i, 2 - c.j)
}

/** The cells of a line, as the plain objects that X and O events carry. */
function getLineCells(l) {
  return ctx.runQuery('SELECT i, j FROM line_cell WHERE line = :id ORDER BY i, j', l).map(c => getCell(c.i, c.j))
}

/** The two cells that fork, and the one that blocks or completes the fork. */
function getForkCells(f) {
  return [getCell(f.x1i, f.x1j), getCell(f.x2i, f.x2j), getCell(f.bi, f.bj)]
}

//#endregion HELPER FUNCTIONS

//#region EventSets
// Represents Enforce Turns
const move = bp.EventSet('MoveEvents', function (e) {
  return ['X', 'O'].includes(String(e.name))
})
const XEvents = bp.EventSet('XEvents', function (e) {
  return e.name == 'X'
})
const OEvents = bp.EventSet('OEvents', function (e) {
  return e.name == 'O'
})
const EndGame = bp.EventSet('EndGame', function (e) {
  return ['OWin', 'XWin', 'Draw'].includes(String(e.name))
})
//#endregion EventSets

//#region GAME RULES

//block X,O on nonempty cell
ctx.bthread('Click to X', 'Cell.All', function (c) {
  const location = getCell(c.i, c.j)
  sync({ waitFor: Event('Click(' + c.i + ',' + c.j + ')') })
  sync({ request: Event('X', location) })
})

//block X,O on nonempty cell
ctx.bthread('block X,O on nonempty cell', 'Cell.All', function (c) {
  const location = getCell(c.i, c.j)
  sync({ waitFor: [Event('X', location), Event('O', location)] })
  sync({ block: [Event('X', location), Event('O', location)] })
})

bthread('EnforceTurnsXO', function () {
  while (true) {
    sync({ waitFor: XEvents, block: OEvents })
    sync({ waitFor: OEvents, block: XEvents })
  }
})

// Represents when the game ends
bthread('block moves on endgame', function () {
  sync({ waitFor: EndGame })
  sync({ block: bp.all })
})

// Represents when it is a draw
bthread('DetectDraw', function () {
  for (let i = 0; i < 9; i++) {
    sync({ waitFor: move })
  }
  sync({ request: Event('Draw') }, 90)
})

// Represents when X wins
ctx.bthread('DetectXWin', 'Line.All', function (l) {
  const cells = getLineCells(l)
  const events = cells.map(c => Event('X', c))
  for (let c = 0; c < 3; c++) {
    sync({ waitFor: events })
  }
  sync({ request: Event('XWin') }, 100)
})

// Represents when O wins
ctx.bthread('DetectOWin', 'Line.All', function (l) {
  const cells = getLineCells(l)
  const events = cells.map(c => Event('O', c))
  for (let c = 0; c < 3; c++) {
    sync({ waitFor: events })
  }
  sync({ request: Event('OWin') }, 100)
})

//#endregion GAME RULES


//#region PLAYER O STRATEGY

//1) Win: If the player has two in a row, they can place a third to get three in a row.
ctx.bthread('AddThirdO', 'Line.All', function (l) {
  const cells = getLineCells(l)
  const events = cells.map(c => Event('O', c))
  sync({ waitFor: events })
  sync({ waitFor: events })
  sync({ request: events }, 50)
})

//2) Block: If the opponent has two in a row, the player must play the third themselves to block the opponent.
ctx.bthread('PreventThirdX', 'Line.All', function (l) {
  const cells = getLineCells(l)
  const OEvents = cells.map(c => Event('O', c))
  const XEvents = cells.map(c => Event('X', c))
  sync({ waitFor: XEvents })
  sync({ waitFor: XEvents })
  sync({ request: OEvents }, 45)
})

//3) Fork: Create an opportunity where the player has two ways to win (two non-blocked lines of 2).
ctx.bthread('create fork', 'Fork.All', function (f) {
  const cells = getForkCells(f)
  sync({ waitFor: [Event('O', cells[0]), Event('O', cells[1])] })
  sync({ waitFor: [Event('O', cells[0]), Event('O', cells[1])] })
  sync({ request: Event('O', cells[2]) }, 40)
})


/*4) Blocking an opponent's fork:
If there is only one possible fork for the opponent, the player should block it.
Otherwise, the player should block all forks in any way that simultaneously allows them to create two in a row.
Otherwise, the player should create a two in a row to force the opponent into defending, as long as it doesn't result in them creating a fork.
For example, if "X" has two opposite corners and "O" has the center, "O" must not play a corner move in order to win.
(Playing a corner move in this scenario creates a fork for "X" to win.)*/
ctx.bthread('block fork', 'Fork.All', function (f) {
  const cells = getForkCells(f)
  sync({ waitFor: [Event('X', cells[0]), Event('X', cells[1])] })
  sync({ waitFor: [Event('X', cells[0]), Event('X', cells[1])] })
  sync({ request: Event('O', cells[2]) }, 35)
})

/*5) Center: A player marks the center.
(If it is the first move of the game, playing a corner move gives the second player more opportunities to make a mistake and may therefore be the better choice; however, it makes no difference between perfect players.)*/
ctx.bthread('Center', 'Cell.Center', function (c) {
  const location = getCell(c.i, c.j)
  sync({ request: Event('O', location) }, 30)
})

//6) Opposite corner: If the opponent is in the corner, the player plays the opposite corner.
ctx.bthread('Opposite corner', 'Cell.Corner', function (c) {
  const location = getCell(c.i, c.j)
  sync({ waitFor: Event('O', location) })
  sync({ request: Event('O', opposite(location)) }, 25)
})

//7) Empty corner: The player plays in a corner square.
ctx.bthread('Empty corner', 'Cell.Corner', function (c) {
  const location = getCell(c.i, c.j)
  sync({ request: Event('O', location) }, 20)
})

//8) Empty side: The player plays in a middle square on any of the 4 sides.
ctx.bthread('Empty sides', 'Cell.Sides', function (c) {
  const location = getCell(c.i, c.j)
  sync({ request: Event('O', location) }, 15)
})


ctx.bthread('O doesnt miss win', 'Line.All', function (l) {
  const cells = getLineCells(l)
  const oEevents = cells.map(c => Event('O', c))
  const xEevents = cells.map(c => Event('X', c))
  let e = ''
  sync({ waitFor: oEevents, interrupt: xEevents })
  sync({ waitFor: oEevents, interrupt: xEevents })
  sync({ waitFor: XEvents, interrupt: xEevents })
  e = sync({ waitFor: OEvents }).data
  if (cells.includes(e)) return
  e = ''
  e = sync({ waitFor: bp.all }).name
  // bp.log.info(e)
  // bp.log.info(cells)
  bp.ASSERT(e == 'OWin', 'O could have won and did not')
})

bthread('NoXWin', function () {
  sync({ waitFor: bp.Event('XWin') })
  bp.ASSERT(false, 'Found a trace where X wins.')
})
