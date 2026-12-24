<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<script>
  import { untrack } from 'svelte'
  import Poster from './Poster.svelte'
  import SourceMarks from './SourceMarks.svelte'
  import { api } from './api.js'
  import { providerMarks, rememberVod, sourceKey, vodHref } from './vod.js'

  let { tx, addons, initialProvider = '', title = 'VOD' } = $props()
  let provider = $state('')
  let titles = $state([])
  let busy = $state(false)
  let partial = $state(false)
  let unsupported = $state(false)
  let generation = 0
  $effect(() => { provider = initialProvider })
  $effect(() => {
    const selected = provider
    addons
    untrack(() => browse(selected))
    return () => { generation++ }
  })

  // The server composes the catalog shuffled across platforms with the same titles merged.
  async function browse(selected) {
    const request = ++generation
    busy = true
    titles = []
    partial = false
    unsupported = false
    try {
      const result = await api.vod.browse(selected)
      if (request !== generation) return
      titles = result.items.map(({ title, others }) => ({ title: rememberVod(title), others: others.map(rememberVod) }))
      partial = result.partial
      unsupported = result.unsupported
    } catch {
      if (request === generation) partial = true
    }
    if (request === generation) busy = false
  }
</script>

<header class="browse-head"><div><h1>{title}</h1><p class="muted">{tx.externalVideo.catalog}</p></div></header>
<div class="chips genre-filter" role="group" aria-label={tx.externalVideo.providers}>
  {#each [{ id: '', name: tx.externalVideo.all }, ...addons] as addon (addon.id)}
    <button class="chip" class:active={provider === addon.id} aria-pressed={provider === addon.id} onclick={() => (provider = addon.id)}>{#if addon.logo}<img class="chip-logo" src={addon.logo} alt="" />{/if}{addon.name}</button>
  {/each}
</div>

{#if busy && !titles.length}<p class="muted" role="status">{tx.externalVideo.loading}</p>{/if}
{#if unsupported && !titles.length}<p class="muted" role="status">{tx.externalVideo.browseUnsupported}</p>{/if}
{#if partial}<p class="muted" role="status">{tx.externalVideo.partial}</p>{/if}
{#if titles.length}
  <div class="poster-grid">
    {#each titles as { title, others } (sourceKey(title))}
      <Poster href={vodHref(title, 'title', others)} title={title.title} subtitle={[tx.externalVideo.kinds[title.kind], title.year].filter(Boolean).join(' · ')} image={title.image}>
        {#snippet sources()}<SourceMarks providers={providerMarks([title, ...others])} />{/snippet}
      </Poster>
    {/each}
  </div>
{:else if !busy && !partial && !unsupported}
  <p class="muted">{tx.externalVideo.empty}</p>
{/if}
