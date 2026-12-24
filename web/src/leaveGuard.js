// SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka
// Protecting unsaved changes on an address change. The listener is registered when the module loads, i.e. before the app
// routing: for hashchange the browser calls listeners in registration order and the page would disappear meanwhile otherwise.
let check = null
let here = location.hash

window.addEventListener('hashchange', (e) => {
  const target = location.hash
  if (check?.(target)) {
    e.stopImmediatePropagation()
    history.replaceState(history.state, '', here || location.pathname + location.search)
    return
  }
  here = target
})

/** [blocks] gets the target address; true = stay in place. Returns a function that removes the protection. */
export function guardLeave(blocks) {
  check = blocks
  return () => {
    if (check === blocks) check = null
  }
}
