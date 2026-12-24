<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Season episodes from the library horizontally, newest first; the row scrolls to the first unwatched episode. -->
<script>
  import Icon from './Icon.svelte'
  import Row from './Row.svelte'
  import { newestEpisodes, nextUnwatched } from './episodes.js'

  let { tx, season, title = tx.browse.episodes } = $props()

  const pad = (n) => String(n).padStart(2, '0')
  const episodeCode = (e) => `S${pad(e.season ?? 0)}E${pad(e.episode ?? 0)}${e.episodeEnd ? `-E${pad(e.episodeEnd)}` : ''}`
  const userData = $derived(season.childrenUserData ?? {})
  const next = $derived(nextUnwatched(season.children, userData))
  const watched = $derived(season.children.filter((c) => userData[c.id]?.played).length)
  const episodes = $derived(newestEpisodes(season.children))

  // Scrolls the horizontal row so that the given episode is visible at the start (without scrolling the whole page).
  function revealIf(node, active) {
    const run = (on) => on && requestAnimationFrame(() => node.parentElement && (node.parentElement.scrollLeft = Math.max(0, node.offsetLeft - 24)))
    run(active)
    return { update: run }
  }
</script>

<Row {tx} {title} subtitle={watched ? tx.browse.watchedOf.replace('{n}', watched).replace('{total}', season.children.length) : ''}>
  {#each episodes as e (e.id)}
    {@const ud = userData[e.id]}
    <a class="ep-card" class:next={next?.id === e.id} class:watched={ud?.played} href="#/item/{e.id}" use:revealIf={next?.id === e.id && episodes[0]?.id !== e.id}>
      <span class="ep-thumb">
        {#if e.image}<img src="{e.image}?width=480" alt="" loading="lazy" />{:else}<span class="ep-num">{e.episode ?? ''}</span>{/if}
        {#if ud?.played}<span class="ep-check" aria-label={tx.play.played}><Icon name="check" size={16} /></span>{/if}
        {#if ud && !ud.played && ud.positionMs > 0 && ud.durationMs}<span class="ep-progress"><span style="width: {Math.min(100, (ud.positionMs / ud.durationMs) * 100)}%"></span></span>{/if}
        {#if next?.id === e.id}<span class="ep-badge">{tx.browse.upNext}</span>{/if}
      </span>
      <span class="ep-code">{episodeCode(e)}</span>
      <strong class="ep-title">{e.title}</strong>
    </a>
  {/each}
</Row>
