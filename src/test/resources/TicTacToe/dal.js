/* global ctx */

const forks = [
  {
    name: '22',
    x: [[{ i: 1, j: 2 }, { i: 2, j: 0 }], [{ i: 2, j: 1 }, { i: 0, j: 2 }], [{ i: 1, j: 2 }, { i: 2, j: 1 }]],
    block: [{ i: 2, j: 2 }, { i: 0, j: 2 }, { i: 2, j: 0 }]
  },
  {
    name: '02',
    x: [[{ i: 1, j: 2 }, { i: 0, j: 0 }], [{ i: 0, j: 1 }, { i: 2, j: 2 }], [{ i: 1, j: 2 }, { i: 0, j: 1 }]],
    block: [{ i: 0, j: 2 }, { i: 0, j: 0 }, { i: 2, j: 2 }]
  },
  {
    name: '20',
    x: [[{ i: 1, j: 0 }, { i: 2, j: 2 }], [{ i: 2, j: 1 }, { i: 0, j: 0 }], [{ i: 2, j: 1 }, { i: 1, j: 0 }]],
    block: [{ i: 2, j: 0 }, { i: 0, j: 0 }, { i: 2, j: 2 }]
  },
  {
    name: '00',
    x: [[{ i: 0, j: 1 }, { i: 2, j: 0 }], [{ i: 1, j: 0 }, { i: 0, j: 2 }], [{ i: 0, j: 1 }, { i: 1, j: 0 }]],
    block: [{ i: 0, j: 0 }, { i: 0, j: 2 }, { i: 2, j: 0 }]
  },
  {
    name: 'diag',
    x: [[{ i: 0, j: 2 }, { i: 2, j: 0 }], [{ i: 0, j: 0 }, { i: 2, j: 2 }]],
    block: [{ i: 0, j: 1 }, { i: 1, j: 0 }, { i: 2, j: 1 }, { i: 1, j: 2 }]
  }
]

ctx.schema(`
  CREATE TABLE cell(id VARCHAR PRIMARY KEY, i INT, j INT);
  CREATE TABLE line(id VARCHAR PRIMARY KEY);
  CREATE TABLE line_cell(line VARCHAR, i INT, j INT, PRIMARY KEY(line, i, j));
  CREATE TABLE fork(id VARCHAR PRIMARY KEY, x1i INT, x1j INT, x2i INT, x2j INT, bi INT, bj INT)
`)

ctx.query('Cell.All', `SELECT * FROM cell`)
ctx.query('Cell.Center', `SELECT * FROM cell WHERE i = 1 AND j = 1`)
ctx.query('Cell.Corner', `SELECT * FROM cell WHERE i <> 1 AND j <> 1`)
ctx.query('Cell.Sides', `SELECT * FROM cell WHERE (i = 1) <> (j = 1)`)
ctx.query('Line.All', `SELECT * FROM line`)
ctx.query('Fork.All', `SELECT * FROM fork`)

const cellRows = []
const lineRows = []
const lineCellRows = []

function addLine(id, coordinates) {
  lineRows.push({ id: id })
  coordinates.forEach(c => lineCellRows.push({ line: id, i: c[0], j: c[1] }))
}

for (let i = 0; i < 3; i++) {
  addLine('line_row_' + i, [[i, 0], [i, 1], [i, 2]])
  addLine('line_col_' + i, [[0, i], [1, i], [2, i]])
  for (let j = 0; j < 3; j++) {
    cellRows.push({ id: 'cell(' + i + ',' + j + ')', i: i, j: j })
  }
}
addLine('line_diag_0', [[0, 0], [1, 1], [2, 2]])
addLine('line_diag_1', [[2, 0], [1, 1], [0, 2]])

const forkRows = []
forks.forEach(function (f) {
  for (let i = 0; i < f.x.length; i++)
    for (let j = 0; j < f.block.length; j++)
      forkRows.push({
        id: f.name + '_' + i + '_' + j,
        x1i: f.x[i][0].i, x1j: f.x[i][0].j,
        x2i: f.x[i][1].i, x2j: f.x[i][1].j,
        bi: f.block[j].i, bj: f.block[j].j
      })
})

ctx.populate('cell', cellRows)
ctx.populate('line', lineRows)
ctx.populate('line_cell', lineCellRows)
ctx.populate('fork', forkRows)
