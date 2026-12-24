<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- A card with information about a title, channel or programme from the context menu. -->
<script>
  import { api } from './api.js'
  import Icon from './Icon.svelte'
  import { imageSrc } from './vod.js'

  let { tx, target, onclose } = $props()
  let view = $state(null)
  let error = $state('')

  const locale = $derived(tx.locale)
  const hm = (iso) => new Date(iso).toLocaleTimeString(locale, { hour: '2-digit', minute: '2-digit' })
  const day = (iso) => new Date(iso).toLocaleDateString(locale, { weekday: 'long', day: 'numeric', month: 'numeric' })

  async function item(id) {
    const d = await api.item(id)
    const meta = d.metadata
    const names = (keep) => [...new Set(d.people.filter(keep).map((p) => p.name))]
    const episode = d.item.kind === 'episode' && d.item.season != null ? `S${d.item.season}E${d.item.episode}` : ''
    return {
      title: d.item.title,
      sub: [d.seriesTitle, episode].filter(Boolean).join(' · '),
      image: d.item.image ?? d.images.poster ?? d.images.thumb ?? null,
      facts: [d.item.year, meta.runtimeMinutes && tx.browse.minutes.replace('{n}', meta.runtimeMinutes), meta.certification, meta.rating && `★ ${meta.rating.toLocaleString(locale, { maximumFractionDigits: 1 })}`, ...meta.genres.slice(0, 3).map((g) => g.name)],
      text: d.plot,
      source: meta.plotSource === 'wikipedia' ? meta.plotUrl : null,
      rows: [
        [tx.browse.originalTitle, d.originalTitle !== d.item.title ? d.originalTitle : ''],
        [tx.browse.director, names((p) => p.kind === 'director' || p.job === 'Director').slice(0, 3).join(', ')],
        [tx.browse.cast, names((p) => p.kind === 'actor').slice(0, 6).join(', ')],
      ],
      href: `#/item/${id}`,
    }
  }
  async function station(id) {
    const [channels, guide] = await Promise.all([api.live.channels(), api.live.channelGuide(id).catch(() => [])])
    const c = channels.find((x) => x.id === id)
    const coming = guide.filter((p) => Date.parse(p.stop) > Date.now()).slice(0, 5)
    return { title: c?.name ?? target.name, sub: '', logo: c?.logo, facts: [c?.number], text: coming.length ? coming[0].description : tx.live.noGuide, rows: coming.map((p) => [hm(p.start), p.title]), href: `#/live/${id}`, watch: true }
  }
  async function programme() {
    const [channels, guide] = await Promise.all([api.live.channels(), api.live.channelGuide(target.station).catch(() => [])])
    const c = channels.find((x) => x.id === target.station)
    const start = Date.parse(target.start)
    const p = guide.find((x) => Date.parse(x.start) === start) ?? target
    const airing = start <= Date.now() && Date.parse(p.stop) > Date.now()
    return { title: p.title, sub: [c?.name, day(p.start), `${hm(p.start)}–${hm(p.stop)}`].filter(Boolean).join(' · '), logo: c?.logo, facts: [p.subtitle, p.episode, p.category, p.year], text: p.description, rows: [], href: airing ? `#/live/${target.station}` : null, watch: true }
  }
  $effect(() => {
    let active = true
    const load = target.start ? programme() : target.station ? station(target.station) : item(target.item)
    load.then((v) => active && (view = v), (e) => active && (error = e.message))
    return () => (active = false)
  })
  const modal = (node) => {
    node.showModal()
    return { destroy: () => node.close() }
  }
</script>

<!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_noninteractive_element_interactions (from the keyboard Esc or the Close button) -->
<dialog class="info-card" aria-label={view?.title ?? target.name} use:modal onclose={onclose} onclick={(e) => e.target === e.currentTarget && onclose()}>
  <div class="info-card-body">
    <button class="info-card-close" onclick={onclose} aria-label={tx.actions.close} title={tx.actions.close}><Icon name="close" size={20} /></button>
    {#if view}
      {#if view.image}<img class="info-card-art" src={imageSrc(view.image, 320)} alt="" referrerpolicy="no-referrer" onerror={(e) => e.currentTarget.remove()} />
      {:else if view.logo}<img class="info-card-logo" src={view.logo} alt="" onerror={(e) => e.currentTarget.remove()} />{/if}
      <div class="info-card-text">
        {#if view.sub}<p class="muted small">{view.sub}</p>{/if}
        <h2>{view.title}</h2>
        {#if view.facts.some(Boolean)}<p class="info-card-facts">{#each view.facts.filter(Boolean) as f, i (i)}<span>{f}</span>{/each}</p>{/if}
        <p class="info-card-plot">{view.text || tx.actions.noText}</p>
        {#if view.source}<p class="muted small"><a href={view.source} target="_blank" rel="noopener noreferrer">{tx.person.wikipedia} ↗</a> · {tx.person.wikiPlotLicense}</p>{/if}
        {#if view.rows.some(([, v]) => v)}<dl class="facts">{#each view.rows.filter(([, v]) => v) as [label, value], i (i)}<dt>{label}</dt><dd>{value}</dd>{/each}</dl>{/if}
        {#if view.href}<a class="button primary" href={view.href}>{view.watch ? tx.live.watchLive : tx.actions.detail}</a>{/if}
      </div>
    {:else if error}<p class="error" role="alert">{error}</p>
    {:else}<p class="muted" role="status">{tx.actions.loading}</p>{/if}
  </div>
</dialog>
