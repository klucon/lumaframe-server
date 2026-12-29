<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Photos by date: months by capture date (EXIF) from the newest; a month = a photo grid with a viewer. -->
<script>
  import Icon from './Icon.svelte'
  import { api, ApiError } from './api.js'
  import { plural } from './i18n.js'
  import Poster from './Poster.svelte'
  import PhotoViewer from './PhotoViewer.svelte'

  let { tx, library, month = '' } = $props()
  let months = $state(null)
  let items = $state([])
  let total = $state(0)
  let offset = $state(0)
  let done = $state(false)
  let loading = $state(false)
  let error = $state('')
  let viewing = $state(null)

  const locale = $derived(tx.locale)
  const label = (m) => {
    if (m === 'undated') return tx.browse.undated
    const [y, mo] = m.split('-').map(Number)
    return new Date(y, mo - 1, 1).toLocaleDateString(locale, { month: 'long', year: 'numeric' })
  }
  const href = (m = '') => `#/library/${library.id}?view=timeline${m ? `&month=${encodeURIComponent(m)}` : ''}`
  // Years for dividing the overview (months without a date at the end).
  const years = $derived(months ? [...new Set(months.map((m) => (m.month === 'undated' ? 'undated' : m.month.slice(0, 4))))] : [])

  async function more() {
    if (loading || done || !month) return
    loading = true
    try {
      const page = await api.timelineMonth(library.id, month, { offset, limit: 60 })
      items = [...items, ...page.items]
      total = page.total
      offset = page.nextOffset ?? offset
      done = page.nextOffset === null
    } catch (e) {
      error = e instanceof ApiError && e.status === 404 ? tx.browse.notFound : e instanceof ApiError ? e.message : String(e)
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
  if (month) more()
  else
    api
      .timeline(library.id)
      .then((t) => (months = t.months))
      .catch((e) => (error = e instanceof ApiError ? e.message : String(e)))
</script>

<header class="browse-head">
  <div>
    {#if month}
      <nav class="crumbs"><a href={href()}>{library.name}</a></nav>
      <h1>{label(month)}</h1>
      {#if total}<p class="muted">{plural(tx.catalog.photos, total)}</p>{/if}
    {:else}
      <h1>{library.name}</h1>
      <div class="chips genre-filter" role="group" aria-label={tx.browse.photoView}>
        <a class="chip" href="#/library/{library.id}">{tx.browse.albums}</a>
        <a class="chip active" href={href()} aria-current="page">{tx.browse.byDate}</a>
        <a class="chip" href="#/library/{library.id}?view=memories">{tx.memories.title}</a>
      </div>
    {/if}
  </div>
  <div class="play-tools">
    {#if month && items.length}<button class="primary" onclick={() => (viewing = 0)}><Icon name="image" size={20} />{tx.browse.slideshow}</button>{/if}
  </div>
</header>
{#if error}<p class="error banner" role="alert">{error}</p>{/if}

{#if month}
  <div class="poster-grid wide">
    {#each items as i, n (i.id)}
      <Poster href="#/item/{i.id}" onclick={() => (viewing = n)} title={i.title} subtitle="" image={i.image} wide width={480} contain={i.kind === 'photo'} />
    {/each}
  </div>
  {#if !done}<div class="load-more muted small" use:nearEnd>{tx.browse.loading}</div>{/if}
  {#if done && !items.length && !error}<p class="muted">{tx.browse.noItems}</p>{/if}
  {#if viewing !== null}<PhotoViewer {tx} {items} index={viewing} onclose={() => (viewing = null)} />{/if}
{:else if months}
  {#each years as year}
    <h2 class="section-title">{year === 'undated' ? tx.browse.undated : year}</h2>
    <div class="poster-grid wide">
      {#each months.filter((m) => (m.month === 'undated' ? 'undated' : m.month.slice(0, 4)) === year) as m (m.month)}
        <Poster href={href(m.month)} title={label(m.month)} subtitle={plural(tx.catalog.photos, m.count)} image={m.image} wide width={480} />
      {/each}
    </div>
  {:else}
    <p class="muted">{tx.browse.noItems}</p>
  {/each}
{/if}
