<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- The main window after sign-in: the top bar (Home, libraries, account); content by the address #/, #/library/N, #/item/N, #/play/N. -->
<script>
  import ExternalVideo from './ExternalVideo.svelte'
  import ExternalVideoPlayer from './ExternalVideoPlayer.svelte'
  import VodTitle from './VodTitle.svelte'
  import LiveTv from './LiveTv.svelte'
  import Radio from './Radio.svelte'
  import { ADDON_TYPES } from './types.js'
  import LivePlayer from './LivePlayer.svelte'
  import { sourceKey, uniqueSources, vodSource } from './vod.js'
  import Icon from './Icon.svelte'
  import { api, ApiError } from './api.js'
  import { onDestroy } from 'svelte'
  import Library from './Library.svelte'
  import Collection from './Collection.svelte'
  import Folders from './Folders.svelte'
  import Timeline from './Timeline.svelte'
  import Memories from './Memories.svelte'
  import Search from './Search.svelte'
  import { reloadIfUpdated } from './version.js'
  import { playQueue } from './queue.svelte.js'
  import { playAudiobook } from './audio.svelte.js'
  const pad = (n) => String(n ?? 0).padStart(2, '0')
  const episodeCode = (e) => `S${pad(e.season)}E${pad(e.episode)}`
  import Item from './Item.svelte'
  import Person from './Person.svelte'
  import Poster from './Poster.svelte'
  import { qualityBadge } from './media.js'
  import { together, joinTogether, leaveTogether } from './together.svelte.js'
  import Player from './Player.svelte'
  import Remote from './Remote.svelte'
  import Stats from './Stats.svelte'
  import { startReceiver, playHash } from './remote.svelte.js'
  import { onDestroy as onLeave } from 'svelte'
  import { clock, plural } from './i18n.js'
  import Row from './Row.svelte'
  import Reader from './Reader.svelte'
  import Display from './Display.svelte'
  import Pair from './Pair.svelte'
  import Hero from './Hero.svelte'
  import NotificationBell from './NotificationBell.svelte'
  import { pinType } from './pin.js'
  import ReminderToast from './ReminderToast.svelte'
  import ContextMenu from './ContextMenu.svelte'
  import { fade } from 'svelte/transition'

  let { tx, user, profile = null, onswitch, onadmin, onaccount, onlogout } = $props()
  // The account menu: items alphabetically by the UI language, Sign out always last.
  const accountMenu = $derived(
    [
      hasProfiles && { label: tx.profiles.switch, icon: 'users', run: onswitch },
      owner && user.role === 'admin' && { label: tx.home.manage, icon: 'dashboard', run: onadmin },
      owner && { label: tx.admin.pages.account[0], icon: 'account', run: onaccount },
      { label: tx.stats.menu, icon: 'activity', href: '#/stats' },
      // Pairing gives the device a main profile session – the server rejects it for a restricted profile.
      owner && { label: tx.pair.menu, icon: 'tv', href: '#/pair' },
      // Vault: hidden libraries behind a PIN
      vault?.available && (vault.unlocked ? { label: tx.vault.lock, icon: 'key', run: lockVault } : { label: tx.vault.unlock, icon: 'key', run: () => (vaultPrompt = true) }),
    ]
      .filter(Boolean)
      .sort((a, b) => a.label.localeCompare(b.label, tx.code)),
  )
  const owner = $derived(profile === null)
  const shownName = $derived(profile?.name ?? user.displayName)
  let playerHost = $state(null)
  let hasProfiles = $state(false)
  let libraries = $state(null)
  let vault = $state(null)
  let vaultPrompt = $state(false)
  let vaultPin = $state('')
  let vaultError = $state('')
  api.vault.state().then((v) => (vault = v)).catch(() => {})
  async function unlockVault(e) {
    e.preventDefault()
    try {
      await api.vault.unlock(vaultPin)
      location.reload()
    } catch (err) {
      vaultError = err.message ?? String(err)
      vaultPin = ''
    }
  }
  async function lockVault() {
    await api.vault.lock().catch(() => {})
    location.reload()
  }
  let nextUp = $state([])

  // Simple routing by the part of the address after # (Back and page reload work).
  function parseRoute() {
    const external = location.hash.match(/^#\/vod\/(title|play)\/([a-z0-9-]+)\/([a-f0-9-]{36})(?:\?(.*))?$/)
    if (external) {
      const q = new URLSearchParams(external[4] ?? '')
      const providerId = q.get('providerId')
      return { name: 'vod-' + external[1], source: external[2] + ':' + external[3] + (providerId ? ':' + providerId : ''), vod: q.getAll('vod') }
    }
    const display = location.hash.match(/^#\/display(?:\/(\d+))?$/)
    if (display) return { name: 'display', id: display[1] ? Number(display[1]) : null }
    const room = location.hash.match(/^#\/together\/([A-Za-z0-9]{6})$/)
    if (room) return { name: 'together', code: room[1] }
    const remote = location.hash.match(/^#\/remote\/([a-f0-9]{1,64})$/)
    if (remote) return { name: 'remote', target: remote[1] }
    const stats = location.hash.match(/^#\/stats(?:\/(\d{4}))?$/)
    if (stats) return { name: 'stats', year: stats[1] ? Number(stats[1]) : null }
    const live = location.hash.match(/^#\/live\/(\d+)$/)
    if (live) return { name: 'live', id: Number(live[1]) }
    const vod = location.hash.match(/^#\/vod(?:\/([a-z0-9-]+))?$/)
    if (vod) return { name: 'vod', id: vod[1] }
    const pair = location.hash.match(/^#\/pair(?:\?(.*))?$/)
    if (pair) return { name: 'pair', code: new URLSearchParams(pair[1] ?? '').get('code') ?? '' }
    const s = location.hash.match(/^#\/search(?:\?(.*))?$/)
    if (s) {
      const q = new URLSearchParams(s[1] ?? '')
      return { name: 'search', id: null, q: q.get('q') ?? '', person: q.get('person') ?? '' }
    }
    const m = location.hash.match(/^#\/(library|item|play|person|collection|read)\/(\d+)(?:\?(.*))?/)
    if (!m) return { name: 'home', id: null, genre: '', sort: '', folder: '', sub: '', view: '', month: '', file: null, t: null }
    const q = new URLSearchParams(m[3] ?? '')
    return { name: m[1], id: Number(m[2]), genre: q.get('genre') ?? '', sort: q.get('sort') ?? '', folder: q.get('folder') ?? '', sub: q.get('sub') ?? '', view: q.get('view') ?? '', month: q.get('month') ?? '', event: /^\d{4}-\d{2}-\d{2}\/\d{4}-\d{2}-\d{2}$/.test(q.get('event') ?? '') ? q.get('event') : '', file: q.get('file') ? Number(q.get('file')) : null, t: q.get('t') ? Number(q.get('t')) : null, vod: q.getAll('vod'), author: q.get('author') ?? '', series: q.get('series') ?? '', copies: q.getAll('copy').filter((v) => /^\d+$/.test(v)).map(Number).filter((id) => id !== Number(m[2])) }
  }
  let route = $state(parseRoute())
  // An invitation link #/together/CODE: join the room, then its title opens at the room position.
  let roomError = $state('')
  async function openRoom(code) {
    roomError = ''
    try {
      await joinTogether(code)
    } catch (e) {
      roomError = e?.status === 403 ? tx.together.notVisible : tx.together.noRoom
    }
  }
  if (route.name === 'together') openRoom(route.code)
  // The Play on… / Continue on… receiver: another device starts a title here or stops the player.
  const stopReceiver = startReceiver((c) => {
    if (c.type === 'play') location.hash = playHash(c)
    else if (c.type === 'stop' && route.name === 'play') history.back()
  })
  onLeave(stopReceiver)
  // Continue here: what is playing on another device of the account.
  let elsewhere = $state([])
  async function loadElsewhere() {
    try {
      elsewhere = (await api.remoteTargets()).filter((t) => t.item)
    } catch {
      elsewhere = []
    }
  }
  async function continueHere(t) {
    try {
      const now = await api.remoteCommand(t.id, { type: 'stop' })
      location.hash = playHash({ itemId: t.item.id, positionMs: (now ?? t).positionMs })
    } catch {
      location.hash = playHash({ itemId: t.item.id, positionMs: t.positionMs })
    }
  }
  $effect(() => {
    if (route.name === 'home') loadElsewhere()
  })
  function routeChanged() {
    navOpen = false
    route = parseRoute()
    // Watching together ends by leaving the player (the next title of the room opens a player again).
    if (together.code && route.name !== 'play' && route.name !== 'together') leaveTogether()
    if (route.name === 'together') openRoom(route.code)
    loadVideoAddons()
    reloadIfUpdated(route.name === 'play' || route.name === 'vod-play')
    window.scrollTo(0, 0)
    if (route.name === 'home') load()
  }
  const currentLibrary = $derived(route.name === 'library' ? libraries?.find((l) => l.id === route.id) : null)
  let error = $state('')
  let menu = $state(false)
  // Mobile: the main menu behind the hamburger icon, closed by the cross or by choosing an item.
  let navOpen = $state(false)
  let videoAddons = $state([])
  const primaryVod = $derived(route.source ? vodSource(route.source, videoAddons) : null)
  const relatedVod = $derived(uniqueSources((route.vod ?? []).map((key) => vodSource(key, videoAddons)).filter(Boolean)).filter((source) => !primaryVod || sourceKey(source) !== sourceKey(primaryVod)))
  let videoRequest = 0
  function loadVideoAddons() {
    const request = ++videoRequest
    api.vod.providers().then((addons) => {
      if (request !== videoRequest) return
      if (JSON.stringify(addons) !== JSON.stringify(videoAddons)) videoAddons = addons
    }).catch(() => {
      if (request === videoRequest) videoAddons = []
    })
  }
  loadVideoAddons()

  // Library type icons (simple outlines, 24×24).
  const ICONS = {
    movies: 'M4 5h16v14H4zM8 5v14M16 5v14M4 9h4M4 15h4M16 9h4M16 15h4',
    shows: 'M3 6h18v12H3zM8 21h8M12 18v3',
    mixed: 'M12 3l2.6 5.6 6.1.7-4.5 4.2 1.2 6L12 16.6 6.6 19.5l1.2-6L3.3 9.3l6.1-.7z',
    music: 'M9 18V5l11-2v13M9 18a3 3 0 1 1-6 0 3 3 0 0 1 6 0zM20 16a3 3 0 1 1-6 0 3 3 0 0 1 6 0z',
    audiobooks: 'M4 14v-2a8 8 0 0 1 16 0v2M4 14h3v6H4zM17 14h3v6h-3z',
    podcasts: 'M12 14a2 2 0 1 0 0-4 2 2 0 0 0 0 4zM12 16v6M7.8 16.2a6 6 0 1 1 8.4 0',
    photos: 'M3 5h18v14H3zM3 16l5-5 4 4 3-3 6 6M15.5 9.5h.01',
    books: 'M4 4h6a2 2 0 0 1 2 2v14a2 2 0 0 0-2-2H4zM20 4h-6a2 2 0 0 0-2 2v14a2 2 0 0 1 2-2h6z',
    comics: 'M4 4h16v12H9l-5 4z',
    musicvideos: 'M3 5h18v14H3zM10 9v6l5-3z',
    videos: 'M3 5h18v14H3zM10 9v6l5-3z',
    vod: 'M2 7h20v12H2zM7 3l5 4 5-4M10 10v6l5-3z',
    livetv: 'M2 7h20v12H2zM7 3l5 4 5-4M6 22h12',
    radio: 'M3 9h18v11H3zM7 9l10-5M16 14.5a2 2 0 1 0 0 .01M6 13h5M6 16h5',
  }
  // The colour tint of a tile by type (within the dark theme).
  const TINT = { movies: '#5b3fd6', shows: '#2f6fd0', mixed: '#c9822b', music: '#c0397a', audiobooks: '#8a4fc7', podcasts: '#2b9a8a', photos: '#3b9a4f', books: '#9a6b3b', comics: '#c94f3b', musicvideos: '#b03fb0', videos: '#c0392b', vod: '#1f8f6a', livetv: '#c2410c', radio: '#0e7490' }

  let poll = null
  const busy = (l) => l.scan && (l.scan.state === 'queued' || l.scan.state === 'running')
  const summary = (l) => {
    const n = (l.counts.movies ?? 0) + (l.counts.series ?? 0) + (l.counts.videos ?? 0) + (l.counts.audiobooks ?? 0) + (l.counts.albums ?? 0) + (l.counts.books ?? 0) + (l.counts.photos ?? 0)
    return n ? plural(tx.home.titles, n) : tx.catalog.empty
  }
  // During a scan the tiles refresh every 2 s (only the library list, not the whole page).
  function schedule() {
    clearTimeout(poll)
    if (libraries?.some(busy)) poll = setTimeout(refreshLibraries, 2000)
  }
  onDestroy(() => clearTimeout(poll))
  async function refreshLibraries() {
    try {
      libraries = await api.libraries()
      schedule()
    } catch {
      /* another attempt on the next load */
    }
  }

  // Home: libraries (first), the intro title, recently added (continue is at the top of each library since the big test) in each library, genres.
  let shelves = $state({})
  let genres = $state(null)
  // Intro: up to 6 titles with fanart, rotating every 8 s (paused on mouse hover and on a hidden browser tab).
  let featuredList = $state([])
  let heroIndex = $state(0)
  let heroPaused = $state(false)
  const featured = $derived(featuredList[heroIndex] ?? null)
  const HERO_COUNT = 6
  const HERO_SECONDS = 8
  $effect(() => {
    if (featuredList.length < 2 || heroPaused) return
    const timer = setInterval(() => {
      if (!document.hidden) heroIndex = (heroIndex + 1) % featuredList.length
    }, HERO_SECONDS * 1000)
    return () => clearInterval(timer)
  })
  // The logo on Home: to the top and reload (new suggestions); elsewhere a normal link to Home.
  function goHome(e) {
    if (route.name !== 'home') return
    e.preventDefault()
    window.scrollTo({ top: 0, behavior: 'smooth' })
    load()
  }
  let favorites = $state([])
  // Pinned smart collections as rows
  let pinned = $state([])
  async function load() {
    try {
      const [libs, data, next, fav] = await Promise.all([api.libraries(), api.profiles(), api.nextUp({ limit: 20 }).catch(() => []), api.favorites.list().catch(() => ({ items: [] }))])
      nextUp = next
      favorites = fav.items
      libraries = libs
      hasProfiles = data.profiles.length > 0
      schedule()
      loadShelves(libs.filter((l) => !ADDON_TYPES.includes(l.type)))
      loadPinned()
    } catch (e) {
      error = e instanceof ApiError ? e.message : String(e)
    }
  }
  /** After a menu action only the rows it concerns are refreshed; the intro titles stay. */
  async function refreshRows() {
    if (route.name !== 'home') return
    const [next, fav] = await Promise.all([api.nextUp({ limit: 20 }), api.favorites.list()]).catch(() => [])
    if (!next) return
    nextUp = next
    favorites = fav.items
  }
  async function loadPinned() {
    const list = (await api.collections.list().catch(() => [])).filter((c) => c.pinned)
    pinned = await Promise.all(list.map((c) => api.collections.items(c.id, { limit: 24 }).then((items) => ({ ...c, items })).catch(() => ({ ...c, items: [] }))))
  }
  async function loadShelves(libs) {
    const rows = await Promise.all(libs.map((l) => api.items(l.id, { sort: 'added', limit: 24 }).then((p) => [l.id, p.items]).catch(() => [l.id, []])))
    shelves = Object.fromEntries(rows)
    const genreLib = libs.find((l) => l.type === 'movies') ?? libs[0]
    if (genreLib) api.genres(genreLib.id).then((g) => (genres = { library: genreLib, list: g.slice(0, 12) })).catch(() => {})
    pickFeatured(libs)
    loadCovers(libs)
  }
  // Library tiles: an image of a random title from the whole library, not the newest one.
  let covers = $state({})
  async function loadCovers(libs) {
    const rows = await Promise.all(libs.map((l) => api.random(l.id, { limit: 1 }).then((r) => [l.id, r[0]?.image ?? null]).catch(() => [l.id, null])))
    covers = Object.fromEntries(rows)
  }
  // Intro titles: fully random from whole movie and series libraries (only with a background), details concurrently.
  async function pickFeatured(libs) {
    const sources = libs.filter((l) => ['movies', 'shows', 'mixed'].includes(l.type) && l.supported)
    const per = Math.max(2, Math.ceil(HERO_COUNT / Math.max(1, sources.length)) + 1)
    const lists = await Promise.all(sources.map((l) => api.random(l.id, { limit: per, backdrop: 1 }).catch(() => [])))
    const candidates = lists
      .flat()
      .filter((i) => i.kind === 'movie' || i.kind === 'series')
      .sort(() => Math.random() - 0.5)
      .slice(0, HERO_COUNT)
    const details = await Promise.all(candidates.map((c) => api.item(c.id).catch(() => null)))
    featuredList = details.filter(Boolean)
    heroIndex = 0
  }
  // The library image: the poster of the newest title (for the tile in the Libraries row).
  const cover = (l) => covers[l.id] ?? shelves[l.id]?.find((i) => i.image)?.image ?? null
  const hue = (key) => [...key].reduce((h, ch) => (h * 31 + ch.charCodeAt(0)) % 360, 11)

  let scrolled = $state(false)
  // Big test 27. 12.: back to the top from long lists – a button and the menu item of the library already open
  let farDown = $state(false)
  const toTop = () => window.scrollTo({ top: 0, behavior: 'smooth' })
  function sameLibrary(e, l) {
    if (location.hash !== `#/library/${l.id}`) return
    e.preventDefault()
    navOpen = false
    toTop()
  }
  const overlay = $derived(route.name === 'home' || route.name === 'item')

  async function logout() {
    try {
      await api.logout()
    } finally {
      onlogout()
    }
  }
  const initials = (name) => name.split(/\s+/).map((p) => p[0]).join('').slice(0, 2).toUpperCase()
  load()
</script>

<svelte:window onclick={() => { menu = false; navOpen = false }} onkeydown={(e) => e.key === 'Escape' && (menu = false)} onhashchange={routeChanged} onlf-changed={refreshRows} onscroll={() => { scrolled = window.scrollY > 24; farDown = window.scrollY > 900 }} />
{#if farDown && !['play', 'vod-play', 'live', 'read', 'display', 'together', 'remote'].includes(route.name)}<button class="to-top" onclick={toTop} title={tx.browse.toTop} aria-label={tx.browse.toTop}><Icon name="chevron-up" size={22} /></button>{/if}

<div class="home">
  <header class="topnav2" class:solid={!overlay || scrolled}>
    <button class="nav-toggle" aria-label={navOpen ? tx.home.closeMenu : tx.home.openMenu} aria-expanded={navOpen} onclick={(e) => { e.stopPropagation(); navOpen = !navOpen }}>
      <svg viewBox="0 0 24 24" aria-hidden="true">{#if navOpen}<path d="M6 6l12 12M18 6L6 18" />{:else}<path d="M4 7h16M4 12h16M4 17h16" />{/if}</svg>
    </button>
    <a class="brand" href="#/" onclick={goHome}>Lumaframe</a>
    <nav class="topnav2-links" class:open={navOpen} aria-label={tx.home.libraries}>
      <a href="#/" class:active={route.name === 'home'}>{tx.browse.home}</a>
      {#each libraries ?? [] as l (l.id)}
        <a href="#/library/{l.id}" onclick={(e) => sameLibrary(e, l)} class:active={(route.name === 'library' && route.id === l.id) || (l.type === 'vod' && ['vod', 'vod-title'].includes(route.name))}>{l.name}</a>
      {/each}
    </nav>
    <a class="search-link" href="#/search" class:active={route.name === 'search'} aria-label={tx.search.title} title={tx.search.title}>
      <svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="11" cy="11" r="7" /><path d="M20 20l-4-4" /></svg>
    </a>
    <NotificationBell {tx} {owner} admin={owner && user.role === 'admin'} {onadmin} />
    <div class="account">
      <button class="account-btn" aria-haspopup="menu" aria-expanded={menu} onclick={(e) => { e.stopPropagation(); menu = !menu }}>
        <span class="avatar">{initials(shownName)}</span><span class="account-name">{shownName}</span><span aria-hidden="true">▾</span>
      </button>
      {#if menu}
        <div class="menu" role="menu">
          {#each accountMenu as m (m.label)}
            {#if m.href}<a role="menuitem" href={m.href}><Icon name={m.icon} size={18} />{m.label}</a>
            {:else}<button role="menuitem" onclick={m.run}><Icon name={m.icon} size={18} />{m.label}</button>{/if}
          {/each}
          <button role="menuitem" class="menu-danger" onclick={logout}><Icon name="logout" size={18} />{tx.admin.logout}</button>
        </div>
      {/if}
    </div>
  </header>

  {#if vaultPrompt}
    <div class="vault-backdrop" role="presentation" onclick={() => (vaultPrompt = false)}>
      <form class="vault-dialog" role="dialog" aria-label={tx.vault.unlock} onclick={(e) => e.stopPropagation()} onsubmit={unlockVault}>
        <h2>{tx.vault.title}</h2>
        <p class="muted">{tx.vault.hint}</p>
        <!-- svelte-ignore a11y_autofocus -->
        <input type={pinType} class="vault-pin" inputmode="numeric" pattern="[0-9]*" maxlength="8" bind:value={vaultPin} autocomplete="off" autofocus required />
        {#if vaultError}<p class="error">{vaultError}</p>{/if}
        <div class="vault-row">
          <button type="button" onclick={() => (vaultPrompt = false)}>{tx.admin.cancel}</button>
          <button class="primary">{tx.vault.unlock}</button>
        </div>
      </form>
    </div>
  {/if}

  {#if route.name === 'item'}
    {#key route.id}<Item {tx} id={route.id} admin={owner && user.role === 'admin'} libraries={libraries ?? []} vodSources={relatedVod} vodAddons={videoAddons} copies={route.copies} />{/key}
  {:else if route.name === 'vod-title' && primaryVod}
    {#key route.source}<VodTitle {tx} source={primaryVod} alternatives={relatedVod} />{/key}
  {:else if route.name === 'vod-play' && primaryVod}
    {#key route.source}<ExternalVideoPlayer {tx} source={primaryVod} />{/key}
  {:else if route.name === 'live'}
    <!-- Without {#key}: switching the channel keeps the player in place, so full screen, volume and the previous channel stay. -->
    <LivePlayer {tx} id={route.id} back={libraries?.find((l) => l.type === 'livetv')} />
  {:else if route.name === 'display'}
    {#key route.id}<Display {tx} id={route.id} />{/key}
  {:else if route.name === 'read' && route.file}
    {#key route.id + ':' + route.file}<Reader {tx} id={route.id} fileId={route.file} at={route.t} />{/key}
  {:else if route.name === 'person'}
    {#key route.id}<Person {tx} id={route.id} />{/key}
  {:else if route.name !== 'home'}
    <main class="page2">
      {#if route.name === 'library' && currentLibrary}
        {#if currentLibrary.type === 'livetv'}
          {#key currentLibrary.id}<LiveTv {tx} library={currentLibrary} />{/key}
        {:else if currentLibrary.type === 'radio'}
          {#key currentLibrary.id}<Radio {tx} library={currentLibrary} />{/key}
        {:else if currentLibrary.type === 'vod'}
          <!-- VOD as a library: content from installed add-ons, filter All · add-ons. -->
          {#if videoAddons.length}
            <ExternalVideo {tx} addons={videoAddons} title={currentLibrary.name} />
          {:else}
            <header class="browse-head"><div><h1>{currentLibrary.name}</h1></div></header>
            <p class="muted">{tx.externalVideo.unavailable}</p>
          {/if}
        {:else if !currentLibrary.supported}
          <header class="browse-head"><div><h1>{currentLibrary.name}</h1><p class="muted">{tx.types[currentLibrary.type]}</p></div></header>
          <div class="empty unsupported-box">
            <strong>{tx.browse.unsupportedTitle}</strong>
            <p class="muted">{tx.browse.unsupportedText.replace('{type}', tx.types[currentLibrary.type]).replace('{stage}', tx.browse.stages[currentLibrary.type] ?? '–')}</p>
          </div>
        {:else if currentLibrary.type === 'videos' || currentLibrary.type === 'musicvideos' || currentLibrary.type === 'photos'}
          {#if currentLibrary.type === 'photos' && route.view === 'memories'}
            {#key currentLibrary.id + '/' + route.event}<Memories {tx} library={currentLibrary} event={route.event} />{/key}
          {:else if currentLibrary.type === 'photos' && route.view === 'timeline'}
            {#key currentLibrary.id + '/' + route.month}<Timeline {tx} library={currentLibrary} month={route.month} />{/key}
          {:else}
            {#key currentLibrary.id + '/' + route.folder}<Folders {tx} library={currentLibrary} folder={route.folder} initialSub={route.sub} />{/key}
          {/if}
        {:else}
          {#key currentLibrary.id + route.genre + route.sort + route.author + route.series}<Library {tx} library={currentLibrary} initialGenre={route.genre} initialSort={route.sort} author={route.author} series={route.series} />{/key}
        {/if}
      {:else if route.name === 'collection'}
        {#key route.id}<Collection {tx} id={route.id} />{/key}
      {:else if route.name === 'library' && libraries}
        <p class="error banner">{tx.browse.notFound}</p>
      {:else if route.name === 'vod' && videoAddons.length}
        <ExternalVideo {tx} addons={videoAddons} initialProvider={route.id} />
      {:else if ['vod', 'vod-title', 'vod-play'].includes(route.name)}
        <p class="muted">{tx.externalVideo.unavailable}</p>
      {:else if route.name === 'together'}
        {#if roomError}<p class="error banner" role="alert">{roomError}</p>{:else}<p class="muted">{tx.together.joining}</p>{/if}
      {:else if route.name === 'pair'}
        <Pair {tx} initialCode={route.code} />
      {:else if route.name === 'search'}
        {#key route.person}<Search {tx} initialQuery={route.q} person={route.person} addons={videoAddons} libraries={libraries ?? []} />{/key}
      {:else if route.name === 'remote'}
        {#key route.target}<Remote {tx} target={route.target} />{/key}
      {:else if route.name === 'stats'}
        <Stats {tx} year={route.year} />
      {:else if route.name === 'play'}
        <!-- The wrapper stays even when moving to the next episode, so full screen does not end. -->
        <div class="player-host" bind:this={playerHost}>
          {#key route.id + ':' + route.file}<Player {tx} id={route.id} fileId={route.file} start={route.t} host={playerHost} admin={owner && user.role === 'admin'} />{/key}
        </div>
      {/if}
    </main>
  {:else}
    <main class="feed">
      {#if featured}
        <!-- svelte-ignore a11y_no_static_element_interactions (pausing the rotation on mouse hover) -->
        <div class="hero-rotator" onmouseenter={() => (heroPaused = true)} onmouseleave={() => (heroPaused = false)}>
          {#key featured.item.id}
            <div class="hero-slide" in:fade={{ duration: 700 }} out:fade={{ duration: 700 }}>
              <Hero detail={featured} {tx}>
                <div class="hero2-actions">
                  {#if featured.files.length}<a class="button primary big" href="#/play/{featured.item.id}"><Icon name="play" size={20} />{tx.play.play}</a>{/if}
                  <a class="button glass big" href="#/item/{featured.item.id}"><Icon name="info" size={20} />{tx.home.moreInfo}</a>
                </div>
              </Hero>
            </div>
          {/key}
          {#if featuredList.length > 1}
            <div class="hero-dots" role="tablist" aria-label={tx.home.featured}>
              {#each featuredList as f, i (f.item.id)}
                <button role="tab" aria-selected={i === heroIndex} aria-label={f.item.title} class:active={i === heroIndex} onclick={() => (heroIndex = i)}>
                  {#if i === heroIndex && !heroPaused}<span style="animation-duration: {HERO_SECONDS}s"></span>{/if}
                </button>
              {/each}
            </div>
          {/if}
        </div>
      {:else}
        <div class="feed-spacer"></div>
      {/if}
      <div class="feed-rows" class:lifted={!!featured}>
        {#if error}<p class="error banner" role="alert">{tx.error}: {error}</p>{/if}
        {#if libraries && libraries.length === 0}
          <div class="empty">
            <p>{owner && user.role === 'admin' ? tx.home.emptyAdmin : tx.home.emptyUser}</p>
            {#if owner && user.role === 'admin'}<button class="primary" onclick={onadmin}>{tx.home.manage}</button>{/if}
          </div>
        {/if}
        {#if libraries?.length}
          <Row {tx} title={tx.home.libraries}>
            {#each libraries as l (l.id)}
              <a class="lib-card" class:unsupported={!l.supported && !ADDON_TYPES.includes(l.type)} href="#/library/{l.id}" style="--tint: {TINT[l.type] ?? '#7c5cff'}">
                {#if cover(l)}<img class="lib-cover" src="{cover(l)}?width=320" alt="" loading="lazy" />{/if}
                <svg class="lib-icon" viewBox="0 0 24 24" aria-hidden="true"><path d={ICONS[l.type] ?? ICONS.videos} /></svg>
                <span class="lib-text">
                  <strong>{l.name}</strong>
                  {#if l.scan?.state === 'running'}
                    <span class="small">{plural(tx.catalog.scanning, l.scan.filesSeen, tx.locale)}</span>
                    <span class="meter indeterminate"><span></span></span>
                  {:else if l.scan?.state === 'queued'}
                    <span class="small">{tx.catalog.queued}</span>
                  {:else if l.scan?.state === 'failed'}
                    <span class="small bad" title={l.scan.error ?? ''}>{tx.catalog.failed}</span>
                  {:else if !l.supported}
                    <span class="small">{tx.browse.unsupported}</span>
                  {:else}
                    <span class="small">{summary(l)}</span>
                  {/if}
                </span>
              </a>
            {/each}
          </Row>
        {/if}
        {#if elsewhere.length}
          <div class="elsewhere">
            {#each elsewhere as t (t.id)}
              <div class="elsewhere-card glass">
                <Icon name="cast" size={22} />
                <span>{tx.cast.elsewhere.replace('{device}', t.name).replace('{title}', t.item.title)}</span>
                <button class="primary small-btn" onclick={() => continueHere(t)}><Icon name="play" size={16} />{tx.cast.continueHere}</button>
                <a class="button glass small-btn" href="#/remote/{t.id}">{tx.cast.control}</a>
              </div>
            {/each}
          </div>
        {/if}
        {#if favorites.length}
          <!-- My list -->
          <Row {tx} title={tx.favorites.title}>
            {#each favorites as f (f.id)}
              <Poster href="#/item/{f.id}" title={f.title} subtitle={f.year ?? ''} image={f.image} />
            {/each}
          </Row>
        {/if}
        {#if nextUp.length}
          <!-- Next up: the episode after the last watched one; it plays in the series queue -->
          <Row {tx} title={tx.home.nextUp}>
            {#each nextUp as n (n.item.id)}
              <Poster href="#/item/{n.item.id}" onclick={() => playQueue({ item: n.seriesId, start: n.item.id })} title={n.seriesTitle} subtitle={`${episodeCode(n.item)} · ${n.item.title}`} image={n.item.image ?? `/api/v1/items/${n.seriesId}/images/poster`} wide width={480} />
            {/each}
          </Row>
        {/if}
        {#each pinned as c (c.id)}
          {#if c.items.length}
            <Row {tx} title={c.name} subtitle={tx.collections.title} more="#/collection/{c.id}">
              {#each c.items as i (i.id)}
                <Poster badge={qualityBadge(i)} href="#/item/{i.id}" title={i.title} subtitle={i.year ?? ''} image={i.image} />
              {/each}
            </Row>
          {/if}
        {/each}
        {#each libraries ?? [] as l, index (l.id)}
          {#if shelves[l.id]?.length}
            <Row {tx} title={l.name} subtitle={tx.home.newlyAdded} more="#/library/{l.id}?sort=added">
              {#each shelves[l.id] as i (i.id)}
                <Poster badge={qualityBadge(i)} href="#/item/{i.id}" title={i.title} subtitle={i.year ?? ''} image={i.image} square={['audiobook', 'album', 'artist'].includes(i.kind)} wide={i.kind === 'video'} width={i.kind === 'video' ? 480 : 320} dim={!i.identified} />
              {/each}
            </Row>
          {/if}
          {#if index === 0 && genres?.list.length > 1}
            <Row {tx} title={tx.home.genres} subtitle={genres.library.name}>
              {#each genres.list as g (g.key)}
                <a class="genre-card" href="#/library/{genres.library.id}?genre={encodeURIComponent(g.key)}" style="--h: {hue(g.key)}"><strong>{g.name}</strong></a>
              {/each}
            </Row>
          {/if}
        {/each}
      </div>
    </main>
  {/if}
</div>
<ReminderToast {tx} />
<ContextMenu {tx} />
