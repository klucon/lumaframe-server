<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Library content: a poster grid with incremental loading (cursor), sorting and for a mixed library the Movies/Series filter. -->
<script>
  import Icon from './Icon.svelte'
  import { api, ApiError } from './api.js'
  import { countsSummary, plural } from './i18n.js'
  import Poster from './Poster.svelte'
  import SaveCollection from './SaveCollection.svelte'
  import LibraryContinue from './LibraryContinue.svelte'
  import { qualityBadge } from './media.js'
  import { playQueue } from './queue.svelte.js'
  import { playMusic } from './audio.svelte.js'

  let { tx, library, initialGenre = '', initialSort = '', author = '', series = '' } = $props()
  // E-books: All / Authors / Series; the selected author or series from the address (?author= / ?series=)
  const books = $derived(library.type === 'books')
  let view = $state('')
  let groups = $state([])
  let groupItems = $state(null)
  const group = $derived(author ? { kind: 'author', name: author } : series ? { kind: 'series', name: series } : null)
  function showView(v) {
    view = v
    groups = []
    if (v) api.bookGroups(library.id, v).then((g) => (groups = g)).catch((e) => (error = String(e)))
  }
  const groupHref = (name) => `#/library/${library.id}?${view === 'series' ? 'series' : 'author'}=${encodeURIComponent(name)}`
  // svelte-ignore state_referenced_locally
  if (author || series) api.books(library.id, author ? { author } : { series }).then((i) => (groupItems = i)).catch((e) => (error = String(e)))
  // svelte-ignore state_referenced_locally
  let genre = $state(initialGenre)
  let genres = $state([])
  let items = $state([])
  let cursor = $state(null)
  let done = $state(false)
  let loading = $state(false)
  let error = $state('')
  // svelte-ignore state_referenced_locally
  let sort = $state(initialSort === 'added' ? 'added' : 'title')
  let kind = $state('')
  let saving = $state(false)
  let generation = 0
  // My list in the library: a filter without paging (there are usually few favourites).
  let onlyFavorites = $state(false)
  let favoriteItems = $state([])
  // svelte-ignore state_referenced_locally
  const loadFavorites = () => api.favorites.list(library.id).then((f) => (favoriteItems = f.items)).catch(() => {})
  loadFavorites()

  async function more(limit = 60) {
    if (loading || done) return
    loading = true
    const gen = generation
    try {
      const page = await api.items(library.id, { sort, kind, genre, cursor, limit })
      if (gen !== generation) return // the sorting or filter changed in the meantime
      items = [...items, ...page.items]
      cursor = page.nextCursor
      done = !cursor
    } catch (e) {
      error = e instanceof ApiError ? e.message : String(e)
      done = true
    } finally {
      if (gen === generation) loading = false
    }
  }

  function reset() {
    generation++
    items = []
    cursor = null
    done = false
    loading = false
    more()
    loadLetters()
  }

  // Quick jump (big test 27. 12.): letters on the right like Emby/Jellyfin, from the first letters of the titles
  // (numbers and quotes under #); a letter loads the list up to its first title and scrolls there.
  let letters = $state([])
  let grid = $state()
  let jumping = $state(null)
  function loadLetters() {
    letters = []
    if (sort !== 'title') return
    const gen = generation
    api.letters(library.id, { kind, genre }).then((l) => gen === generation && (letters = l)).catch(() => (letters = []))
  }
  async function jump(l) {
    const gen = generation
    jumping = l.letter
    try {
      while (gen === generation && items.length <= l.first && !done) {
        if (loading) await new Promise((r) => setTimeout(r, 50))
        else await more(200)
      }
      if (gen === generation) grid?.children[Math.min(l.first, items.length - 1)]?.scrollIntoView({ block: 'start', behavior: 'smooth' })
    } finally {
      jumping = null
    }
  }

  // Loads the next page when the end of the grid approaches the window.
  function nearEnd(node) {
    const observer = new IntersectionObserver((entries) => entries.some((e) => e.isIntersecting) && more(), { rootMargin: '800px' })
    observer.observe(node)
    return { destroy: () => observer.disconnect() }
  }

  const subtitle = (i) => {
    if (i.kind === 'series' && i.episodeCount) return [i.year, plural(tx.catalog.episodes, i.episodeCount)].filter(Boolean).join(' · ')
    if (i.kind === 'artist') return i.episodeCount ? plural(tx.catalog.albums, i.episodeCount) : ''
    if (i.kind === 'album' || i.kind === 'audiobook' || i.kind === 'book') return [i.creator, i.year].filter(Boolean).join(' · ')
    return i.year ?? ''
  }
  const SQUARE = new Set(['audiobook', 'album', 'artist'])
  const wide = $derived(library.type === 'videos' || library.type === 'musicvideos')

  // Genre filter: the address updates without reloading the page (it can be shared and returned to).
  function pickGenre(key) {
    genre = key
    const q = new URLSearchParams()
    if (key) q.set('genre', key)
    if (sort === 'added') q.set('sort', 'added')
    history.replaceState(null, '', `#/library/${library.id}${q.size ? `?${q}` : ''}`)
    reset()
  }

  // The component is created again for another library ({#key} in Home), the initial value is enough.
  // svelte-ignore state_referenced_locally
  api.genres(library.id).then((g) => (genres = g)).catch(() => (genres = []))
  // svelte-ignore state_referenced_locally
  if (!author && !series) reset()
</script>

<svelte:window onlf-changed={loadFavorites} />

<header class="browse-head">
  <div>
    <h1>{library.name}</h1>
    <p class="muted">{tx.types[library.type]} · {countsSummary(tx, library.counts) ?? tx.catalog.empty}</p>
  </div>
  <div class="browse-tools">
    <details class="browse-export">
      <summary class="glass" title={tx.browse.exportHelp}><Icon name="download" size={20} />{tx.browse.export}</summary>
      <div class="browse-export-menu">
        <a href={'api/v1/libraries/' + library.id + '/export'} download>{tx.browse.exportJson}</a>
        <a href={'api/v1/libraries/' + library.id + '/export?format=csv'} download>{tx.browse.exportCsv}</a>
      </div>
    </details>
    <button class="glass" onclick={() => (library.type === 'music' ? playMusic({ library: library.id }, { shuffle: true, title: library.name }) : playQueue({ library: library.id }, true)).catch((e) => (error = String(e)))}><Icon name="shuffle" size={20} />{tx.play.shuffle}</button>
    {#if library.type === 'music'}
      <!-- Music: artists (and albums in the library root), or all albums -->
      <div class="segmented" role="group">
        {#each [['', tx.browse.artists], ['album', tx.browse.albums]] as [value, label]}
          <button class:active={kind === value} onclick={() => { kind = value; reset() }}>{label}</button>
        {/each}
      </div>
    {/if}
    {#if books && !group}
      <div class="segmented" role="group">
        {#each [['', tx.browse.all], ['authors', tx.browse.authors], ['series', tx.browse.bookSeriesAll]] as [value, label]}
          <button class:active={view === value} onclick={() => showView(value)}>{label}</button>
        {/each}
      </div>
    {/if}
    {#if library.type === 'mixed'}
      <div class="segmented" role="group">
        {#each [['', tx.browse.all], ['movie', tx.browse.movies], ['series', tx.browse.series]] as [value, label]}
          <button class:active={kind === value} onclick={() => { kind = value; reset() }}>{label}</button>
        {/each}
      </div>
    {/if}
    {#if ['movies', 'shows', 'mixed'].includes(library.type)}<button class="glass" onclick={() => (saving = true)}>{tx.collections.saveAs}</button>{/if}
    <select bind:value={sort} onchange={() => pickGenre(genre)} aria-label={tx.browse.sortTitle}>
      <option value="title">{tx.browse.sortTitle}</option>
      <option value="added">{tx.browse.sortAdded}</option>
    </select>
  </div>
</header>
{#if saving}<SaveCollection {tx} {library} kind={kind || (library.type === 'movies' ? 'movie' : library.type === 'shows' ? 'series' : '')} {genre} {sort} onclose={() => (saving = false)} />{/if}
{#if !group}{#key library.id}<LibraryContinue {tx} {library} />{/key}{/if}

{#if group}
  <p class="crumbs"><a href="#/library/{library.id}">{library.name}</a> <span>›</span> <strong>{group.name}</strong> {#if groupItems}<span class="muted">{plural(tx.catalog.books, groupItems.length)}</span>{/if}</p>
  {#if error}<p class="error banner" role="alert">{tx.error}: {error}</p>{/if}
  <div class="poster-grid">
    {#each groupItems ?? [] as i (i.id)}
      <Poster href="#/item/{i.id}" title={i.title} subtitle={group.kind === 'series' ? (i.creator ?? '') : subtitle(i)} image={i.image} width={320} />
    {/each}
  </div>
{:else if view}
  {#if error}<p class="error banner" role="alert">{tx.error}: {error}</p>{/if}
  <div class="poster-grid">
    {#each groups as g (g.name)}
      <Poster href={groupHref(g.name)} title={g.name} subtitle={plural(tx.catalog.books, g.count)} image={g.image} width={320} />
    {/each}
  </div>
{:else}
{#if genres.length > 1 || favoriteItems.length}
  <div class="chips genre-filter" role="group">
    <button class="chip" class:active={!genre && !onlyFavorites} onclick={() => { onlyFavorites = false; pickGenre('') }}>{tx.browse.all}</button>
    {#if favoriteItems.length}<button class="chip fav-chip" class:active={onlyFavorites} aria-pressed={onlyFavorites} onclick={() => (onlyFavorites = !onlyFavorites)}><Icon name="heart" size={14} />{tx.favorites.title} <span class="muted">{favoriteItems.length}</span></button>{/if}
    {#each genres.slice(0, 16) as g}
      <button class="chip" class:active={genre === g.key && !onlyFavorites} onclick={() => { onlyFavorites = false; pickGenre(g.key) }}>{g.name} <span class="muted">{g.count}</span></button>
    {/each}
  </div>
{/if}
{#if error}<p class="error banner" role="alert">{tx.error}: {error}</p>{/if}
{#if done && items.length === 0 && !error}<p class="muted">{tx.browse.noItems}</p>{/if}

{#if sort === 'title' && !onlyFavorites && letters.length > 1}
  <nav class="alpha-bar" aria-label={tx.browse.jump}>
    {#each letters as l (l.letter)}
      <button class:active={jumping === l.letter} onclick={() => jump(l)} title="{l.letter} · {l.count}">{l.letter}</button>
    {/each}
  </nav>
{/if}
<div class="poster-grid" class:wide bind:this={grid}>
  {#each onlyFavorites ? favoriteItems : items as i (i.id)}
    <Poster badge={qualityBadge(i)} href="#/item/{i.id}" title={i.title} subtitle={subtitle(i)} image={i.image} {wide} width={wide ? 480 : 320} dim={!i.identified} square={SQUARE.has(i.kind)} round={i.kind === 'artist'} />
  {/each}
</div>
{#if !done && !onlyFavorites}<div class="load-more muted small" use:nearEnd>{tx.browse.loading}</div>{/if}
{/if}
