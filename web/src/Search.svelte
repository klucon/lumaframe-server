<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Search: results while typing, by group (movies, series, videos, people); a person → their titles. -->
<script>
  import { api, ApiError } from './api.js'
  import { onDestroy, untrack } from 'svelte'
  import Poster from './Poster.svelte'
  import SourceMarks from './SourceMarks.svelte'
  import { qualityBadge } from './media.js'
  import { plural } from './i18n.js'
  import { providerMarks, vodGroups } from './vod.js'

  let { tx, initialQuery = '', person = '', addons = [], libraries = [] } = $props()
  // svelte-ignore state_referenced_locally
  let query = $state(initialQuery)
  let result = $state(null)
  let vod = $state(null)
  let vodLoading = $state(false)
  let vodPartial = $state(false)
  let error = $state('')
  let loading = $state(false)
  let timer = null
  let generation = 0

  async function run() {
    const q = query.trim()
    const gen = ++generation
    error = ''
    result = null
    vod = null
    vodLoading = false
    vodPartial = false
    loading = false
    if (!person && q.length < 2) {
      return
    }
    loading = true
    const local = api.search(person ? { person } : { q }).then((r) => {
      if (gen === generation) result = r
      return r.items
    }).catch((e) => {
      if (gen === generation) error = e instanceof ApiError ? e.message : String(e)
      return []
    }).finally(() => {
      if (gen === generation) loading = false
    })
    if (!person) {
      // The library right away, titles merged with platforms once the server responds.
      vodLoading = addons.length > 0
      try {
        const found = await api.vod.search(q.slice(0, 120))
        await local
        if (gen !== generation) return
        vod = found.titles
        vodPartial = found.partial
      } catch {
        if (gen === generation) vodPartial = addons.length > 0
      }
      if (gen === generation) vodLoading = false
    }
  }

  // It searches 250 ms after the last keystroke; the address changes without a new history entry.
  function typed(event) {
    query = event.currentTarget.value
    generation++
    clearTimeout(timer)
    history.replaceState(null, '', query.trim() ? `#/search?q=${encodeURIComponent(query.trim())}` : '#/search')
    timer = setTimeout(run, 250)
  }

  const combined = $derived(vodGroups(vod ?? (result?.items ?? []).map((item) => ({ kind: item.kind, local: [item], sources: [] }))))
  const groups = $derived(
    [
          ['movie', tx.search.movies],
          ['series', tx.search.series],
          ['video', tx.search.videos],
          // Music and books: the backend returns them, without a group the results would silently disappear.
          ['audiobook', tx.search.audiobooks],
          ['artist', tx.search.artists],
          ['album', tx.search.albums],
          ['track', tx.search.tracks],
          ['book', tx.search.books],
        ]
          .map(([kind, label]) => [label, combined.filter((i) => i.kind === kind)])
          .filter(([, items]) => items.length)
  )
  const initials = (name) => name.split(/\s+/).map((p) => p[0]).join('').slice(0, 2).toUpperCase()
  const empty = $derived(result && !result.items.length && !result.people.length && !vod?.length && !vodLoading)

  function focus(node) {
    node.focus()
  }
  $effect(() => {
    addons
    // A change of the available providers on the first load of the session.
    untrack(run)
  })
  onDestroy(() => { generation++; clearTimeout(timer) })
</script>

{#if person}
  <header class="browse-head">
    <div>
      <a class="crumb" href="#/search">← {tx.search.title}</a>
      <h1>{person}</h1>
      {#if result}<p class="muted">{plural(tx.search.titles, result.items.length)}</p>{/if}
    </div>
  </header>
{:else}
  <div class="search-box">
    <span class="search-icon" aria-hidden="true">⌕</span>
    <input type="search" placeholder={tx.search.placeholder} aria-label={tx.search.title} value={query} oninput={typed} use:focus autocomplete="off" />
  </div>
{/if}

{#if error}<p class="error banner" role="alert">{error}</p>{/if}
{#if !person && query.trim().length < 2}<p class="muted">{tx.search.hint}</p>{/if}
{#if empty}<p class="muted">{tx.search.nothing.replace('{q}', query.trim())}</p>{/if}

{#if result?.people.length}
  <h2 class="section-title">{tx.search.people}</h2>
  <div class="people-row">
    {#each result.people as p (p.name)}
      <a class="cast person-hit" href={p.personId ? `#/person/${p.personId}` : `#/search?person=${encodeURIComponent(p.name)}`}>
        <span class="cast-photo">{#if p.image}<img src="{p.image}?width=160" alt="" loading="lazy" />{:else}{initials(p.name)}{/if}</span>
        <strong class="small">{p.name}</strong>
        <span class="muted small">{plural(tx.search.titles, p.count)}</span>
      </a>
    {/each}
  </div>
{/if}

{#each groups as [label, items] (label)}
  <h2 class="section-title">{label} <span class="muted small">{items.length}</span></h2>
  <div class="poster-grid" class:wide={items[0].kind === 'video'}>
    {#each items as i (i.key)}
      <Poster badge={qualityBadge(i)} href={i.href} title={i.title} subtitle={i.year ?? ''} image={i.image} wide={i.kind === 'video'} width={i.kind === 'video' ? 480 : 320} square={['audiobook', 'album', 'artist', 'track'].includes(i.kind)}>
        {#snippet sources()}
          <SourceMarks local={i.local.map((item) => libraries.find((library) => library.id === item.libraryId)?.name ?? tx.externalVideo.local)} providers={providerMarks(i.sources)} />
        {/snippet}
      </Poster>
    {/each}
  </div>
{/each}
{#if loading && !result}<p class="muted">{tx.browse.loading}</p>{/if}
{#if vodLoading}<p class="muted" role="status">{tx.externalVideo.searching}</p>{/if}
{#if vodPartial}<p class="muted" role="status">{tx.externalVideo.partial}</p>{/if}
