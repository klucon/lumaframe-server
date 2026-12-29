<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- The context menu for the whole web: right click, long press or the Menu key over a title, channel
     and programme. A title and channel are recognised by the link, a programme by the data-station / data-start attributes. The server decides the actions.
     Shift + right click leaves the browser menu. The popover and dialog are visible even in the full-screen player. -->
<script>
  import { tick } from 'svelte'
  import { api } from './api.js'
  import Icon from './Icon.svelte'
  import InfoCard from './InfoCard.svelte'
  import CastPicker from './CastPicker.svelte'
  import TogetherDialog from './TogetherDialog.svelte'
  import { nextUnwatched } from './episodes.js'
  import { playQueue } from './queue.svelte.js'
  import { imageSrc } from './vod.js'
  import { recordingsChanged } from './recordings.js'
  import { remindersChanged } from './reminders.js'

  let { tx } = $props()
  const ICONS = { play: 'play', resume: 'play', restart: 'repeat', watch: 'tv', 'favorite-add': 'heart', 'favorite-remove': 'heart', 'mark-played': 'check', 'mark-unplayed': 'close', remind: 'bell', forget: 'bell', record: 'record', 'record-cancel': 'stop', 'record-all': 'repeat', 'record-all-cancel': 'repeat', 'open-series': 'episodes', search: 'search', info: 'info', 'continue-remove': 'close', 'edit-metadata': 'edit', 'metadata-history': 'clock', identify: 'scan', 'refresh-metadata': 'repeat', subtitles: 'subtitles', 'play-from-here': 'layers', cast: 'cast', together: 'users', 'open-season': 'list', 'media-info': 'video', download: 'download', unidentify: 'close', 'lock-metadata': 'lock', 'unlock-metadata': 'unlock', 'open-media-manager': 'film' }
  // Groups like in Emby and Jellyfin (big test 27. 12.): a line between playing, my list and state, go to, download and administration.
  const GROUP = { play: 1, resume: 1, restart: 1, 'play-from-here': 1, cast: 1, together: 1, watch: 1, 'favorite-add': 2, 'favorite-remove': 2, 'mark-played': 2, 'mark-unplayed': 2, 'continue-remove': 2, remind: 2, forget: 2, 'evening-add': 2, 'evening-remove': 2, record: 2, 'record-cancel': 2, 'record-all': 2, 'record-all-cancel': 2, 'open-series': 3, 'open-season': 3, info: 3, 'media-info': 3, search: 3, download: 4 }
  const groupOf = (id) => GROUP[id] ?? 5
  let head = $state(null)
  let castFor = $state(null)
  let togetherFor = $state(null)
  const HOLD = 500
  const DRIFT = 10

  let target = $state(null)
  let actions = $state(null)
  let place = $state({ x: 0, y: 0 })
  let menu = $state(null)
  let card = $state(null)
  let message = $state('')
  let opener = null
  let request = 0

  /** What was clicked: {item} | {station} | {station, start, stop, title}; null = the browser menu. */
  function find(node) {
    const el = node?.closest?.('[data-station], a[href]')
    if (!el) return null
    const name = (el.querySelector('.poster-title, .live-name, strong')?.textContent ?? el.title ?? '').trim()
    const { station, start, stop, title } = el.dataset
    if (station) return { el, station: Number(station), start, stop, title, name: title ?? name }
    const m = /^#\/(item|play|live)\/(\d+)/.exec(el.getAttribute('href'))
    return m && { el, name, [m[1] === 'live' ? 'station' : 'item']: Number(m[2]) }
  }
  const labelOf = (a) => (target.station && tx.actions.station[a.id]) || tx.actions[a.id] || a.label

  async function open(found, x, y) {
    const id = ++request
    target = found
    opener = found.el
    actions = null
    place = { x, y }
    await tick()
    if (id !== request || !menu) return
    menu.showPopover()
    const { item, station, start } = found
    head = null
    // The header: poster, title and year of the title (like Emby).
    if (item) api.item(item).then((d) => id === request && (head = { image: d.item.image, title: d.item.title, year: d.item.year, detail: d })).catch(() => {})
    try {
      const list = await api.actions({ item, station, start })
      if (id !== request) return
      actions = list
    } catch (e) {
      if (id === request) {
        close()
        say(e.message)
      }
      return
    }
    await tick()
    if (id !== request || !menu) return
    // The menu stays entirely in the window.
    const box = menu.getBoundingClientRect()
    place = { x: Math.max(8, Math.min(x, innerWidth - box.width - 8)), y: Math.max(8, Math.min(y, innerHeight - box.height - 8)) }
    menu.querySelector('button')?.focus({ preventScroll: true })
  }
  function close(refocus = false) {
    if (!target) return
    request++
    target = null
    actions = null
    if (refocus) opener?.focus?.({ preventScroll: true })
  }
  let messageTimer
  function say(text) {
    message = text
    clearTimeout(messageTimer)
    messageTimer = setTimeout(() => (message = ''), 3000)
  }

  // ⋯ on a card (Poster): the same menu under the button.
  function fromButton(e) {
    const found = find(e.detail.el)
    if (found) open(found, e.detail.x, e.detail.y)
  }
  /** Title administration opens on the title page (the editor, history, subtitles) or in the Media manager (identification). */
  function administer(id, open) {
    sessionStorage.setItem('lumaframe.itemAdmin', JSON.stringify({ id, open }))
    if (location.hash.startsWith(`#/item/${id}`)) window.dispatchEvent(new Event('lf-item-admin'))
    else location.hash = `#/item/${id}`
  }
  const identifyItem = (id) => focusMedia(id, true)
  async function focusMedia(id, identify) {
    const { item } = await api.item(id)
    sessionStorage.setItem('lumaframe.mediaFocus', JSON.stringify({ library: item.libraryId, q: item.title, item: identify ? id : null }))
    location.hash = '#/admin/identify'
  }
  // Play all from here: a movie or video with the next ones of the library by title, an episode with the rest of the series.
  async function playFromHere(id) {
    const d = await api.item(id)
    const queue = d.item.kind === 'episode' && d.seriesId ? { item: d.seriesId, start: id } : { library: d.item.libraryId, start: id }
    if (!(await playQueue(queue))) say(tx.play.nothing)
  }
  async function download(id) {
    const file = (await api.item(id)).files[0]
    if (file) location.assign(`api/v1/files/${file.id}/stream?download=1`)
  }
  async function unlockAll(id) {
    const { fields } = await api.admin.itemMetadata(id)
    for (const f of fields.filter((f) => f.locked)) await api.admin.unlockItemMetadata(id, f.name)
  }

  function contextmenu(e) {
    if (e.shiftKey) return
    const found = find(e.target)
    if (!found) {
      if (menu?.contains(e.target)) e.preventDefault()
      return
    }
    e.preventDefault()
    if (held) return // the long press already opened the menu
    clearTimeout(holdTimer)
    held = e.pointerType === 'touch'
    const box = found.el.getBoundingClientRect()
    // From the keyboard there are no coordinates: the menu opens at the element.
    if (!e.clientX && !e.clientY) open(found, box.left + 12, box.top + 12)
    else open(found, e.clientX, e.clientY)
  }

  // Long press: Android sends contextmenu itself, Safari on iPhone does not.
  let holdTimer
  let held = false
  let from = null
  function touchstart(e) {
    held = false
    clearTimeout(holdTimer)
    if (e.touches.length !== 1) return
    const found = find(e.target)
    if (!found) return
    const { clientX: x, clientY: y } = e.touches[0]
    from = { x, y }
    holdTimer = setTimeout(() => {
      held = true
      open(found, x, y)
    }, HOLD)
  }
  function touchmove(e) {
    const t = e.touches[0]
    if (from && Math.hypot(t.clientX - from.x, t.clientY - from.y) > DRIFT) clearTimeout(holdTimer)
  }
  function touchend(e) {
    clearTimeout(holdTimer)
    if (held && e.cancelable) e.preventDefault() // after a long press the link does not open
    setTimeout(() => (held = false))
  }
  $effect(() => {
    const options = { capture: true, passive: false }
    const outside = (e) => target && !menu?.contains(e.target) && close()
    document.addEventListener('contextmenu', contextmenu, true)
    document.addEventListener('touchstart', touchstart, { capture: true, passive: true })
    document.addEventListener('touchmove', touchmove, { capture: true, passive: true })
    document.addEventListener('touchend', touchend, options)
    document.addEventListener('touchcancel', touchend, options)
    document.addEventListener('pointerdown', outside, true)
    document.addEventListener('wheel', outside, { capture: true, passive: true })
    return () => {
      document.removeEventListener('contextmenu', contextmenu, true)
      document.removeEventListener('touchstart', touchstart, true)
      document.removeEventListener('touchmove', touchmove, true)
      document.removeEventListener('touchend', touchend, true)
      document.removeEventListener('touchcancel', touchend, true)
      document.removeEventListener('pointerdown', outside, true)
      document.removeEventListener('wheel', outside, true)
      clearTimeout(holdTimer)
      clearTimeout(messageTimer)
    }
  })

  function keydown(e) {
    if (!target && !card) return
    e.stopPropagation() // menu and card keys do not control the player below them
    if (!target) return
    const buttons = [...(menu?.querySelectorAll('button') ?? [])]
    const step = { ArrowDown: 1, ArrowUp: -1 }[e.key]
    if (e.key === 'Escape' || e.key === 'Tab') {
      e.preventDefault()
      close(true)
    } else if (step && buttons.length) {
      e.preventDefault()
      buttons[(buttons.indexOf(document.activeElement) + step + buttons.length) % buttons.length].focus()
    }
  }

  async function playItem(id) {
    const detail = await api.item(id)
    const { kind } = detail.item
    if (kind !== 'series' && kind !== 'season') return void (location.hash = `#/play/${id}`)
    // The same as on the title page: the episode in progress, otherwise the next one after the last watched.
    const series = kind === 'series' ? id : detail.seriesId ?? id
    const next = kind === 'series' ? (await api.nextUp({ series: id }))[0]?.item : nextUnwatched(detail.children, detail.childrenUserData) ?? detail.children[0]
    if (!(await playQueue({ item: series, start: next?.id }))) say(tx.play.nothing)
  }
  async function run(action) {
    const t = target
    close()
    const changed = () => window.dispatchEvent(new Event('lf-changed'))
    const favorite = (on) => (t.station ? api.favorites.station(t.station, on) : api.favorites.item(t.item, on))
    const go = {
      play: () => playItem(t.item),
      resume: () => (location.hash = `#/play/${t.item}`),
      restart: () => (location.hash = `#/play/${t.item}?t=0`),
      watch: () => (location.hash = `#/live/${t.station}`),
      'open-series': async () => (location.hash = `#/item/${(await api.item(t.item)).seriesId}`),
      search: () => (location.hash = '#/search?q=' + encodeURIComponent(t.title ?? t.name)),
      info: () => (card = t),
      'edit-metadata': () => administer(t.item, 'edit'),
      'metadata-history': () => administer(t.item, 'history'),
      subtitles: () => administer(t.item, 'subtitles'),
      identify: () => identifyItem(t.item),
      'open-media-manager': () => focusMedia(t.item, false),
      'play-from-here': () => playFromHere(t.item),
      cast: () => (castFor = t.item),
      together: () => (togetherFor = t.item),
      'open-season': async () => (location.hash = `#/item/${(await api.item(t.item)).parentId}`),
      'media-info': () => administer(t.item, 'media'),
      download: () => download(t.item),
    }[action.id]
    const change = {
      'favorite-add': () => favorite(true),
      'favorite-remove': () => favorite(false),
      'mark-played': () => api.setPlayed(t.item, true),
      'mark-unplayed': () => api.setPlayed(t.item, false),
      'continue-remove': () => api.removeContinue(t.item),
      'refresh-metadata': () => api.admin.reloadItem(t.item),
      unidentify: () => api.admin.unidentify(t.item),
      'lock-metadata': () => api.admin.lockItemMetadata(t.item),
      'unlock-metadata': () => unlockAll(t.item),
      remind: () => api.live.remind(t.station, t),
      forget: () => api.live.forget(t.station, t.start),
      'evening-add': () => api.live.remind(t.station, t, true),
      'evening-remove': () => api.live.remind(t.station, t, false),
      record: () => api.live.record(t.station, t.start),
      'record-cancel': () => api.live.cancelRecording(t.station, t.start),
      'record-all': () => api.live.record(t.station, t.start, true),
      'record-all-cancel': () => api.live.cancelRecording(t.station, t.start, true),
    }[action.id]
    try {
      if (go) return await go()
      if (!change) return
      await change()
      say(tx.actions.done[action.id])
      if (['remind', 'forget', 'evening-add', 'evening-remove'].includes(action.id)) remindersChanged()
      else if (action.id.startsWith('record')) recordingsChanged()
      else changed()
      if (action.id === 'remind' && 'Notification' in window && Notification.permission === 'default') await Notification.requestPermission().catch(() => {})
    } catch (e) {
      say(e.message)
    }
  }
  /** The message after an action is in the top layer, so it is visible even over full screen. */
  const showTop = (node) => node.showPopover()
</script>

<svelte:window onlf-menu={fromButton} onlf-say={(e) => say(e.detail)} onkeydowncapture={keydown} onhashchange={() => { close(); card = null }} onresize={() => close()} />

{#if target}
  <div class="ctx" popover="manual" role="menu" tabindex="-1" aria-label={target.name || tx.actions.title} bind:this={menu} style="left: {place.x}px; top: {place.y}px">
    {#if head}
      <div class="ctx-head">
        {#if head.image}<img src={imageSrc(head.image, 120)} alt="" />{/if}
        <span><strong>{head.title}</strong>{#if head.year}<span class="muted small">{head.year}</span>{/if}</span>
      </div>
    {:else if target.name}<span class="ctx-title">{target.name}</span>{/if}
    {#each actions ?? [] as a, i (a.id)}
      {#if i > 0 && groupOf(a.id) !== groupOf(actions[i - 1].id)}<hr class="ctx-sep" />{/if}
      <button role="menuitem" onclick={() => run(a)}><Icon name={ICONS[a.id] ?? 'dot'} size={18} /><span>{labelOf(a)}</span></button>
    {:else}
      <span class="ctx-wait">{tx.actions.loading}</span>
    {/each}
  </div>
{/if}
{#if message}<div class="ctx-message" popover="manual" role="status" use:showTop>{message}</div>{/if}
{#if castFor}<CastPicker {tx} itemId={castFor} onclose={() => (castFor = null)} />{/if}
{#if togetherFor}<TogetherDialog {tx} itemId={togetherFor} position={0} onclose={() => (togetherFor = null)} />{/if}
{#if card}<InfoCard {tx} target={card} onclose={() => { card = null; opener?.focus?.({ preventScroll: true }) }} />{/if}
