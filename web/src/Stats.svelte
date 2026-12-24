<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Watch statistics and Year in review: only the signed-in profile's own watching. -->
<script>
  import Icon from './Icon.svelte'
  import { api, ApiError } from './api.js'

  let { tx, year = null } = $props()
  const t = $derived(tx.stats)
  let data = $state(null)
  let error = $state('')

  async function load(y) {
    error = ''
    try {
      data = await api.stats(y)
    } catch (e) {
      error = e instanceof ApiError ? e.message : String(e)
    }
  }
  $effect(() => {
    load(year)
  })

  /** A readable duration: "12 h 30 min", under an hour only minutes. */
  function span(ms) {
    if (ms > 0 && ms < 60000) return '< 1 min'
    const minutes = Math.round(ms / 60000)
    const h = Math.floor(minutes / 60)
    const m = minutes % 60
    if (!h) return `${m} min`
    return m ? `${h.toLocaleString(tx.code)} h ${m} min` : `${h.toLocaleString(tx.code)} h`
  }
  const hours = (ms) => (ms > 0 && ms < 3600000 ? span(ms) : (ms / 3600000).toLocaleString(tx.code, { maximumFractionDigits: ms < 36000000 ? 1 : 0 }) + ' h')
  const date = (iso) => new Date(iso + 'T12:00:00').toLocaleDateString(tx.code, { day: 'numeric', month: 'long', year: 'numeric' })
  const weekday = (i) => new Date(2026, 10, 30 + i).toLocaleDateString(tx.code, { weekday: 'long' }) // 30 Nov 2026 is a Monday
  const monthName = (m) => new Date(2026, m - 1, 1).toLocaleDateString(tx.code, { month: 'short' })

  const maxMonth = $derived(data ? Math.max(1, ...data.months.map((m) => m.libraryMs + m.liveMs)) : 1)
  const maxDay = $derived(data ? Math.max(1, ...data.weekdays) : 1)
  const favouriteDay = $derived(data && data.weekdays.some((d) => d > 0) ? data.weekdays.indexOf(Math.max(...data.weekdays)) : -1)
  const maxGenre = $derived(data?.genres.length ? data.genres[0].ms : 1)
  const maxStation = $derived(data?.stations.length ? data.stations[0].ms : 1)
</script>

<section class="stats">
  <header class="stats-head">
    <h1>{t.title.replace('{year}', data?.year ?? year ?? '')}</h1>
    {#if data && data.years.length > 1}
      <select aria-label={t.year} value={data.year} onchange={(e) => (location.hash = `#/stats/${e.currentTarget.value}`)}>
        {#each data.years as y (y)}<option value={y}>{y}</option>{/each}
      </select>
    {/if}
  </header>
  {#if error}
    <p class="error banner" role="alert">{error}</p>
  {:else if !data}
    <p class="muted">{t.loading}</p>
  {:else if !data.totalMs}
    <p class="muted">{t.empty}</p>
    {#if data.since}<p class="muted small">{t.since.replace('{date}', date(data.since))}</p>{/if}
  {:else}
    {#if data.since}<p class="muted small">{t.since.replace('{date}', date(data.since))}</p>{/if}
    <div class="stat-tiles">
      <div class="stat-tile st-total"><span class="muted">{t.total}</span><strong>{hours(data.totalMs)}</strong><span class="muted small">{span(data.totalMs)}</span></div>
      <div class="stat-tile"><span class="muted"><i class="st-dot st-lib"></i>{t.library}</span><strong>{hours(data.libraryMs)}</strong></div>
      <div class="stat-tile"><span class="muted"><i class="st-dot st-live"></i>{t.live}</span><strong>{hours(data.liveMs)}</strong></div>
      <div class="stat-tile"><span class="muted">{t.titles}</span><strong>{data.titles.toLocaleString(tx.code)}</strong></div>
      <div class="stat-tile"><span class="muted">{t.days}</span><strong>{data.days.toLocaleString(tx.code)}</strong></div>
    </div>

    <h2>{t.months}</h2>
    <div class="legend muted small"><span><i class="st-dot st-lib"></i>{t.library}</span><span><i class="st-dot st-live"></i>{t.live}</span></div>
    <div class="month-chart" role="img" aria-label={t.months}>
      {#each data.months as m (m.month)}
        <div class="month" title="{monthName(m.month)}: {t.library} {span(m.libraryMs)}, {t.live} {span(m.liveMs)}">
          <div class="bar-stack">
            {#if m.liveMs}<span class="bar st-live" style="height: {(m.liveMs / maxMonth) * 100}%"></span>{/if}
            {#if m.libraryMs}<span class="bar st-lib" style="height: {(m.libraryMs / maxMonth) * 100}%"></span>{/if}
          </div>
          <span class="muted small">{monthName(m.month)}</span>
        </div>
      {/each}
    </div>
    <table class="sr-only">
      <thead><tr><th>{t.month}</th><th>{t.library}</th><th>{t.live}</th></tr></thead>
      <tbody>{#each data.months as m (m.month)}<tr><td>{monthName(m.month)}</td><td>{span(m.libraryMs)}</td><td>{span(m.liveMs)}</td></tr>{/each}</tbody>
    </table>

    <div class="stat-facts">
      {#if data.bestDay}<div class="stat-tile"><span class="muted">{t.bestDay}</span><strong>{date(data.bestDay.date)}</strong><span class="muted small">{span(data.bestDay.ms)}</span></div>{/if}
      {#if favouriteDay >= 0}<div class="stat-tile"><span class="muted">{t.favouriteDay}</span><strong>{weekday(favouriteDay)}</strong></div>{/if}
    </div>
    {#if favouriteDay >= 0}
      <div class="week-chart" role="img" aria-label={t.weekdays}>
        {#each data.weekdays as ms, i (i)}
          <div class="week-row" title="{weekday(i)}: {span(ms)}"><span class="muted small">{weekday(i)}</span><span class="hbar st-lib" style="width: {(ms / maxDay) * 100}%"></span><span class="small">{span(ms)}</span></div>
        {/each}
      </div>
    {/if}

    {#if data.series.length}
      <h2>{t.series}</h2>
      <ol class="plain top-titles">
        {#each data.series as s (s.item.id)}
          <li><a href="#/item/{s.item.id}">{#if s.item.image}<img src="{s.item.image}?width=160" alt="" />{/if}<span><strong>{s.item.title}</strong><span class="muted small">{span(s.ms)} · {t.episodes.replace('{n}', s.episodes)}</span></span></a></li>
        {/each}
      </ol>
    {/if}
    {#if data.movies.length}
      <h2>{t.movies}</h2>
      <ol class="plain top-titles">
        {#each data.movies as s (s.item.id)}
          <li><a href="#/item/{s.item.id}">{#if s.item.image}<img src="{s.item.image}?width=160" alt="" />{/if}<span><strong>{s.item.title}</strong><span class="muted small">{span(s.ms)}</span></span></a></li>
        {/each}
      </ol>
    {/if}
    {#if data.stations.length}
      <h2>{t.stations}</h2>
      <div class="week-chart">
        {#each data.stations as s (s.id ?? s.name)}
          <div class="week-row" title="{s.name}: {span(s.ms)}"><span class="small">{s.name}</span><span class="hbar st-live" style="width: {(s.ms / maxStation) * 100}%"></span><span class="small">{span(s.ms)}</span></div>
        {/each}
      </div>
    {/if}
    {#if data.genres.length}
      <h2>{t.genres}</h2>
      <div class="week-chart">
        {#each data.genres as g (g.name)}
          <div class="week-row" title="{g.name}: {span(g.ms)}"><span class="small">{g.name}</span><span class="hbar st-lib" style="width: {(g.ms / maxGenre) * 100}%"></span><span class="small">{span(g.ms)}</span></div>
        {/each}
      </div>
    {/if}
    <p class="muted small"><Icon name="info" size={14} /> {t.private}</p>
  {/if}
</section>

<style>
  .stats { max-width: 1000px; margin: 0 auto; padding: 16px 20px 40px; }
  .stats-head { display: flex; align-items: center; justify-content: space-between; gap: 16px; flex-wrap: wrap; }
  .stats h1 { margin: 0; }
  .stats h2 { margin: 32px 0 12px; font-size: 20px; }
  .stat-tiles, .stat-facts { display: grid; grid-template-columns: repeat(auto-fit, minmax(160px, 1fr)); gap: 12px; margin-top: 16px; }
  .stat-tile { display: grid; gap: 4px; padding: 16px; border-radius: 14px; background: var(--panel); border: 1px solid var(--line); }
  .stat-tile strong { font-size: 26px; }
  .stat-tile.st-total strong { font-size: 36px; }
  .st-dot { display: inline-block; flex: none; width: 10px; height: 10px; border-radius: 3px; margin-right: 6px; }
  .st-lib { background: #8b6cff; }
  .st-live { background: #2ec4b6; }
  .legend { display: flex; gap: 18px; margin-bottom: 8px; }
  .legend span, .stat-tile > span:first-child { display: inline-flex; align-items: center; }
  .month-chart { display: grid; grid-template-columns: repeat(12, 1fr); gap: 6px; height: 200px; align-items: end; }
  .month { display: grid; grid-template-rows: 1fr auto; height: 100%; text-align: center; gap: 4px; }
  .bar-stack { display: flex; flex-direction: column; justify-content: flex-end; gap: 2px; height: 100%; }
  .bar { display: block; width: 70%; margin: 0 auto; border-radius: 4px 4px 0 0; min-height: 2px; }
  .bar.st-live + .bar.st-lib { border-radius: 0; }
  .week-chart { display: grid; gap: 8px; margin-top: 12px; }
  .week-row { display: grid; grid-template-columns: minmax(90px, 160px) minmax(0, 1fr) 96px; align-items: center; gap: 10px; }
  .week-row > span:first-child { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .week-row > span:last-child { text-align: right; }
  .hbar { display: block; max-width: 100%; height: 12px; border-radius: 0 4px 4px 0; min-width: 2px; }
  .top-titles { display: grid; gap: 8px; padding-left: 0; list-style: none; }
  .top-titles a { display: flex; align-items: center; gap: 14px; color: inherit; text-decoration: none; padding: 8px; border-radius: 12px; }
  .top-titles a:hover { background: var(--panel); }
  .top-titles img { width: 48px; aspect-ratio: 2 / 3; object-fit: cover; border-radius: 6px; }
  .top-titles a > span:last-child { display: grid; gap: 2px; }
  .top-titles { counter-reset: rank; }
  .top-titles li { counter-increment: rank; }
  .top-titles a::before { content: counter(rank) '.'; width: 24px; flex: none; text-align: right; font-weight: 700; color: var(--muted); }
  .sr-only { position: absolute; width: 1px; height: 1px; overflow: hidden; clip: rect(0 0 0 0); }
</style>
