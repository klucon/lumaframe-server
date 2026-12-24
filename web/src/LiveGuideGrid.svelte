<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- The live TV guide: a time grid – channels on the left, programmes on the axis, a "now" line; a click shows the programme detail
     with a menu: Watch live, Remind me, Search elsewhere and a match in the library. -->
<script>
  import { api } from './api.js'
  import { recordingIndex, recordingsChanged } from './recordings.js'
  import Icon from './Icon.svelte'
  import { reminderKey, remindersChanged } from './reminders.js'

  let { tx, channels } = $props()
  // 3 hours fit the window width, 8 h ahead is loaded for scrolling.
  const VISIBLE_HOURS = 3
  const HOURS = 8
  let viewport = $state(0)
  const PX_PER_MIN = $derived(Math.max(4, viewport / (VISIBLE_HOURS * 60)))
  let guide = $state(null)
  let selected = $state(null)
  let clock = $state(Date.now())
  let scroller = $state(null)
  // The axis start: half an hour before "now", rounded down to a half hour.
  const origin = Math.floor((Date.now() - 30 * 60000) / (30 * 60000)) * 30 * 60000
  const width = $derived(HOURS * 60 * PX_PER_MIN)

  api.live.guide(HOURS).then((g) => (guide = g)).catch(() => (guide = []))
  $effect(() => {
    const t = setInterval(() => (clock = Date.now()), 60000)
    return () => clearInterval(t)
  })
  $effect(() => {
    if (scroller && guide && viewport) scroller.scrollLeft = Math.max(0, x(Date.now()) - Math.min(120, viewport / 6))
  })

  const x = (ms) => ((ms - origin) / 60000) * PX_PER_MIN
  const byId = $derived(Object.fromEntries((channels ?? []).map((c) => [c.id, c])))
  // Every channel has a row, even without a guide – it shows "Guide not available" and can be started.
  const programmesOf = $derived(Object.fromEntries((guide ?? []).map((g) => [g.channelId, g.programmes])))
  const rows = $derived((channels ?? []).map((c) => ({ channelId: c.id, programmes: programmesOf[c.id] ?? [] })))
  const anyProgramme = $derived(rows.some((r) => r.programmes.length))
  const ticks = Array.from({ length: HOURS * 2 }, (_, i) => origin + i * 30 * 60000)
  const hm = (ms) => new Date(ms).toLocaleTimeString(tx.locale, { hour: '2-digit', minute: '2-digit' })
  const block = (p) => {
    const left = Math.max(0, x(Date.parse(p.start)))
    const right = Math.min(width, x(Date.parse(p.stop)))
    return { left, w: Math.max(0, right - left) }
  }
  const airing = (p) => Date.parse(p.start) <= clock && Date.parse(p.stop) > clock

  // The bubble above a programme: above the programme block, an arrow down to the cursor; at the window edge the bubble shifts.
  const TIP_W = 300
  let tip = $state(null)
  function hover(e, p, channel) {
    const rect = e.currentTarget.getBoundingClientRect()
    const left = Math.min(Math.max(e.clientX, TIP_W / 2 + 8), window.innerWidth - TIP_W / 2 - 8)
    tip = { p, channel, left, top: rect.top, arrow: e.clientX - left }
  }
  // Reminders and a match of the programme title in the library
  // A click on a programme: a running one starts the channel like a click on its name; a past and future one shows the detail
  // (reminder, search). Right click: the context menu.
  function open(p, channel) {
    if (airing(p)) location.hash = `#/live/${channel.id}`
    else selected = { p, channel }
  }
  let reminders = $state(new Set())
  const loadReminders = () => api.live.reminders().then((list) => (reminders = new Set(list.map((r) => reminderKey(r.channelId, r.start))))).catch(() => {})
  loadReminders()
  let notice = $state('')
  // Recording
  let recordings = $state(recordingIndex(null))
  const loadRecordings = () => api.live.recordings().then((d) => (recordings = recordingIndex(d))).catch(() => {})
  loadRecordings()
  async function toggleRecording(sel, repeat) {
    notice = ''
    const on = repeat ? recordings.repeated(sel.channel.id, sel.p) : recordings.recorded(sel.channel.id, sel.p)
    try {
      await (on ? api.live.cancelRecording : api.live.record)(sel.channel.id, sel.p.start, repeat)
    } catch (e) {
      notice = e.message
    }
    recordingsChanged()
  }
  async function toggleReminder(sel) {
    const key = reminderKey(sel.channel.id, sel.p.start)
    notice = ''
    try {
      if (reminders.has(key)) await api.live.forget(sel.channel.id, sel.p.start)
      else {
        await api.live.remind(sel.channel.id, sel.p)
        if ('Notification' in window && Notification.permission === 'default') await Notification.requestPermission().catch(() => {})
        if (!('Notification' in window) || Notification.permission === 'denied') notice = tx.live.notificationsBlocked
      }
    } catch {}
    await loadReminders()
    remindersChanged()
  }
  const fold = (t) => String(t ?? '').normalize('NFD').replace(/\p{Diacritic}/gu, '').toLowerCase().replace(/[^\p{L}\p{N}]+/gu, ' ').trim()
  let matches = $state([])
  $effect(() => {
    const title = selected?.p.title
    matches = []
    if (!title || title.length < 2) return
    api
      .search({ q: title.slice(0, 120) })
      .then((r) => {
        if (selected?.p.title === title) matches = (r.items ?? []).filter((i) => fold(i.title) === fold(title)).slice(0, 3)
      })
      .catch(() => {})
  })
  const started = (p) => Date.parse(p.start) <= clock
  const facts = (p) => [p.subtitle, p.episode, p.category, p.year].filter(Boolean).join(' · ')
  const excerpt = (text) => (text && text.length > 160 ? text.slice(0, 157).trimEnd() + '…' : text)
</script>

<svelte:window onlf-reminders={loadReminders} onlf-recordings={loadRecordings} />

{#if guide === null}
  <p class="muted">{tx.live.loading}</p>
{:else if !rows.length}
  <div class="empty"><strong>{tx.live.noGuideTitle}</strong><p class="muted">{tx.live.noGuideText}</p></div>
{:else}
  {#if !anyProgramme}<div class="empty"><strong>{tx.live.noGuideTitle}</strong><p class="muted">{tx.live.noGuideText}</p></div>{/if}
  <div class="epg-grid">
    <div class="epg-names">
      <div class="epg-corner"></div>
      {#each rows as r (r.channelId)}
        <a class="epg-name" class:off-air={byId[r.channelId].offAir} href="#/live/{r.channelId}" title={byId[r.channelId].offAir ? `${byId[r.channelId].name} · ${tx.live.offAir}` : byId[r.channelId].name}>
          <span class="live-logo small">{#if byId[r.channelId].logo}<img src={byId[r.channelId].logo} alt="" loading="lazy" />{/if}</span>
          <span>{byId[r.channelId].name}</span>
        </a>
      {/each}
    </div>
    <div class="epg-scroll" bind:this={scroller} bind:clientWidth={viewport} onscroll={() => (tip = null)}>
      <div class="epg-canvas" style="width: {width}px">
        <div class="epg-times">{#each ticks as t (t)}<span style="left: {x(t)}px">{hm(t)}</span>{/each}</div>
        {#each rows as r (r.channelId)}
          <div class="epg-row">
            {#if !r.programmes.length}
              <a class="epg-none" href="#/live/{r.channelId}"><span>{tx.live.programmeUnavailable}</span></a>
            {/if}
            {#each r.programmes as p (p.start)}
              {@const b = block(p)}
              {#if b.w > 0}
                <button class="epg-prog" class:now={airing(p)} class:active={selected?.p === p} style="left: {b.left}px; width: {b.w}px" onclick={() => open(p, byId[r.channelId])} data-station={r.channelId} data-start={p.start} data-stop={p.stop} data-title={p.title} onmousemove={(e) => hover(e, p, byId[r.channelId])} onmouseleave={() => (tip = null)} aria-label={p.title}>
                  <strong>{p.title}</strong><span>{#if recordings.recorded(r.channelId, p)}<i class="rec-dot" title={tx.recordings.willRecord}></i>{/if}{hm(Date.parse(p.start))}</span>
                </button>
              {/if}
            {/each}
          </div>
        {/each}
        <div class="epg-nowline" style="left: {x(clock)}px"></div>
      </div>
    </div>
  </div>
  {#if tip}
    <div class="epg-tip" role="tooltip" style="left: {tip.left}px; top: {tip.top}px; width: {TIP_W}px; --arrow: {tip.arrow}px">
      <span class="live-epg-time">{tip.channel.name} · {hm(Date.parse(tip.p.start))}–{hm(Date.parse(tip.p.stop))}{#if airing(tip.p)}<b class="epg-tip-now">{tx.live.nowAiring}</b>{/if}</span>
      <strong>{tip.p.title}</strong>
      {#if tip.p.description}<p>{excerpt(tip.p.description)}</p>{/if}
      {#if airing(tip.p)}<p class="muted small">{tx.live.clickToWatch}</p>{/if}
    </div>
  {/if}
  {#if selected}
    <section class="epg-detail panel">
      <div>
        <span class="live-epg-time">{selected.channel.name} · {hm(Date.parse(selected.p.start))}–{hm(Date.parse(selected.p.stop))}{#if airing(selected.p)}<b class="epg-tip-now">{tx.live.nowAiring}</b>{/if}</span>
        <h3>{selected.p.title}</h3>
        {#if facts(selected.p)}<p class="epg-facts">{facts(selected.p)}</p>{/if}
        {#if selected.p.description}<p class="muted">{selected.p.description}</p>{/if}
        {#if matches.length}
          <p class="epg-library">{tx.live.inLibrary}: {#each matches as m, i (m.id)}{#if i}, {/if}<a href="#/item/{m.id}">{m.title}{#if m.year} ({m.year}){/if}</a>{/each}</p>
        {/if}
        {#if notice}<p class="muted small">{notice}</p>{/if}
      </div>
      <div class="epg-actions">
        {#if airing(selected.p)}<a class="button primary" href="#/live/{selected.channel.id}"><Icon name="play" size={16} />{tx.live.watchLive}</a>{/if}
        {#if !started(selected.p)}
          {@const on = reminders.has(reminderKey(selected.channel.id, selected.p.start))}
          <button class="button" class:active={on} aria-pressed={on} onclick={() => toggleReminder(selected)}><Icon name="bell" size={16} />{on ? tx.live.forget : tx.live.remind}</button>
        {/if}
        {#if recordings.can(selected.channel.id) && Date.parse(selected.p.stop) > clock}
          {@const on = recordings.recorded(selected.channel.id, selected.p)}
          {@const all = recordings.repeated(selected.channel.id, selected.p)}
          <button class="button" class:active={on} aria-pressed={on} onclick={() => toggleRecording(selected, false)}><Icon name={on ? 'stop' : 'record'} size={16} />{on ? tx.recordings.cancelOne : tx.recordings.record}</button>
          <button class="button" class:active={all} aria-pressed={all} onclick={() => toggleRecording(selected, true)}><Icon name="repeat" size={16} />{all ? tx.recordings.cancelAll : tx.recordings.recordAll}</button>
        {/if}
        <a class="button" href="#/search?q={encodeURIComponent(selected.p.title)}"><Icon name="search" size={16} />{tx.live.searchElsewhere}</a>
      </div>
    </section>
  {/if}
{/if}
