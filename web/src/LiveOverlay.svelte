<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Live TV over the picture: a channel list with the running programme and a short panel after switching the channel. It is inside
     the player, so it works even in full screen. -->
<script>
  import Icon from './Icon.svelte'
  import { api } from './api.js'

  let { tx, channels, id, current = null, upcoming = [], open = $bindable(false), banner = false, withBar = false, favorites = new Set(), onSelect, recorded = false, onRecord = null } = $props()

  const channel = $derived(channels.find((c) => c.id === id))
  let now = $state({})
  let clock = $state(Date.now())
  let filter = $state('')
  let onlyFavorites = $state(false)
  let panel = $state(null)
  // The guide panel: after a click the full description and further programmes; under the pointer and expanded it does not disappear.
  let expanded = $state(false)
  let hovered = $state(false)
  const next = $derived(upcoming[0] ?? null)
  const expandable = $derived(!!current?.description || upcoming.length > 1)
  $effect(() => {
    void id
    expanded = false
  })
  const fold = (t) => t.normalize('NFD').replace(/\p{Diacritic}/gu, '').toLowerCase()
  const shown = $derived(channels.filter((c) => (!onlyFavorites || favorites.has(c.id)) && (!filter || fold(c.name).includes(fold(filter)))))
  const bannerShown = $derived(banner || expanded || hovered)
  const hm = (iso) => new Date(iso).toLocaleTimeString(tx.locale, { hour: '2-digit', minute: '2-digit' })
  const progress = (p) => Math.min(100, Math.max(0, ((clock - Date.parse(p.start)) / (Date.parse(p.stop) - Date.parse(p.start))) * 100))

  $effect(() => {
    if (!open && !bannerShown) return
    clock = Date.now()
    const t = setInterval(() => (clock = Date.now()), 15000)
    return () => clearInterval(t)
  })
  $effect(() => {
    if (!open) return
    const load = () => api.live.now().then((list) => (now = Object.fromEntries(list.map((n) => [n.channelId, n])))).catch(() => {})
    load()
    const t = setInterval(load, 60000)
    return () => clearInterval(t)
  })
  $effect(() => {
    const target = id
    if (!open || !panel) return
    // Only the list scrolls, not the whole page
    const item = panel.querySelector(`[data-id="${target}"]`)
    const list = item?.closest('ul')
    if (list) list.scrollTop += item.getBoundingClientRect().top - list.getBoundingClientRect().top - (list.clientHeight - item.offsetHeight) / 2
  })
</script>

{#if open}
  <div class="lo-panel" bind:this={panel} role="dialog" aria-label={tx.player.channelList}>
    <div class="lo-head">
      <input type="search" bind:value={filter} placeholder={tx.player.channelSearch} aria-label={tx.player.channelSearch} />
      {#if favorites.size}<button class:on={onlyFavorites} aria-pressed={onlyFavorites} onclick={() => (onlyFavorites = !onlyFavorites)} aria-label={tx.player.onlyFavorites} title={tx.player.onlyFavorites}><Icon name="heart" size={22} /></button>{/if}
      <button onclick={() => (open = false)} aria-label={tx.player.closeList} title={tx.player.closeList}><Icon name="close" size={22} /></button>
    </div>
    <ul>
      {#each shown as c (c.id)}
        {@const p = now[c.id]?.now}
        <li>
          <button class="lo-channel" class:on={c.id === id} data-id={c.id} data-station={c.id} aria-current={c.id === id} onclick={() => onSelect(c.id)}>
            <span class="live-logo small">{#if c.logo}<img src={c.logo} alt="" loading="lazy" />{/if}</span>
            <span class="lo-text">
              <strong>{#if c.number != null}<span class="live-num">{c.number}</span>{/if}{c.name}</strong>
              {#if p}<span class="lo-now">{p.title}</span><span class="lo-bar"><span style="width: {progress(p)}%"></span></span>{/if}
            </span>
          </button>
        </li>
      {/each}
    </ul>
  </div>
{:else if bannerShown && channel}
  <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions (from the keyboard the More button) -->
  <div class="lo-banner" class:with-bar={withBar && !expanded} class:expandable role={withBar ? undefined : 'status'}
    onclick={() => expandable && (expanded = !expanded)} onpointerenter={() => (hovered = true)} onpointerleave={() => (hovered = false)}>
    <span class="live-logo">{#if channel.logo}<img src={channel.logo} alt="" />{/if}</span>
    <div class="lo-text">
      <strong class="lo-name">{#if channel.number != null}<span class="live-num">{channel.number}</span>{/if}{channel.name}</strong>
      {#if current}
        <span class="lo-title"><span class="lo-label">{tx.player.nowOn}</span>{current.title}</span>
        <span class="lo-progress"><span>{hm(current.start)}</span><span class="lo-bar"><span style="width: {progress(current)}%"></span></span><span>{hm(current.stop)}</span><span class="lo-left">{tx.player.minutesLeft.replace('{n}', Math.max(1, Math.ceil((Date.parse(current.stop) - clock) / 60000)))}</span></span>
      {/if}
      {#if current?.description}<p class="lo-desc" class:full={expanded}>{current.description}</p>{/if}
      {#each expanded ? upcoming : upcoming.slice(0, 1) as p, i (p.start)}<span class="lo-next"><span class="lo-label">{i ? '' : tx.player.nextOn}</span>{hm(p.start)} {p.title}</span>{/each}
      {#if !current && !next}<span class="lo-next">{tx.live.noGuide}</span>{/if}
      {#if onRecord && current}<button class="lo-more lo-rec" class:on={recorded} aria-pressed={recorded} onclick={(e) => { e.stopPropagation(); onRecord() }}><Icon name={recorded ? 'stop' : 'record'} size={16} />{recorded ? tx.recordings.cancelOne : tx.recordings.record}</button>{/if}
      {#if expandable}<button class="lo-more" aria-expanded={expanded}>{expanded ? tx.player.lessInfo : tx.player.moreInfo}</button>{/if}
    </div>
  </div>
{/if}
