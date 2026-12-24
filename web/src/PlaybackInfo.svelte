<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- The playback Info menu: the state in one sentence, the progress of the last two minutes, data and outages. -->
<script>
  import { untrack } from 'svelte'
  import Icon from './Icon.svelte'
  import ReportProblem from './ReportProblem.svelte'
  import { clock } from './i18n.js'
  import { WINDOW_MS } from './playbackHealth.js'
  import { runningVersion } from './version.js'

  let { tx, video, health, details = null, title = '', audioTracks = [], audioIndex = 0, subtitles = [], subtitleIndex = -1, tracksReady = true } = $props()

  const s = $derived(tx.player.stats)
  const h = $derived(tx.player.health)
  const locale = $derived(tx.locale)
  const number = (n, digits = 1) => n.toLocaleString(locale, { maximumFractionDigits: digits, minimumFractionDigits: digits })
  const seconds = (n) => `${number(n)} s`
  const megabits = (bps) => `${number(bps / 1e6)} Mb/s`
  const timeOf = (at) => new Date(at).toLocaleTimeString(locale, { hour: '2-digit', minute: '2-digit', second: '2-digit' })

  const SHOWN_TRACKS = 8
  function trackList(list, active, activeText) {
    if (!list.length) return tracksReady ? h.none : ''
    const names = list.map((t) => (t.index === active ? `${t.label} (${activeText})` : t.label))
    // The enabled track must be visible even in a long list.
    const first = list.findIndex((t) => t.index === active)
    if (first >= SHOWN_TRACKS) names.unshift(...names.splice(first, 1))
    return [...names.slice(0, SHOWN_TRACKS), names.length > SHOWN_TRACKS ? h.moreTracks.replace('{n}', names.length - SHOWN_TRACKS) : ''].filter(Boolean).join('\n')
  }
  const oneLine = (value) => String(value).replaceAll('\n', ', ')

  function read() {
    const now = health.read()
    const last = now.outages[0]
    const key = now.verdict === 'source' && health.converting?.() ? 'conversion' : now.verdict
    const running = [
      now.playedMs >= 1000 ? h.running.replace('{t}', clock(now.playedMs)) : '',
      now.startupMs !== null ? h.startup.replace('{t}', seconds(now.startupMs / 1000)) : '',
    ].filter(Boolean)
    const sample = now.samples.at(-1)
    return {
      ...now,
      tone: ['ok', 'recovered', 'start', 'paused'].includes(key) ? 'good' : 'bad',
      sentence: h.verdicts[key].replace('{time}', last ? timeOf(last.at) : '').replace('{length}', last ? seconds(last.ms / 1000) : ''),
      running: running.join(' · '),
      rows: [
        ...(details?.() ?? []),
        [s.shown, video.videoWidth ? `${video.videoWidth}×${video.videoHeight}` : ''],
        [h.audio, trackList(audioTracks, audioIndex, h.playing)],
        [h.subtitles, trackList(subtitles, subtitleIndex, h.on)],
        [s.buffer, sample ? seconds(sample.buffer) : ''],
        [s.stalls, now.stalls ? h.stallSum.replace('{n}', now.stalls).replace('{t}', seconds(now.stallMs / 1000)) : h.noStall],
        [s.dropped, now.frames ? `${s.of.replace('{n}', now.dropped.toLocaleString(locale)).replace('{total}', now.frames.toLocaleString(locale))} (${number((now.dropped / now.frames) * 100, 2)} %)` : ''],
      ].filter(([, value]) => value),
    }
  }
  let view = $state.raw(untrack(read))
  $effect(() => {
    const t = setInterval(() => (view = untrack(read)), 1000)
    return () => clearInterval(t)
  })

  // Chart: horizontally the last two minutes (now = right), each value has its own bar and scale.
  const SPAN = WINDOW_MS / 1000
  const HEIGHT = 40
  const charts = $derived(
    [
      { key: 'buffer', label: s.buffer, format: seconds },
      { key: 'rate', label: h.received, format: megabits },
    ]
      .map((c) => {
        const points = view.samples.filter((p) => p[c.key] !== null).map((p) => ({ x: SPAN - (view.t - p.t) / 1000, value: p[c.key] }))
        const top = Math.max(...points.map((p) => p.value), 0)
        const line = points.map((p, i) => `${i ? 'L' : 'M'}${p.x.toFixed(1)} ${(HEIGHT - 2 - (p.value / (top || 1)) * (HEIGHT - 6)).toFixed(1)}`).join('')
        return { ...c, points, top, line, area: points.length ? `${line}L${points.at(-1).x.toFixed(1)} ${HEIGHT}L${points[0].x.toFixed(1)} ${HEIGHT}Z` : '' }
      })
      .filter((c) => c.points.length > 1),
  )
  const bands = $derived(
    view.outages.map((o) => ({ from: SPAN - (view.wall - o.at) / 1000, length: Math.max(1, o.ms / 1000) })).filter((b) => b.from + b.length > 0),
  )
  // The buffer has a value in the chart too; in the copy and the report it stays among the data.
  const shownRows = $derived(view.rows.filter(([label]) => label !== s.buffer || !charts.length))
  let hover = $state(null) // seconds from the left edge
  const point = (e) => {
    const box = e.currentTarget.getBoundingClientRect()
    hover = Math.min(SPAN, Math.max(0, ((e.clientX - box.left) / box.width) * SPAN))
  }
  const nearest = (points) => points.reduce((best, p) => (Math.abs(p.x - hover) < Math.abs(best.x - hover) ? p : best), points[0])

  const SHOWN_OUTAGES = 5
  const outageText = (o) => `${timeOf(o.at)} · ${seconds(o.ms / 1000)}${o.now ? ` · ${h.still}` : ''}`

  let copied = $state('')
  async function copy() {
    const text = [
      title,
      new Date().toLocaleString(locale),
      view.sentence,
      view.running,
      ...view.rows.map(([label, value]) => `${label}: ${oneLine(value)}`),
      ...(view.outages.length ? [`${h.outages}:`, ...view.outages.map((o) => `- ${outageText(o)}`)] : []),
      `Lumaframe ${runningVersion() ?? ''}`.trim(),
      navigator.userAgent,
    ].filter(Boolean).join('\n')
    copied = (await toClipboard(text)) ? h.copied : h.copyFailed
    setTimeout(() => (copied = ''), 3000)
  }
  // The browser clipboard works only on HTTPS; in a home network over http the older method with selected text helps.
  let root
  async function toClipboard(text) {
    try {
      await navigator.clipboard.writeText(text)
      return true
    } catch {
      const area = document.createElement('textarea')
      area.value = text
      area.style.cssText = 'position:fixed;opacity:0'
      root.append(area) // in full screen only an element inside the player can be selected
      area.select()
      const done = document.execCommand('copy')
      area.remove()
      return done
    }
  }
  const reportRows = () => [[h.state, view.sentence], ...view.rows.map(([label, value]) => [label, oneLine(value)]), [h.outages, view.outages.slice(0, SHOWN_OUTAGES).map(outageText).join(', ')]]
</script>

<div class="pb" bind:this={root}>
  <p class="pb-state" class:bad={view.tone === 'bad'}><Icon name={view.tone === 'bad' ? 'flag' : 'check'} size={20} /><span>{view.sentence}</span></p>
  {#if view.running}<p class="pb-running">{view.running}</p>{/if}

  {#if charts.length}
    <div class="pb-charts">
      {#each charts as c (c.key)}
        {@const at = hover === null ? null : nearest(c.points)}
        <div class="pb-chart-head"><span>{c.label}</span><span>{c.format((at ?? c.points.at(-1)).value)}{#if at}<small>&nbsp;· {h.ago.replace('{n}', Math.max(0, Math.round(SPAN - at.x)))}</small>{/if}</span></div>
        <!-- svelte-ignore a11y_no_static_element_interactions (values under the pointer; the last value is in the header and in the data) -->
        <div class="pb-chart" onpointermove={point} onpointerleave={() => (hover = null)}>
          <svg viewBox="0 0 {SPAN} {HEIGHT}" preserveAspectRatio="none" aria-hidden="true">
            {#each bands as b (b.from)}<rect class="pb-outage" x={b.from} y="0" width={b.length} height={HEIGHT} />{/each}
            <path class="pb-area" d={c.area} /><path class="pb-line" d={c.line} />
            {#if at}<line class="pb-cross" x1={at.x} x2={at.x} y1="0" y2={HEIGHT} />{/if}
          </svg>
          <small>{h.max.replace('{v}', c.format(c.top))}</small>
        </div>
      {/each}
      <div class="pb-axis"><span>{h.axisFrom}</span>{#if bands.length}<span class="pb-key"><i></i>{h.outage}</span>{/if}<span>{h.axisNow}</span></div>
    </div>
  {/if}

  {#if view.outages.length}
    <div class="pb-outages">
      <strong>{h.outages}</strong>
      <ul>{#each view.outages.slice(0, SHOWN_OUTAGES) as o (o.at)}<li>{outageText(o)}</li>{/each}</ul>
      {#if view.stalls > SHOWN_OUTAGES}<span>{h.moreOutages.replace('{n}', view.stalls - SHOWN_OUTAGES)}</span>{/if}
    </div>
  {/if}

  <dl class="pc-stats">{#each shownRows as [label, value] (label)}<dt>{label}</dt><dd>{value}</dd>{/each}</dl>

  <div class="pb-actions">
    <button type="button" class="report-btn" onclick={copy}><Icon name={copied === h.copied ? 'check' : 'copy'} size={18} /> <span aria-live="polite">{copied || h.copy}</span></button>
    <ReportProblem {tx} {title} read={reportRows} />
  </div>
</div>
