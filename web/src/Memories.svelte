<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Memories in photos: on this day in earlier years and automatic albums of events (days with many photos). -->
<script>
  import Icon from './Icon.svelte'
  import { api, ApiError } from './api.js'
  import { plural } from './i18n.js'
  import Poster from './Poster.svelte'
  import PhotoViewer from './PhotoViewer.svelte'

  let { tx, library, event = '' } = $props()
  const t = $derived(tx.memories)
  let memories = $state(null)
  let items = $state([])
  let total = $state(0)
  let offset = $state(0)
  let done = $state(false)
  let loading = $state(false)
  let error = $state('')
  let viewing = $state(null)

  const locale = $derived(tx.locale)
  const day = (iso, options) => new Date(iso + 'T12:00:00').toLocaleDateString(locale, options)
  const range = (from, to) =>
    from === to ? day(from, { day: 'numeric', month: 'long', year: 'numeric' }) : `${day(from, { day: 'numeric', month: 'numeric' })} – ${day(to, { day: 'numeric', month: 'numeric', year: 'numeric' })}`
  const href = (e = '') => `#/library/${library.id}?view=memories${e ? `&event=${encodeURIComponent(e)}` : ''}`
  const [from, to] = $derived(event.split('/'))
  const message = (e) => (e instanceof ApiError ? e.message : String(e))

  async function more() {
    if (loading || done || !event) return
    loading = true
    try {
      const page = await api.memoryPhotos(library.id, from, to, { offset, limit: 60 })
      items = [...items, ...page.items]
      total = page.total
      offset = page.nextOffset ?? offset
      done = page.nextOffset === null
    } catch (e) {
      error = message(e)
      done = true
    } finally {
      loading = false
    }
  }
  function nearEnd(node) {
    const observer = new IntersectionObserver((entries) => entries.some((e) => e.isIntersecting) && more(), { rootMargin: '800px' })
    observer.observe(node)
    return { destroy: () => observer.disconnect() }
  }

  // svelte-ignore state_referenced_locally
  if (event) more()
  else
    api
      .memories(library.id)
      .then((m) => (memories = m))
      .catch((e) => (error = message(e)))
</script>

<header class="browse-head">
  <div>
    {#if event}
      <nav class="crumbs"><a href={href()}>{t.title}</a></nav>
      <h1>{range(from, to)}</h1>
      {#if total}<p class="muted">{plural(tx.catalog.photos, total)}</p>{/if}
    {:else}
      <h1>{library.name}</h1>
      <div class="chips genre-filter" role="group" aria-label={tx.browse.photoView}>
        <a class="chip" href="#/library/{library.id}">{tx.browse.albums}</a>
        <a class="chip" href="#/library/{library.id}?view=timeline">{tx.browse.byDate}</a>
        <a class="chip active" href={href()} aria-current="page">{t.title}</a>
      </div>
    {/if}
  </div>
  <div class="play-tools">
    {#if event && items.length}<button class="primary" onclick={() => (viewing = { items, index: 0 })}><Icon name="image" size={20} />{tx.browse.slideshow}</button>{/if}
  </div>
</header>
{#if error}<p class="error banner" role="alert">{error}</p>{/if}

{#if event}
  <div class="poster-grid wide">
    {#each items as i, n (i.id)}
      <Poster href="#/item/{i.id}" onclick={() => (viewing = { items, index: n })} title={i.title} subtitle="" image={i.image} wide width={480} contain={i.kind === 'photo'} />
    {/each}
  </div>
  {#if !done}<div class="load-more muted small" use:nearEnd>{tx.browse.loading}</div>{/if}
{:else if memories}
  <h2 class="section-title">{t.onThisDay}</h2>
  {#each memories.today as year (year.date)}
    <h3 class="memories-year">{plural(t.yearsAgo, year.yearsAgo)} <span class="muted small">· {day(year.date, { day: 'numeric', month: 'long', year: 'numeric' })} · {plural(tx.catalog.photos, year.total)}</span></h3>
    <div class="poster-grid wide">
      {#each year.items as i, n (i.id)}
        <Poster href="#/item/{i.id}" onclick={() => (viewing = { items: year.items, index: n })} title={i.title} subtitle="" image={i.image} wide width={480} contain={i.kind === 'photo'} />
      {/each}
      {#if year.total > year.items.length}
        <Poster href={href(year.date + '/' + year.date)} title={t.allOfDay} subtitle={plural(tx.catalog.photos, year.total)} image={year.items[0]?.image} wide width={480} />
      {/if}
    </div>
  {:else}
    <p class="muted">{t.nothingToday}</p>
  {/each}
  <h2 class="section-title">{t.events}</h2>
  {#if memories.events.length}
    <div class="poster-grid wide">
      {#each memories.events as e (e.from)}
        <Poster href={href(e.from + '/' + e.to)} title={range(e.from, e.to)} subtitle={plural(tx.catalog.photos, e.count)} image={e.image} wide width={480} />
      {/each}
    </div>
  {:else}
    <p class="muted">{t.noEvents}</p>
  {/if}
{/if}
{#if viewing}<PhotoViewer {tx} items={viewing.items} index={viewing.index} onclose={() => (viewing = null)} />{/if}
