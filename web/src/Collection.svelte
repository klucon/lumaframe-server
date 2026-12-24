<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- A smart collection: items by the saved filter, renaming, pinning to the home page, deletion. -->
<script>
  import { api, ApiError } from './api.js'
  import Poster from './Poster.svelte'
  import { qualityBadge } from './media.js'

  let { tx, id } = $props()
  const t = $derived(tx.collections)
  const PAGE = 60
  let collection = $state(null)
  let items = $state([])
  let more = $state(false)
  let error = $state('')

  async function load() {
    try {
      collection = (await api.collections.list()).find((c) => c.id === id) ?? null
      if (!collection) return (error = t.notFound)
      await next(true)
    } catch (e) {
      error = e instanceof ApiError ? e.message : String(e)
    }
  }
  async function next(first = false) {
    const page = await api.collections.items(id, { limit: PAGE, offset: first ? 0 : items.length })
    items = first ? page : [...items, ...page]
    more = page.length === PAGE
  }
  async function change(body) {
    try {
      await api.collections.update(id, body)
      collection = { ...collection, ...body }
    } catch (e) {
      error = e instanceof ApiError ? e.message : String(e)
    }
  }
  function rename() {
    const name = prompt(t.rename, collection.name)?.trim()
    if (name) change({ name })
  }
  async function remove() {
    if (!confirm(t.deleteConfirm.replace('{name}', collection.name))) return
    try {
      await api.collections.remove(id)
      location.hash = '#/'
    } catch (e) {
      error = e instanceof ApiError ? e.message : String(e)
    }
  }
  load()
</script>

<header class="browse-head">
  <div>
    <h1>{collection?.name ?? t.title}</h1>
    <p class="muted">{t.title}</p>
  </div>
  {#if collection}
    <div class="browse-tools">
      <button class="glass" onclick={() => change({ pinned: !collection.pinned })}>{collection.pinned ? t.unpin : t.pin}</button>
      <button class="glass" onclick={rename}>{t.rename}</button>
      <button class="glass" onclick={remove}>{t.delete}</button>
    </div>
  {/if}
</header>
{#if error}<p class="error banner" role="alert">{error}</p>{/if}
{#if collection && !items.length && !error}<p class="muted">{t.empty}</p>{/if}
<div class="poster-grid">
  {#each items as i (i.id)}
    <Poster badge={qualityBadge(i)} href="#/item/{i.id}" title={i.title} subtitle={i.year ?? ''} image={i.image} />
  {/each}
</div>
{#if more}<p class="center"><button class="glass" onclick={() => next()}>{t.more}</button></p>{/if}
