<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<script>
  import SeasonSelect from './SeasonSelect.svelte'
  import { newestSeasons } from './episodes.js'
  import { onMount } from 'svelte'
  import { api } from './api.js'
  import Hero from './Hero.svelte'
  import Icon from './Icon.svelte'
  import Poster from './Poster.svelte'
  import SourceMarks from './SourceMarks.svelte'
  import { providerMarks, rememberVod, sourceKey, sourceRequest, vodDetail, vodHref } from './vod.js'

  let { tx, source, alternatives = [] } = $props()
  let title = $state(null)
  let episodes = $state(null)
  let nextPosition = $state(null)
  let season = $state(null)
  let episodeRequest = 0
  let busy = $state(true)
  let error = $state('')
  const detail = $derived(title && {
    item: title,
    plot: title.plot,
    images: { fanart: title.backdrop, logo: title.logo },
    metadata: {
      genres: (title.genres ?? []).map((name) => ({ name })),
      runtimeMinutes: title.runtimeMinutes,
      certification: title.certification,
    },
  })

  onMount(() => {
    let active = true
    async function load() {
      title = source.title ? source : null
      try {
        const full = await vodDetail(source).catch((e) => {
          if (source.title) return source
          throw e
        })
        if (!active) return
        title = full
        if (full.kind === 'show') {
          // Seasons from the newest; the newest by default.
          season = newestSeasons(full.seasons ?? [], (s) => s.number)[0]?.number ?? null
          await loadEpisodes(season)
        }
      } catch (e) {
        if (active) error = e.message
      } finally {
        if (active) busy = false
      }
    }
    load()
    return () => {
      active = false
      episodeRequest++
    }
  })

  async function loadEpisodes(chosen = null, position = null) {
    const request = ++episodeRequest
    // Episodes from the newest: the add-on sorts them itself, otherwise the server (the whole season).
    const body = { ...sourceRequest(title), ...(chosen !== null && { season: chosen }), order: 'newest' }
    if (title.episodePaging) body.position = position ?? 1
    busy = true
    error = ''
    if (position === null) {
      episodes = null
      nextPosition = null
    }
    try {
      const page = await api.vod.action(source.addon.id, 'episodes', body)
      if (request !== episodeRequest) return
      const items = Array.isArray(page) ? page : page.items
      const existing = new Set((episodes ?? []).map((item) => item.id))
      const added = items.filter((item) => !existing.has(item.id)).map((item) => rememberVod({ ...item, addon: source.addon }))
      episodes = [...(episodes ?? []), ...added]
      nextPosition = page.nextPosition > (position ?? 1) ? page.nextPosition : null
    } catch (e) {
      if (request === episodeRequest) error = e.message
    } finally {
      if (request === episodeRequest) busy = false
    }
  }

  function nearEpisodeEnd(node, position) {
    const observer = new IntersectionObserver((entries) => {
      if (!node.isConnected || busy || error || nextPosition !== position) return
      if (entries.some((entry) => entry.isIntersecting)) loadEpisodes(season, position)
    }, { rootMargin: '800px' })
    observer.observe(node)
    return { destroy: () => observer.disconnect() }
  }
</script>

{#if detail}
  <Hero {detail} {tx} compact poster={title.image}>
    {#snippet top()}
      <nav class="crumbs"><a href="#/vod">VOD</a><span>›</span>{title.addon.name}</nav>
    {/snippet}
    <p><SourceMarks providers={providerMarks([title])} /></p>
    <div class="hero2-actions">
      {#if title.locked}
        <!-- A title of a higher tier: no playback, only information on which tier unlocks it. -->
        <span class="button glass big locked-note"><Icon name="lock" />{tx.externalVideo.locked.replace('{addon}', title.addon.name).replace('{plan}', title.requiredPlan ?? '')}</span>
      {:else if title.kind !== 'show'}
        <a class="button primary big" href={vodHref(title, 'play')}><Icon name="play" />{tx.play.play}</a>
      {/if}
      {#each alternatives as variant (sourceKey(variant))}
        <a class="button glass big" href={vodHref(variant, 'title', [title, ...alternatives.filter((entry) => entry !== variant)])}>{variant.addon.name}</a>
      {/each}
    </div>
    {#if title.originalTitle || title.directors?.length || title.cast?.length || title.countries?.length || title.languages?.length}
      <dl class="facts">
        {#if title.originalTitle && title.originalTitle !== title.title}<dt>{tx.browse.originalTitle}</dt><dd>{title.originalTitle}</dd>{/if}
        {#if title.directors?.length}<dt>{tx.browse.director}</dt><dd>{title.directors.join(', ')}</dd>{/if}
        {#if title.cast?.length}<dt>{tx.externalVideo.cast}</dt><dd>{title.cast.join(', ')}</dd>{/if}
        {#if title.countries?.length}<dt>{tx.browse.countries}</dt><dd>{title.countries.join(', ')}</dd>{/if}
        {#if title.languages?.length}<dt>{tx.externalVideo.languages}</dt><dd>{title.languages.join(', ')}</dd>{/if}
      </dl>
    {/if}
  </Hero>
{/if}

<div class="page2">
  {#if busy && !nextPosition}<p class="muted" role="status">{tx.externalVideo.loading}</p>{/if}
  {#if error && !nextPosition}<p class="error banner" role="alert">{error}</p>{/if}
  {#if !detail && error}<a class="crumb" href="#/vod">← VOD</a>{/if}
  {#if title?.seasons?.length > 1}
    <SeasonSelect label={tx.externalVideo.seasons} disabled={busy && !episodes} options={newestSeasons(title.seasons, (s) => s.number).map((s) => ({ value: s.number, label: s.label }))} value={season} onchange={(v) => { season = Number(v); loadEpisodes(season) }} />
  {/if}
  {#if episodes}
    <h2 class="section-title">{tx.externalVideo.episodes}</h2>
    {#if episodes.length}
      <div class="poster-grid wide">
        {#each episodes as episode (episode.id)}
          <Poster href={title.locked ? null : vodHref(episode, 'play')} title={episode.title} image={episode.image} wide />
        {/each}
      </div>
    {:else if !nextPosition}
      <p class="muted">{tx.externalVideo.noEpisodes}</p>
    {/if}
    {#if nextPosition}
      {#if busy}
        <p class="muted" role="status">{tx.externalVideo.loadingEpisodes}</p>
      {:else if error}
        <p class="error banner" role="alert">{error}</p>
        <button class="button" onclick={() => loadEpisodes(season, nextPosition)}>{tx.externalVideo.retryEpisodes}</button>
      {:else}
        {#key nextPosition}
          <div class="load-more" use:nearEpisodeEnd={nextPosition} aria-hidden="true"></div>
        {/key}
      {/if}
    {/if}
  {/if}
</div>
