<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Title detail: a full-width intro (fanart), actions and data; below it seasons, episodes, cast and hidden technical information. -->
<script>
  import { untrack } from 'svelte'
  import Icon from './Icon.svelte'
  import CastPicker from './CastPicker.svelte'
  import { api, ApiError } from './api.js'
  import Poster from './Poster.svelte'
  import Row from './Row.svelte'
  import EpisodeRow from './EpisodeRow.svelte'
  import SeasonSelect from './SeasonSelect.svelte'
  import { newestSeasons, nextUnwatched } from './episodes.js'
  import Hero from './Hero.svelte'
  import SourceMarks from './SourceMarks.svelte'
  import { providerMarks, rememberVod, sourceKey, vodHref } from './vod.js'
  import { playQueue } from './queue.svelte.js'
  import { audio, playAudiobook, playMusic } from './audio.svelte.js'
  import { plural, clock, duration, mediaSummary } from './i18n.js'
  import Bookmarks from './Bookmarks.svelte'
  import { versionGroups } from './media.js'
  import SubtitleSearch from './SubtitleSearch.svelte'
  import MetadataEditor from './MetadataEditor.svelte'

  let { tx, id, admin = false, libraries = [], vodSources = [], vodAddons = [], copies = [] } = $props()
  // Subtitles from add-ons: a window for the video file, administrators only.
  let subsFor = $state(null)
  // Title administration from the menu ⋯ (big test 27. 12.): the metadata editor, its history or subtitles.
  let editMeta = $state(null)
  let techOpen = $state(false)
  let techBox = $state()
  function adminRequest() {
    const want = JSON.parse(sessionStorage.getItem('lumaframe.itemAdmin') ?? 'null')
    if (!want || want.id !== id || !detail || (!admin && want.open !== 'media')) return
    sessionStorage.removeItem('lumaframe.itemAdmin')
    if (want.open === 'media') {
      techOpen = true
      setTimeout(() => techBox?.scrollIntoView({ behavior: 'smooth', block: 'start' }), 50)
    } else if (want.open === 'subtitles') subsFor = detail.files.find((f) => f.mediaInfo) ?? detail.files[0] ?? null
    else editMeta = want.open === 'history' ? 'history' : 'fields'
  }
  $effect(() => {
    if (detail) adminRequest()
  })
  const say = (text) => window.dispatchEvent(new CustomEvent('lf-say', { detail: text }))
  let detail = $state(null)
  let error = $state('')
  let matchedVod = $state([])
  const availableVod = $derived(vodSources.length ? vodSources : matchedVod)

  $effect(() => {
    matchedVod = []
    const summary = detail?.item
    const addons = vodAddons
    if (vodSources.length || !addons.length || !summary || !['movie', 'series'].includes(summary.kind) || summary.title.trim().length < 2) return
    let active = true
    async function findSources() {
      // The server finds the same title on platforms and merges it by ID / title and year.
      const sources = await api.vod.sources(summary.id).catch(() => [])
      if (active) matchedVod = sources.map(rememberVod)
    }
    findSources()
    return () => { active = false }
  })

  async function load() {
    try {
      detail = await api.item(id)
    } catch (e) {
      error = e instanceof ApiError && e.status === 404 ? tx.browse.notFound : e instanceof ApiError ? e.message : String(e)
    }
  }

  const item = $derived(detail?.item)
  const library = $derived(libraries.find((l) => l.id === item?.libraryId))
  const seasonName = (s) => (s.season === 0 ? tx.browse.specials : tx.browse.season.replace('{n}', s.season))
  const pad = (n) => String(n).padStart(2, '0')
  const episodeCode = (e) => `S${pad(e.season ?? 0)}E${pad(e.episode ?? 0)}${e.episodeEnd ? `-E${pad(e.episodeEnd)}` : ''}`
  const title = $derived(item ? (item.kind === 'season' ? seasonName(item) : item.title) : '')
  const bytes = (n) => {
    const units = ['B', 'kB', 'MB', 'GB', 'TB']
    let i = 0
    while (n >= 1024 && i < units.length - 1) {
      n /= 1024
      i++
    }
    return `${n.toLocaleString(tx.locale, { maximumFractionDigits: n < 10 ? 1 : 0 })} ${units[i]}`
  }
  // Links to databases by external IDs (they open in a new window).
  const links = $derived.by(() => {
    if (!detail) return []
    const tv = item.kind === 'series' || item.kind === 'season' || item.kind === 'episode'
    const out = []
    if (detail.ids.tmdb) out.push(['TMDB', `https://www.themoviedb.org/${tv ? 'tv' : 'movie'}/${encodeURIComponent(detail.ids.tmdb)}`])
    if (detail.ids.imdb) out.push(['IMDb', `https://www.imdb.com/title/${encodeURIComponent(detail.ids.imdb)}/`])
    if (detail.ids.tvdb) out.push(['TheTVDB', `https://www.thetvdb.com/dereferrer/series/${encodeURIComponent(detail.ids.tvdb)}`])
    return out
  })
  const meta = $derived(detail?.metadata)
  const cast = $derived(detail?.people.filter((p) => p.kind === 'actor') ?? [])
  const guests = $derived(detail?.people.filter((p) => p.kind === 'guest') ?? [])
  const crew = (kind) => detail?.people.filter((p) => p.kind === kind).map((p) => p.name).join(', ')
  // Crew from the add-on: directing and screenplay in the data, the whole crew by department below the cast.
  const staff = $derived(detail?.people.filter((p) => p.kind === 'crew') ?? [])
  const unique = (list) => list.filter((p, i) => list.findIndex((q) => (q.personId ?? q.name) === (p.personId ?? p.name)) === i)
  const directors = $derived(unique([...(detail?.people.filter((p) => p.kind === 'director') ?? []), ...staff.filter((p) => p.job === 'Director')]))
  const writers = $derived(unique([...(detail?.people.filter((p) => p.kind === 'writer') ?? []), ...staff.filter((p) => p.department === 'Writing')]))
  const departments = $derived.by(() => {
    const map = new Map()
    // A person with several jobs in one department only once, the jobs joined.
    for (const p of staff) {
      const d = p.department ?? 'Crew'
      if (!map.has(d)) map.set(d, [])
      const list = map.get(d)
      const same = list.find((q) => (q.personId ?? q.name) === (p.personId ?? p.name))
      if (same) {
        if (p.job && !same.jobs.includes(p.job)) same.jobs.push(p.job)
      } else list.push({ ...p, jobs: p.job ? [p.job] : [] })
    }
    const order = ['Directing', 'Writing', 'Production', 'Camera', 'Editing', 'Sound', 'Art', 'Costume & Make-Up', 'Visual Effects', 'Lighting', 'Crew']
    return [...map.entries()].sort((a, b) => (order.indexOf(a[0]) + 1 || 99) - (order.indexOf(b[0]) + 1 || 99))
  })
  const job = (j) => tx.jobs[j] ?? j
  const initials = (name) => name.split(/\s+/).map((p) => p[0]).join('').slice(0, 2).toUpperCase()
  const subtitleLabel = (s) => [s.language?.toUpperCase() ?? '?', s.forced && tx.browse.forced, s.sdh && tx.browse.sdh, s.format].filter(Boolean).join(' · ')
  const audiobook = $derived(item?.kind === 'audiobook')
  // Video plays in the video player; spoken word in the audio player.
  // E-book: the files are formats to download, not to play.
  const book = $derived(item?.kind === 'book')
  // The format the reader opens: EPUB first, then a comic, then PDF.
  const readable = $derived(book ? ['epub', 'cbz', 'pdf'].map((ext) => detail?.files.find((f) => f.name.toLowerCase().endsWith('.' + ext))).find(Boolean) : null)
  let casting = $state(false)
  const playable = $derived(detail && detail.files.length > 0 && !audiobook && !book && item?.kind !== 'photo')
  const size = (b) => (b >= 1048576 ? `${(b / 1048576).toFixed(1)} MB` : `${Math.max(1, Math.round(b / 1024))} kB`)
  const seriesLabel = $derived(meta.collection ? (meta.collectionIndex != null ? `${meta.collection} (${meta.collectionIndex})` : meta.collection) : '')
  // Spoken word: chapters = files in order; the name from the title tag, otherwise from the file name.
  const chapters = $derived(
    audiobook
      ? detail.files.map((f) => ({ id: f.id, title: f.mediaInfo?.tags?.title || f.name.replace(/\.[^.]+$/, ''), durationMs: f.mediaInfo?.durationMs ?? 0 }))
      : [],
  )
  // Music: an album / artist from the start, from a track, or shuffled; a track plays in its album queue.
  async function listenMusic({ start = null, shuffle = false } = {}) {
    queueError = ''
    const context = item.kind === 'track' ? detail.parentId : item.id
    try {
      if (!(await playMusic({ item: context }, { start, shuffle, title: item.kind === 'track' ? '' : item.title, image: poster }))) queueError = tx.play.nothing
    } catch (e) {
      queueError = e instanceof ApiError ? e.message : String(e)
    }
  }
  const nowPlaying = (id) => audio.mode === 'music' && audio.chapters[audio.index]?.itemId === id
  async function listen(options = {}) {
    queueError = ''
    try {
      if (!(await playAudiobook(item.id, options))) queueError = tx.play.nothing
    } catch (e) {
      queueError = e instanceof ApiError ? e.message : String(e)
    }
  }
  // Music: album tracks by disc, the album duration
  const album = $derived(item?.kind === 'album')
  const discs = $derived.by(() => {
    if (!album) return []
    const map = new Map()
    for (const t of detail.children) {
      const d = t.season ?? 1
      if (!map.has(d)) map.set(d, [])
      map.get(d).push(t)
    }
    return [...map.entries()]
  })
  const albumMs = $derived(album ? detail.children.reduce((sum, t) => sum + (t.durationMs ?? 0), 0) : 0)
  const totalMs = $derived(chapters.reduce((sum, c) => sum + c.durationMs, 0))
  const firstTags = $derived(detail?.files.find((f) => f.mediaInfo?.tags)?.mediaInfo.tags ?? {})
  // Narrator: the composer tag, otherwise the comment "Čte: …" / "Narrated by …".
  const narrator = $derived.by(() => {
    if (!audiobook) return ''
    const people = crew('narrator')
    if (people) return people
    const m = (firstTags.comment ?? '').match(/^(?:čte|čtou|účinkuje|narrated by|read by|narrator)\s*:?\s*(.+)$/i)
    return m ? m[1].trim() : firstTags.composer ?? ''
  })
  const groups = $derived(detail ? versionGroups(detail.files) : [])
  const resume = $derived(detail?.userData && detail.userData.positionMs > 0 && !detail.userData.played ? detail.userData.positionMs : 0)
  // A series and season: watched = all episodes watched (for a series by the stored series mark).
  const allPlayed = $derived(
    item?.kind === 'season' ? detail.children.length > 0 && detail.children.every((c) => detail.childrenUserData?.[c.id]?.played) : !!detail?.userData?.played,
  )
  async function markAllPlayed() {
    try {
      await api.setPlayed(item.id, !allPlayed)
      detail = await api.item(id)
    } catch (e) {
      error = e instanceof ApiError ? e.message : String(e)
    }
  }
  async function markPlayed(played) {
    try {
      detail = { ...detail, userData: await api.setPlayed(item.id, played) }
    } catch (e) {
      error = e instanceof ApiError ? e.message : String(e)
    }
  }
  // A season or episode without its own poster uses the series poster (when the series has none, the image is hidden).
  const poster = $derived(
    detail?.images.poster ?? detail?.images.thumb ?? (detail?.seriesId && item.kind === 'season' ? `/api/v1/items/${detail.seriesId}/images/poster` : null),
  )

  // An episode plays in the series queue onwards (after the end the next episode); a series and season have Play / Shuffle.
  let queueError = $state('')
  async function play(params, shuffle = false) {
    queueError = ''
    try {
      if (!(await playQueue(params, shuffle))) queueError = tx.play.nothing
    } catch (e) {
      queueError = e instanceof ApiError ? e.message : String(e)
    }
  }
  // Series: what to play (server: in progress, the next one after the last watched, otherwise the first episode)
  let seriesNext = $state(null)
  $effect(() => {
    if (item?.kind === 'series') api.nextUp({ series: item.id }).then((r) => (seriesNext = r[0] ?? null), () => (seriesNext = null))
  })
  const seriesNextLabel = $derived.by(() => {
    if (!seriesNext) return ''
    const code = episodeCode(seriesNext.item)
    return seriesNext.positionMs > 0 ? tx.browse.resumeEpisode.replace('{code}', code).replace('{t}', clock(seriesNext.positionMs)) : tx.browse.playEpisode.replace('{code}', code)
  })

  // Season: the first unwatched episode (in progress or the next one after the last watched); nothing watched = the first episode.
  const nextEpisode = $derived.by(() => {
    if (!detail || item?.kind !== 'season') return null
    // after the last watched one; when the last episode is watched, the first unwatched in the season; all watched = nothing
    return nextUnwatched(detail.children, detail.childrenUserData)
  })
  const nextLabel = $derived.by(() => {
    if (!nextEpisode) return ''
    const ud = detail.childrenUserData?.[nextEpisode.id]
    const code = episodeCode(nextEpisode)
    return ud && ud.positionMs > 0 ? tx.browse.resumeEpisode.replace('{code}', code).replace('{t}', clock(ud.positionMs)) : tx.browse.playEpisode.replace('{code}', code)
  })
  // Series: season selection (from the newest, the newest by default) and its episodes from the newest right on the series page.
  const seasonOptions = $derived(item?.kind === 'series' ? newestSeasons(detail.children) : [])
  let chosenSeason = $state(null)
  let seasonDetail = $state(null)
  $effect(() => {
    const id = chosenSeason ?? seasonOptions[0]?.id
    void revision
    if (untrack(() => seasonDetail?.item.id) !== id) seasonDetail = null
    if (!id) return
    let active = true
    api.item(id).then((d) => { if (active) seasonDetail = d }).catch(() => {})
    return () => { active = false }
  })

  function playEpisode(e) {
    if (item.kind !== 'episode' || !detail.seriesId) return
    e.preventDefault()
    play({ item: detail.seriesId, start: item.id })
  }

  load()
  // A change from the context menu: the state of the title and the episodes of the selected season again from the server
  let revision = $state(0)
  async function reload() {
    await load()
    favoriteOverride = null
    revision++
  }
  // My list
  let favoriteOverride = $state(null)
  const favorite = $derived(favoriteOverride ?? detail?.favorite ?? false)
  async function toggleFavorite() {
    const next = !favorite
    favoriteOverride = next
    try {
      await api.favorites.item(detail.item.id, next)
    } catch {
      favoriteOverride = !next
    }
  }
</script>

<svelte:window onlf-changed={reload} onlf-item-admin={adminRequest} />

{#if error}
  <div class="page2">
    <p class="error banner" role="alert">{error}</p>
    <a class="crumb" href="#/">← {tx.browse.home}</a>
  </div>
{:else if detail}
  <Hero {detail} {tx} compact heading={item.kind === 'episode' ? `${episodeCode(item)} · ${item.title}` : item.kind === 'season' ? title : null} poster={poster}>
    {#snippet top()}
      <nav class="crumbs">
        {#if library}<a href="#/library/{library.id}">{library.name}</a>{/if}
        {#if detail.seriesId}<span>›</span><a href="#/item/{detail.seriesId}">{detail.seriesTitle}</a>{/if}
        {#if item.kind === 'episode' && detail.parentId}<span>›</span><a href="#/item/{detail.parentId}">{seasonName({ season: item.season })}</a>{/if}
      </nav>
    {/snippet}
    {#if meta.tagline}<p class="tagline">{meta.tagline}</p>{/if}
    {#if availableVod.length || copies.length}
      <p><SourceMarks local={[library?.name ?? tx.externalVideo.local]} providers={providerMarks(availableVod)} /></p>
      <div class="hero2-actions">
        {#each availableVod as source (sourceKey(source))}
          <a class="button glass big" href={vodHref(source)}>{source.addon.name}{#if source.locked}<Icon name="lock" size={14} />{/if}</a>
        {/each}
        {#each [...new Set(copies)] as copy (copy)}
          <a class="button glass big" href="#/item/{copy}">{tx.externalVideo.localCopy}</a>
        {/each}
      </div>
    {/if}
    {#if !detail.parentId && item.kind !== 'track'}
      <!-- My list -->
      <div class="hero2-actions">
        <button class="glass big fav-btn" class:on={favorite} aria-pressed={favorite} onclick={toggleFavorite}><Icon name="heart" size={18} />{favorite ? tx.favorites.inList : tx.favorites.add}</button>
      </div>
    {/if}
    {#if !item.identified}<p class="badge bad">{tx.browse.unidentified}</p>{:else if detail.metadataFrom === 'filename' && (item.kind === 'movie' || item.kind === 'series')}<p class="muted small">{tx.browse.fromFilename}</p>{/if}
    {#if playable}
      <div class="hero2-actions">
        {#if resume}
          <a class="button primary big" href="#/play/{item.id}" onclick={playEpisode}><Icon name="play" size={20} />{tx.play.resume.replace('{t}', clock(resume))}</a>
          <a class="button glass big" href="#/play/{item.id}?t=0">{tx.play.fromStart}</a>
        {:else if groups.length > 1}
          {#each groups as g, i}
            <a class="button big" class:primary={i === 0} class:glass={i > 0} href="#/play/{item.id}?file={g.files[0].id}"><Icon name="play" size={20} />{tx.play.play} {g.label}</a>
          {/each}
        {:else}
          <a class="button primary big" href="#/play/{item.id}" onclick={playEpisode}><Icon name="play" size={20} />{tx.play.play}</a>
        {/if}
        {#if item.kind !== 'track'}<button class="glass big" onclick={() => (casting = true)}><Icon name="cast" size={18} />{tx.cast.button}</button>{/if}
        <button class="glass big" onclick={() => markPlayed(!detail.userData?.played)}>{detail.userData?.played ? '✓ ' + tx.play.played : tx.play.markPlayed}</button>
        {#if groups[0]?.files.length > 1}<span class="muted small">{plural(tx.play.parts, groups[0].files.length)}</span>{/if}
      </div>
    {/if}
    {#if casting}<CastPicker {tx} itemId={item.id} onclose={() => (casting = false)} />{/if}
    {#if book && detail.files.length}
      <!-- E-book: read in the reader, each format for download -->
      <div class="hero2-actions">
        {#if readable}
          <a class="button primary big" href="#/read/{item.id}?file={readable.id}"><Icon name="book-open" size={20} />{resume && detail.userData?.durationMs ? tx.reader.continue.replace('{p}', Math.round((resume / detail.userData.durationMs) * 100)) : tx.reader.read}</a>
        {/if}
        {#each detail.files as f, i (f.id)}
          <a class="button big" class:primary={i === 0 && !readable} class:glass={i > 0 || readable} href="/api/v1/files/{f.id}/stream?download=1" download={f.name}><Icon name="download" size={18} />{tx.browse.download.replace('{f}', f.version ?? f.name.split('.').pop().toUpperCase())}<span class="muted small">{size(f.sizeBytes)}</span></a>
        {/each}
      </div>
    {/if}
    {#if (item.kind === 'series' || item.kind === 'season') && detail.children.length}
      <!-- A series and season: mark / unmark all episodes as watched at once. -->
      <div class="hero2-actions">
        <button class="glass big" onclick={markAllPlayed}>{allPlayed ? '✓ ' + tx.play.allPlayed : tx.play.markAllPlayed}</button>
      </div>
    {/if}
    {#if (item.kind === 'album' || item.kind === 'artist') && detail.children.length}
      <div class="hero2-actions">
        <button class="primary big" onclick={() => listenMusic()}><Icon name="play" size={20} />{tx.play.play}</button>
        <button class="glass big" onclick={() => listenMusic({ shuffle: true })}><Icon name="shuffle" size={20} />{tx.play.shuffle}</button>
      </div>
    {:else if item.kind === 'track' && detail.parentId}
      <div class="hero2-actions">
        <button class="primary big" onclick={() => listenMusic({ start: item.id })}><Icon name="play" size={20} />{tx.play.play}</button>
      </div>
    {/if}
    {#if audiobook && chapters.length}
      <!-- Spoken word: the audio player at the bottom, the position over the whole title -->
      <div class="hero2-actions">
        {#if resume}
          <button class="primary big" onclick={() => listen()}><Icon name="play" size={20} />{tx.play.resume.replace('{t}', clock(resume))}</button>
          <button class="glass big" onclick={() => listen({ fromStart: true })}>{tx.play.fromStart}</button>
        {:else}
          <button class="primary big" onclick={() => listen()}><Icon name="play" size={20} />{tx.play.play}</button>
        {/if}
        <button class="glass big" onclick={() => markPlayed(!detail.userData?.played)}>{detail.userData?.played ? '✓ ' + tx.play.played : tx.play.markPlayed}</button>
      </div>
    {/if}
    {#if (item.kind === 'series' || item.kind === 'season') && detail.children.length}
      <div class="hero2-actions">
        {#if item.kind === 'season' && nextEpisode}
          <!-- the first unwatched episode; it plays in the series queue, so the next one continues -->
          <button class="primary big" onclick={() => play({ item: detail.seriesId ?? item.id, start: nextEpisode.id })}><Icon name="play" size={20} />{nextLabel}</button>
        {:else if item.kind === 'series' && seriesNext}
          <!-- series: the episode in progress, otherwise the next one after the last watched -->
          <button class="primary big" onclick={() => play({ item: item.id, start: seriesNext.item.id })}><Icon name="play" size={20} />{seriesNextLabel}</button>
        {:else}
          <button class="primary big" onclick={() => play({ item: item.id })}><Icon name="play" size={20} />{item.kind === 'series' ? tx.play.play : tx.play.playAll}</button>
        {/if}
        <button class="glass big" onclick={() => play({ item: item.id }, true)}><Icon name="shuffle" size={20} />{tx.play.shuffle}</button>
      </div>
    {/if}
    {#if queueError}<p class="error small">{queueError}</p>{/if}
    <dl class="facts">
      {#if album && item.creator}<dt>{tx.browse.artist}</dt><dd>{#if detail.parentId}<a href="#/item/{detail.parentId}">{item.creator}</a>{:else}{item.creator}{/if}</dd>{/if}
      {#if album && detail.children.length}<dt>{tx.browse.length}</dt><dd>{albumMs ? duration(albumMs) + ' · ' : ''}{plural(tx.catalog.tracks, detail.children.length)}</dd>{/if}
      {#if item.kind === 'artist' && detail.children.length}<dt>{tx.browse.albums}</dt><dd>{plural(tx.catalog.albums, detail.children.length)}</dd>{/if}
      {#if book && crew('author')}<dt>{tx.browse.author}</dt><dd>{#each detail.people.filter((p) => p.kind === 'author') as p, i}{i ? ', ' : ''}<a href="#/library/{item.libraryId}?author={encodeURIComponent(p.name)}">{p.name}</a>{/each}</dd>{:else if crew('author')}<dt>{tx.browse.author}</dt><dd>{crew('author')}</dd>{/if}
      {#if narrator}<dt>{tx.browse.narrator}</dt><dd>{narrator}</dd>{/if}
      {#if audiobook && totalMs}<dt>{tx.browse.length}</dt><dd>{duration(totalMs)} · {plural(tx.browse.chapterCount, chapters.length)}</dd>{/if}
      {#if audiobook && firstTags.genre}<dt>{tx.browse.genre}</dt><dd>{firstTags.genre}</dd>{/if}
      {#if directors.length}<dt>{tx.browse.director}</dt><dd>{#each directors as p, i}{i ? ', ' : ''}{#if p.personId}<a href="#/person/{p.personId}">{p.name}</a>{:else}{p.name}{/if}{/each}</dd>{/if}
      {#if writers.length}<dt>{tx.browse.writer}</dt><dd>{#each writers as p, i}{i ? ', ' : ''}{#if p.personId}<a href="#/person/{p.personId}">{p.name}</a>{:else}{p.name}{/if}{/each}</dd>{/if}
      {#if detail.originalTitle && detail.originalTitle !== item.title}<dt>{tx.browse.originalTitle}</dt><dd>{detail.originalTitle}</dd>{/if}
      {#if meta.collection}<dt>{book ? tx.browse.bookSeries : tx.browse.collection}</dt><dd>{#if book}<a href="#/library/{item.libraryId}?series={encodeURIComponent(meta.collection)}">{seriesLabel}</a>{:else}{meta.collection}{/if}</dd>{/if}
      {#if book && meta.language}<dt>{tx.browse.language}</dt><dd>{meta.language.toUpperCase()}</dd>{/if}
      {#if meta.studios.length}<dt>{book ? tx.browse.publisher : tx.browse.studios}</dt><dd>{meta.studios.join(', ')}</dd>{/if}
      {#if meta.countries.length}<dt>{tx.browse.countries}</dt><dd>{meta.countries.join(', ')}</dd>{/if}
    </dl>
    {#if links.length}<p class="links">{#each links as [label, href]}<a {href} target="_blank" rel="noopener noreferrer">{label} ↗</a>{/each}</p>{/if}
  </Hero>

  <div class="feed-rows">
  {#if item.kind === 'series' && detail.children.length}
    <SeasonSelect label={tx.browse.seasons} options={seasonOptions.map((s) => ({ value: s.id, label: seasonName(s) }))} value={chosenSeason ?? seasonOptions[0]?.id} onchange={(v) => (chosenSeason = v)} />
    {#if seasonDetail?.children.length}
      <EpisodeRow {tx} season={seasonDetail} />
    {/if}
  {:else if item.kind === 'season' && detail.children.length}
    <EpisodeRow {tx} season={detail} />
  {/if}

  {#each [[cast, tx.browse.cast], [guests, tx.browse.guests]] as [people, heading]}
    {#if people.length}
      <Row {tx} title={heading} subtitle={people.length > 12 ? String(people.length) : ''}>
        {#each people as p}
          <svelte:element this={p.personId ? 'a' : 'div'} class="cast" class:person-link={p.personId} href={p.personId ? `#/person/${p.personId}` : undefined}>
            <span class="cast-photo">{#if p.image}<img src="{p.image}?width=160" alt="" loading="lazy" />{:else}{initials(p.name)}{/if}</span>
            <strong class="small">{p.name}</strong>
            {#if p.role}<span class="muted small">{p.role}</span>{/if}
          </svelte:element>
        {/each}
      </Row>
    {/if}
  {/each}

  {#if departments.length}
    <details class="crew-box">
      <summary>{tx.browse.crew} <span class="muted small">{staff.length}</span></summary>
      <div class="crew-grid">
        {#each departments as [dep, people] (dep)}
          <section>
            <h3>{tx.departments[dep] ?? dep}</h3>
            <ul>
              {#each people as p}
                <li>{#if p.personId}<a href="#/person/{p.personId}">{p.name}</a>{:else}{p.name}{/if} <span class="muted">{p.jobs.map(job).join(', ')}</span></li>
              {/each}
            </ul>
          </section>
        {/each}
      </div>
    </details>
  {/if}

  {#if item.kind === 'artist' && detail.children.length}
    <Row {tx} title={tx.browse.albums}>
      {#each detail.children as a (a.id)}
        <Poster href="#/item/{a.id}" title={a.title} subtitle={[a.year, a.episodeCount ? plural(tx.catalog.tracks, a.episodeCount) : null].filter(Boolean).join(' · ')} image={a.image} square />
      {/each}
    </Row>
  {/if}

  {#if album && detail.children.length}
    <section class="chapters">
      <h2 class="section-title">{tx.browse.tracks}</h2>
      {#each discs as [disc, tracks] (disc)}
        {#if discs.length > 1}<h3 class="disc-title">{tx.browse.disc.replace('{n}', disc)}</h3>{/if}
        <ol class="chapter-list track-list">
          {#each tracks as t, i (t.id)}
            <li class:current={nowPlaying(t.id)}>
              <button class="ch-play" onclick={() => listenMusic({ start: t.id })} aria-label="{tx.play.play}: {t.title}">
                <span class="ch-num">{#if nowPlaying(t.id)}<Icon name="play" size={14} />{:else}{t.episode ?? i + 1}{/if}</span>
                <span class="ch-title">{t.title}</span>
                <span class="ch-time">{t.durationMs ? clock(t.durationMs) : ''}</span>
              </button>
            </li>
          {/each}
        </ol>
      {/each}
    </section>
  {/if}

  {#if ['movie', 'episode', 'video'].includes(item.kind)}{#key item.id}<Bookmarks {tx} itemId={item.id} />{/key}{/if}
  {#if book && readable && !readable.name.toLowerCase().endsWith('.pdf')}{#key item.id}<Bookmarks {tx} itemId={item.id} readFile={readable.id} />{/key}{/if}

  {#if chapters.length}
    <section class="chapters">
      <h2 class="section-title">{tx.browse.chapters}</h2>
      <ol class="chapter-list">
        {#each chapters as c, i (c.id)}
          <li class:current={audio.item?.id === item.id && audio.index === i}>
            <button class="ch-play" onclick={() => listen({ chapter: i })} aria-label="{tx.play.play}: {c.title}">
              <span class="ch-num">{#if audio.item?.id === item.id && audio.index === i}<Icon name="play" size={14} />{:else}{i + 1}{/if}</span>
              <span class="ch-title">{c.title}</span>
              <span class="ch-time">{c.durationMs ? clock(c.durationMs) : ''}</span>
            </button>
          </li>
        {/each}
      </ol>
    </section>
  {/if}

  {#if detail.files.length || detail.subtitles.length || detail.issues.length}
  <details class="tech-box" bind:open={techOpen} bind:this={techBox}>
    <summary>{tx.home.technical}</summary>
  {#if detail.files.length}
    <h2 class="section-title">{tx.browse.files}</h2>
    <ul class="file-list">
      {#each detail.files as f}
        <li>
          <code class="small">{f.name}</code>
          <span class="muted small">{[f.version, detail.files.length > 1 && f.part > 1 ? tx.browse.part.replace('{n}', f.part) : null, f.mediaInfo?.durationMs ? clock(f.mediaInfo.durationMs) : null, bytes(f.sizeBytes)].filter(Boolean).join(' · ')}</span>
          {#if f.mediaInfo}<span class="tech small">{mediaSummary(f.mediaInfo)}{#if f.mediaInfo.subtitles.length} · {tx.browse.subtitles}: {f.mediaInfo.subtitles.map((s) => (s.language?.toUpperCase() ?? '?') + (s.forced ? ' (' + tx.browse.forced + ')' : '')).join(', ')}{/if}</span>{/if}
          {#if admin && ['movie', 'episode', 'video'].includes(item?.kind)}<button class="adm-btn ghost small" onclick={() => (subsFor = f)}><Icon name="subtitles" size={16} />{tx.subs.open}</button>{/if}
        </li>
      {/each}
    </ul>
  {/if}
  {#if detail.subtitles.length}
    <h2 class="section-title">{tx.browse.subtitles}</h2>
    <ul class="file-list">
      {#each detail.subtitles as s}<li><code class="small">{s.name}</code><span class="muted small">{subtitleLabel(s)}</span></li>{/each}
    </ul>
  {/if}
  {#if detail.issues.length}
    <h2 class="section-title">{tx.browse.issues}</h2>
    <ul class="plain">{#each detail.issues as i}<li><span class="badge bad">{i.code}</span> <span class="muted small">{i.detail}</span></li>{/each}</ul>
  {/if}
  </details>
  {/if}
  </div>
{:else}
  <p class="muted page2">{tx.browse.loading}</p>
{/if}
{#if editMeta && item}<MetadataEditor {tx} row={{ item, localTitle: item.title, localYear: item.year }} start={editMeta} onclose={() => (editMeta = null)} onsaved={reload} onnotice={say} onerror={say} />{/if}
{#if subsFor}<SubtitleSearch {tx} file={subsFor} onclose={() => (subsFor = null)} onchanged={reload} />{/if}
