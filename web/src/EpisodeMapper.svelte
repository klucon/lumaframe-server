<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Media manager: manual assignment of series files to seasons and episodes at the provider (specials, several episodes in a file). -->
<script>
  import Icon from './Icon.svelte'
  import { api, ApiError } from './api.js'

  let { tx, series, onclose, onnotice, onerror } = $props()
  let data = $state(null)
  let failed = $state('')
  let episodes = $state({})
  let edits = $state({})
  let busy = $state(null)
  const message = (e) => (e instanceof ApiError ? e.message : String(e))
  const pad = (n) => String(n).padStart(2, '0')
  const code = (s, e, end) => (s == null || e == null ? '—' : `S${pad(s)}E${pad(e)}${end && end > e ? `-E${pad(end)}` : ''}`)

  async function load() {
    try {
      data = await api.admin.seriesEpisodes(series.item.id)
      const seasons = new Set(data.local.map((l) => l.mappedSeason ?? l.season).filter((s) => s != null))
      for (const s of seasons) loadSeason(s)
    } catch (e) {
      failed = e instanceof ApiError && e.status === 404 ? tx.media.seriesNotMatched : message(e)
    }
  }
  load()

  async function loadSeason(season) {
    if (season == null || episodes[season]) return
    episodes[season] = 'loading'
    try {
      episodes[season] = await api.admin.seasonEpisodes(series.item.id, season)
    } catch {
      episodes[season] = []
    }
  }
  const list = (season) => (Array.isArray(episodes[season]) ? episodes[season] : [])
  const titleOf = (season, ep) => list(season).find((x) => x.number === ep)?.title

  // Editing a row: default values from the assignment, otherwise from the file numbers.
  function edit(l) {
    const season = l.mappedSeason ?? l.season ?? 1
    edits[l.itemId] = { season, episode: l.mappedEpisode ?? l.episode ?? 1, end: l.mappedEnd ?? '' }
    loadSeason(season)
  }
  function changeSeason(id, value) {
    edits[id].season = Number(value)
    edits[id].episode = list(edits[id].season)[0]?.number ?? 1
    edits[id].end = ''
    loadSeason(edits[id].season)
  }
  async function save(l) {
    const e = edits[l.itemId]
    busy = l.itemId
    try {
      await api.admin.mapEpisode(l.itemId, e.season, e.episode, e.end === '' ? null : Number(e.end))
      delete edits[l.itemId]
      onnotice(tx.media.episodeSaved.replace('{code}', code(e.season, e.episode, e.end === '' ? null : Number(e.end))))
      await load()
    } catch (err) {
      onerror(message(err))
    } finally {
      busy = null
    }
  }
  async function reset(l) {
    busy = l.itemId
    try {
      await api.admin.unmapEpisode(l.itemId)
      delete edits[l.itemId]
      onnotice(tx.media.episodeReset)
      await load()
    } catch (err) {
      onerror(message(err))
    } finally {
      busy = null
    }
  }
  const seasonName = (n) => data?.seasons.find((s) => s.number === n)?.name ?? (n === 0 ? tx.browse.specials : tx.browse.season.replace('{n}', n))
</script>

<div class="drawer-shade" onclick={onclose} role="presentation"></div>
<div class="ext-modal-wrap">
  <div class="ext-modal ep-modal" role="dialog" aria-modal="true" aria-labelledby="ep-title">
    <header class="ext-modal-head">
      <span class="ext-icon big"><Icon name="tv" size={28} /></span>
      <div class="ext-card-title">
        <h2 id="ep-title">{tx.media.episodesTitle}: {series.matchedTitle ?? series.localTitle}</h2>
        <span class="muted small">{series.localTitle}{#if data} · {data.provider.toUpperCase()} {data.providerId}{/if}</span>
      </div>
      <button class="icon-btn" onclick={onclose} aria-label={tx.health.close}><Icon name="close" size={18} /></button>
    </header>
    <div class="ext-modal-body">
      {#if failed}
        <p class="error">{failed}</p>
      {:else if !data}
        <p class="muted">{tx.browse.loading}</p>
      {:else}
        <p class="muted small">{tx.media.episodesHint}</p>
        <div class="ep-table">
          <div class="ep-row head"><span>{tx.media.colFile}</span><span>{tx.media.colFileCode}</span><span>{tx.media.colTarget}</span><span></span></div>
          {#each data.local as l (l.itemId)}
            {@const mapped = l.mappedSeason != null}
            {@const e = edits[l.itemId]}
            <div class="ep-row" class:manual={mapped} class:missing={!l.providerTitle}>
              <span class="ep-file" title={l.file}>{l.file}</span>
              <span class="ep-code">{code(l.season, l.episode, l.episodeEnd)}</span>
              {#if e}
                <span class="ep-edit">
                  <select value={e.season} onchange={(ev) => changeSeason(l.itemId, ev.currentTarget.value)} aria-label={tx.media.season}>
                    {#each data.seasons as s (s.number)}<option value={s.number}>{seasonName(s.number)} ({s.episodes})</option>{/each}
                  </select>
                  <select bind:value={e.episode} aria-label={tx.media.episode}>
                    {#each list(e.season) as x (x.number)}<option value={x.number}>E{pad(x.number)}{x.title ? ` – ${x.title}` : ''}</option>{/each}
                  </select>
                  <select bind:value={e.end} aria-label={tx.media.episodeEnd}>
                    <option value="">{tx.media.singleEpisode}</option>
                    {#each list(e.season).filter((x) => x.number > e.episode) as x (x.number)}<option value={x.number}>{tx.media.toEpisode} E{pad(x.number)}</option>{/each}
                  </select>
                </span>
                <span class="ep-actions">
                  <button class="adm-btn primary" onclick={() => save(l)} disabled={busy === l.itemId}><Icon name="check" size={16} />{tx.admin.save}</button>
                  <button class="adm-btn ghost" onclick={() => delete edits[l.itemId]}>{tx.admin.cancel}</button>
                </span>
              {:else}
                <span class="ep-target">
                  <strong>{mapped ? code(l.mappedSeason, l.mappedEpisode, l.mappedEnd) : code(l.season, l.episode, l.episodeEnd)}</strong>
                  {#if l.providerTitle}<span>{l.providerTitle}</span>{:else}<span class="warn-text">{tx.media.noEpisodeData}</span>{/if}
                  {#if mapped}<span class="mm-badge manual">{tx.media.status.manual}</span>{/if}
                </span>
                <span class="ep-actions">
                  <button class="adm-btn ghost" onclick={() => edit(l)}><Icon name="edit" size={16} />{tx.media.change}</button>
                  {#if mapped}<button class="adm-btn ghost" onclick={() => reset(l)} disabled={busy === l.itemId}>{tx.media.byFile}</button>{/if}
                </span>
              {/if}
            </div>
          {:else}
            <p class="muted mm-empty">{tx.media.noEpisodes}</p>
          {/each}
        </div>
      {/if}
    </div>
    <footer class="ext-modal-foot"><span class="spacer"></span><button class="adm-btn ghost" onclick={onclose}>{tx.health.close}</button></footer>
  </div>
</div>
