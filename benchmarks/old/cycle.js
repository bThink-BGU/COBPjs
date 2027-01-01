/* global bthread, sync, Event */

// A cycle of two states and two edges. It defines no query or effect.

bthread('switch', function () {
  while (true) {
    sync({ request: Event('on') })
    sync({ request: Event('off') })
  }
})