<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- A video library by folders (YouTube: folder = channel). The root = folder tiles; in a folder all its videos
     from the newest and subfolder switches (e.g. Season 2026). -->
<script>
  import Icon from './Icon.svelte'
  import { api, ApiError } from './api.js'
  import { plural } from './i18n.js'
  import Poster from './Poster.svelte'
  import { qualityBadge } from './media.js'
  import { playQueue } from './queue.svelte.js'
  import PhotoViewer from './PhotoViewer.svelte'

  let { tx, library, folder = '', initialSub = '' } = $props()
  // svelte-ignore state_referenced_locally
  let sub = $state(initialSub)
  let folders = $state(null)
  let items = $state([])
  let total = $state(0)
  let offset = $state(0)
  let done = $state(false)
  let loading = $state(false)
  let error = $state('')
  let generation = 0
  // Photos: albums = folders, a photo opens in the full-screen viewer
  const photos = $derived(library.type === 'photos')
  let viewing = $state(null)
  const countLabel = (n) => plural(photos ? tx.catalog.photos : tx.catalog.videos, n)

  const name = $derived(folder ? folder.split('/').at(-1) : library.name)
  const parent = $derived(folder.includes('/') ? folder.slice(0, folder.lastIndexOf('/')) : '')
  const href = (path, s = '') => {
    const q = new URLSearchParams()
    if (path) q.set('folder', path)
    if (s) q.set('sub', s)
    return `#/library/${library.id}${q.size ? `?${q}` : ''}`
  }

  // In a folder videos from subfolders are shown too; in the root only files lying directly in it.
  async function more() {
    if (loading || done) return
    loading = true
    const gen = generation
    try {
      const page = await api.folders(library.id, { path: sub || folder, recursive: folder ? 'true' : '', offset, limit: 60 })
      if (gen !== generation) return
      items = [...items, ...page.items]
      total = page.total
      offset = page.nextOffset ?? offset
      done = page.nextOffset === null
    } catch (e) {
      error = e instanceof ApiError ? e.message : String(e)
      done = true
    } finally {
      if (gen === generation) loading = false
    }
  }

  function pick(path) {
    sub = path
    history.replaceState(null, '', href(folder, path))
    generation++
    items = []
    offset = 0
    done = false
    loading = false
    more()
  }

  function nearEnd(node) {
    const observer = new IntersectionObserver((entries) => entries.some((e) => e.isIntersecting) && more(), { rootMargin: '800px' })
    observer.observe(node)
    return { destroy: () => observer.disconnect() }
  }

  // The root = the whole library, in a folder only its videos (with a selected subfolder only those).
  function start(shuffle) {
    const params = folder ? { library: library.id, path: sub || folder } : { library: library.id }
    playQueue(params, shuffle).then(
      (ok) => !ok && (error = tx.play.nothing),
      (e) => (error = e instanceof ApiError ? e.message : String(e)),
    )
  }

  // svelte-ignore state_referenced_locally
  api
    .folders(library.id, { path: folder, limit: 1 })
    .then((p) => (folders = p.folders))
    .catch((e) => (error = e instanceof ApiError && e.status === 404 ? tx.browse.notFound : String(e)))
  more()
</script>

<header class="browse-head">
  <div>
    {#if folder}
      <nav class="crumbs">
        <a href={href('')}>{library.name}</a>
        {#if parent}<span>›</span><a href={href(parent)}>{parent.split('/').at(-1)}</a>{/if}
      </nav>
    {/if}
    <h1>{name}</h1>
    {#if folder && total}<p class="muted">{countLabel(total)}</p>{/if}
    {#if photos && !folder}
      <div class="chips genre-filter" role="group" aria-label={tx.browse.photoView}>
        <a class="chip active" href={href('')} aria-current="page">{tx.browse.albums}</a>
        <a class="chip" href="#/library/{library.id}?view=timeline">{tx.browse.byDate}</a>
        <a class="chip" href="#/library/{library.id}?view=memories">{tx.memories.title}</a>
      </div>
    {/if}
  </div>
  <div class="play-tools">
    {#if photos}
      {#if items.length}<button class="primary" onclick={() => (viewing = 0)}><Icon name="image" size={20} />{tx.browse.slideshow}</button>{/if}
    {:else}
    {#if folder}<button class="primary" onclick={() => start(false)}><Icon name="play" size={20} />{tx.play.playAll}</button>{/if}
    <button class="glass" onclick={() => start(true)}><Icon name="shuffle" size={20} />{tx.play.shuffle}</button>
    {/if}
  </div>
</header>
{#if error}<p class="error banner" role="alert">{error}</p>{/if}

{#if !folder}
  <!-- The root: channels / albums as tiles with a preview of the newest video -->
  {#if folders?.length}
    <div class="poster-grid wide">
      {#each folders as f (f.path)}
        <Poster href={href(f.path)} title={f.name} subtitle={countLabel(f.count)} image={f.image} wide width={480} />
      {/each}
    </div>
  {/if}
  {#if items.length}
    {#if folders?.length}<h2 class="section-title">{photos ? tx.browse.otherPhotos : tx.browse.otherVideos}</h2>{/if}
    <div class="poster-grid wide">
      {#each items as i, n (i.id)}{@render tile(i, n)}{/each}
    </div>
  {/if}
{:else}
  {#if folders?.length}
    <div class="chips genre-filter" role="group">
      <button class="chip" class:active={!sub} onclick={() => pick('')}>{tx.browse.all}</button>
      {#each folders as f (f.path)}
        <button class="chip" class:active={sub === f.path} onclick={() => pick(f.path)}>{f.name} <span class="muted">{f.count}</span></button>
      {/each}
    </div>
  {/if}
  <div class="poster-grid wide">
    {#each items as i, n (i.id)}{@render tile(i, n)}{/each}
  </div>
{/if}
{#snippet tile(i, n)}
  {#if photos}
    <Poster href="#/item/{i.id}" onclick={() => (viewing = n)} title={i.title} subtitle={i.year ?? ''} image={i.image} wide width={480} contain={i.kind === 'photo'} />
  {:else}
    <Poster badge={qualityBadge(i)} href="#/item/{i.id}" title={i.title} subtitle={i.year ?? ''} image={i.image} wide width={480} />
  {/if}
{/snippet}
{#if viewing !== null}<PhotoViewer {tx} {items} index={viewing} onclose={() => (viewing = null)} />{/if}
{#if done && !items.length && !folders?.length && !error}<p class="muted">{tx.browse.noItems}</p>{/if}
{#if !done}<div class="load-more muted small" use:nearEnd>{tx.browse.loading}</div>{/if}
