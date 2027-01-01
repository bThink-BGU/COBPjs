/* global bthread, sync, Event */

// Three b-threads that do not concern each other, each requesting its own event once. The states of the program
// are the subsets of the events that already happened: 8 states and 12 edges. It defines no query or effect.

bthread('a', function () {
  sync({ request: Event('a') })
})
bthread('b', function () {
  sync({ request: Event('b') })
})
bthread('c', function () {
  sync({ request: Event('c') })
})