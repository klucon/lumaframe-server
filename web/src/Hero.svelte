<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- A large full-width intro: fanart on the right, the logo (or title) on the left, data, genres, description and actions. -->
<script>
  import { qualityLabel, channelsLabel } from './media.js'
  import { imageSrc } from './vod.js'
  let { detail, tx, compact = false, heading = null, poster = null, top, children } = $props()
  let posterFailed = $state(false)
  const item = $derived(detail.item)
  const meta = $derived(detail.metadata)
  const backdrop = $derived(detail.images.fanart ?? detail.images.landscape ?? null)
  let logoFailed = $state(false)
  // Quality badges from the best file: 4K · HDR10 · 5.1
  const best = $derived([...(detail.files ?? [])].filter((f) => f.mediaInfo?.video).sort((a, b) => (b.mediaInfo.video.width ?? 0) - (a.mediaInfo.video.width ?? 0))[0]?.mediaInfo ?? null)
  const techBadges = $derived(
    best
      ? [qualityLabel(best.video.width), best.video.hdr && best.video.hdr !== 'SDR' ? best.video.hdr : null, channelsLabel(Math.max(0, ...best.audio.map((a) => a.channels ?? 0)))].filter(Boolean)
      : [],
  )
  const logo = $derived(!logoFailed && detail.images.logo ? detail.images.logo : null)
</script>

<section class="hero2" class:compact class:bare={!backdrop}>
  {#if backdrop}<img class="hero2-bg" src={imageSrc(backdrop, 1920)} alt="" decoding="async" referrerpolicy="no-referrer" />{/if}
  <div class="hero2-shade"></div>
  <div class="hero2-body">
    {@render top?.()}
    {#if heading}
      <h1 class="hero2-title">{heading}</h1>
    {:else if logo}
      <h1 class="hero2-logo"><img src={imageSrc(logo, 720)} alt={item.title} referrerpolicy="no-referrer" onerror={() => (logoFailed = true)} /></h1>
    {:else}
      <h1 class="hero2-title">{item.title}</h1>
    {/if}
    <p class="hero2-meta">
      {#if item.year}<span>{item.year}</span>{/if}
      {#if meta.runtimeMinutes}<span>{tx.browse.minutes.replace('{n}', meta.runtimeMinutes)}</span>{/if}
      {#if meta.certification}<span class="cert">{meta.certification}</span>{/if}
      {#if meta.rating}<span>★ {meta.rating.toLocaleString(tx.locale, { maximumFractionDigits: 1 })}</span>{/if}
      {#each techBadges as b (b)}<span class="tech-badge" class:uhd={b === '4K' || b === '8K'}>{b}</span>{/each}
      {#each meta.genres.slice(0, 3) as g}
        {#if item.libraryId}<a class="hero2-chip" href="#/library/{item.libraryId}?genre={encodeURIComponent(g.key)}">{g.name}</a>
        {:else}<span class="hero2-chip">{g.name}</span>{/if}
      {/each}
    </p>
    {#if detail.plot}<p class="hero2-plot">{detail.plot}</p>{/if}
    <!-- A description from Wikipedia: the source and the CC BY-SA licence, as for person biographies -->
    {#if meta?.plotSource === 'wikipedia' && meta.plotUrl}<p class="muted small hero2-source"><a href={meta.plotUrl} target="_blank" rel="noopener noreferrer">{tx.person.wikipedia} ↗</a> · {tx.person.wikiPlotLicense}</p>{/if}
    {@render children?.()}
  </div>
  {#if !backdrop && poster && !posterFailed}<img class="hero2-poster" class:square={['audiobook', 'album', 'artist'].includes(item.kind)} src={imageSrc(poster, 480)} alt="" referrerpolicy="no-referrer" onerror={() => (posterFailed = true)} />{/if}
</section>
