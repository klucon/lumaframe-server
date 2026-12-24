<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Season episodes right in the player: switching without returning to the series page, even in full screen. -->
<script>
  import Icon from './Icon.svelte'
  import { api } from './api.js'

  let { tx, detail, open = $bindable(false), onSelect } = $props()

  let seasons = $state([])
  let seasonId = $state(null)
  let season = $state(null)
  let panel = $state(null)

  $effect(() => {
    if (!open || !detail?.seriesId) return
    seasonId ??= detail.parentId
    if (!seasons.length) api.item(detail.seriesId).then((s) => (seasons = s.children.filter((c) => c.kind === 'season'))).catch(() => {})
  })
  $effect(() => {
    const target = seasonId
    if (!open || !target) return
    api.item(target).then((s) => target === seasonId && (season = s)).catch(() => {})
  })
  $effect(() => {
    if (!open || !season || !panel) return
    const item = panel.querySelector('.on')
    const list = panel.querySelector('ul')
    if (item && list) list.scrollTop += item.getBoundingClientRect().top - list.getBoundingClientRect().top - (list.clientHeight - item.offsetHeight) / 2
  })
  const episodes = $derived(season?.children.filter((c) => c.kind === 'episode') ?? [])
  const pictures = $derived(episodes.some((e) => e.image)) // a season without images: no empty frames
  const watched = (e) => season.childrenUserData?.[e.id]
  const progress = (u) => (u?.played ? 100 : u?.durationMs ? Math.min(100, (u.positionMs / u.durationMs) * 100) : 0)
</script>

{#if open}
  <div class="lo-panel" bind:this={panel} role="dialog" aria-label={tx.player.episodeList}>
    <div class="lo-head">
      {#if seasons.length > 1}
        <select bind:value={seasonId} aria-label={tx.player.season}>{#each seasons as s (s.id)}<option value={s.id}>{s.title}</option>{/each}</select>
      {:else}<strong class="lo-series">{detail.seriesTitle}</strong>{/if}
      <button onclick={() => (open = false)} aria-label={tx.player.closeList} title={tx.player.closeList}><Icon name="close" size={22} /></button>
    </div>
    <ul>
      {#each episodes as e (e.id)}
        {@const u = watched(e)}
        <li>
          <button class="lo-channel" class:on={e.id === detail.item.id} aria-current={e.id === detail.item.id} onclick={() => onSelect(e, episodes)}>
            {#if pictures}<span class="lo-thumb">{#if e.image}<img src="{e.image}?width=240" alt="" loading="lazy" />{/if}</span>{/if}
            <span class="lo-text">
              <strong>{e.episode != null ? `${e.episode}. ` : ''}{e.title}</strong>
              {#if progress(u) > 0}<span class="lo-bar"><span style="width: {progress(u)}%"></span></span>{/if}
            </span>
          </button>
        </li>
      {/each}
    </ul>
  </div>
{/if}
