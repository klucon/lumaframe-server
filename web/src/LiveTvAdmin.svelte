<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Admin → Live TV: a channel list with filters and the detail of the selected channel (name, number,
     visibility, manual guide, sources, reset), provider categories and merge proposals; reset of the whole Live TV. -->
<script>
  import { plural } from './i18n.js'
  import Icon from './Icon.svelte'
  import LiveGroups from './LiveGroups.svelte'
  import LiveSwap from './LiveSwap.svelte'
  import LiveRecordings from './LiveRecordings.svelte'
  import RecordingSettings from './RecordingSettings.svelte'
  import { api, ApiError } from './api.js'
  import { languageChoices } from './liveLanguages.js'

  let { tx, onnotice, onerror } = $props()
  let addons = $state(null)
  // '' = all add-ons (default): categories and loading for all, channels without a filter.
  let addonId = $state('')
  let tab = $state('stations')
  // The selected channel detail and the list filter
  let selectedId = $state(null)
  let filter = $state('all')
  // Program stanic: id → { mode, guideId, now }
  let guides = $state({})
  let guideQuery = $state('')
  let guideResults = $state([])
  let guideSearching = $state(false)
  // Choosing the target channel (merging a channel / moving a source): 'station' or the source id; the search text
  let pickFor = $state(null)
  let pickQuery = $state('')
  let categories = $state([])
  // Channels with sources – across add-ons; proposals to merge channels of different add-ons.
  let channels = $state([])
  let proposals = $state([])
  let open = $state(null)
  let busy = $state(false)
  let search = $state('')
  let onlyEnabled = $state(false)
  // Custom categories: the list, the filter ('' / 'none' / id) and bulk filing of the selected channels.
  let groups = $state([])
  let groupsActive = $state(false)
  let groupFilter = $state('')
  let picked = $state(new Set())
  let bulkGroup = $state('')
  async function loadGroups() {
    try {
      const r = await api.live.groups()
      groups = r.groups
      groupsActive = r.active
      if (!groups.some((g) => String(g.id) === bulkGroup)) bulkGroup = groups.length ? String(groups[0].id) : ''
      if (groupFilter && groupFilter !== 'none' && !groups.some((g) => String(g.id) === groupFilter)) groupFilter = ''
    } catch (e) {
      onerror(message(e))
    }
  }
  async function groupsChanged() {
    await Promise.all([loadGroups(), refreshStations().catch((e) => onerror(message(e)))])
  }
  async function assign(groupId, ids, member, notice) {
    try {
      const r = await api.live.assignGroup(groupId, ids, member)
      if (notice) onnotice(plural(notice, r.count, tx.locale))
      await groupsChanged()
    } catch (e) {
      onerror(message(e))
    }
  }
  async function assignPicked(member) {
    await assign(Number(bulkGroup), [...picked], member, member ? tx.live.groups.added : tx.live.groups.removed)
    picked = new Set()
  }
  function togglePick(id) {
    const next = new Set(picked)
    if (!next.delete(id)) next.add(id)
    picked = next
  }
  const message = (e) => (e instanceof ApiError ? e.message : String(e))
  const fold = (t) => (t ?? '').normalize('NFD').replace(/\p{Diacritic}/gu, '').toLowerCase()

  api.live
    .addons()
    .then((a) => {
      addons = a
    })
    .catch((e) => onerror(message(e)))

  const selected = () => (addonId ? addons.filter((a) => a.id === addonId) : addons)
  async function load() {
    if (!addons?.length) return
    try {
      const lists = await Promise.all(selected().map((a) => api.live.categories(a.id).then((list) => list.map((c) => ({ ...c, addonId: a.id })))))
      ;[channels, proposals] = await Promise.all([api.live.stations(), api.live.proposals()])
      categories = lists.flat()
      await Promise.all([loadGuides(), loadGroups()])
    } catch (e) {
      onerror(message(e))
    }
  }
  $effect(() => {
    addonId
    if (addons) load()
  })

  async function run(fn, notice) {
    busy = true
    try {
      const r = await fn()
      await load()
      if (notice) onnotice(plural(notice, r?.count ?? 0, tx.locale))
    } catch (e) {
      onerror(message(e))
    } finally {
      busy = false
    }
  }
  /** Loading for the selected add-on, for "All" one by one for all (the counts are summed). */
  async function syncAll(what) {
    let count = 0
    for (const a of selected()) count += (await api.live.sync(a.id, what))?.count ?? 0
    return { count }
  }
  const syncCategories = () => run(() => syncAll('categories'), tx.live.categoriesLoaded)
  const syncChannels = () => run(() => syncAll('channels'), tx.live.channelsLoaded)
  const syncGuide = () => run(() => syncAll('guide'), tx.live.guideLoaded)
  async function toggle(c) {
    try {
      await api.live.setCategory(c.addonId, c.id, { enabled: !c.enabled })
      c.enabled = !c.enabled
    } catch (e) {
      onerror(message(e))
    }
  }
  async function renameCategory(c, value) {
    if ((value || null) === (c.customName || null)) return
    try {
      await api.live.setCategory(c.addonId, c.id, { customName: value })
      c.customName = value || null
    } catch (e) {
      onerror(message(e))
    }
  }
  // The channel logo: a source, a custom image (base64), or automatic.
  async function setLogo(station, body) {
    try {
      await api.live.setLogo(station.id, body)
      await refreshStations()
      onnotice(tx.live.logoSaved)
    } catch (e) {
      onerror(message(e))
    }
  }
  function uploadLogo(station, input) {
    const file = input.files?.[0]
    input.value = ''
    if (!file) return
    if (file.size > 512 * 1024) return onerror(tx.live.logoTooBig)
    const reader = new FileReader()
    reader.onload = () => setLogo(station, { image: String(reader.result).split(',')[1] })
    reader.readAsDataURL(file)
  }
  async function refreshStations() {
    ;[channels, proposals] = await Promise.all([api.live.stations(), api.live.proposals()])
    await loadGuides()
  }
  async function loadGuides() {
    try {
      guides = Object.fromEntries((await api.live.stationGuides()).map((g) => [g.id, g]))
    } catch {
      guides = {}
    }
  }
  /** Manual guide: searching channels in the guide sources (ID and name). */
  let guideTimer
  function searchGuide(q) {
    guideQuery = q
    clearTimeout(guideTimer)
    guideTimer = setTimeout(async () => {
      guideSearching = true
      try {
        guideResults = await api.live.guideChannels(guideQuery.trim())
      } catch (e) {
        onerror(message(e))
      } finally {
        guideSearching = false
      }
    }, 250)
  }
  async function setGuide(station, mode, guideId) {
    try {
      await api.live.setGuide(station.id, mode, guideId ?? null)
      await loadGuides()
      onnotice(tx.live.guideSaved)
    } catch (e) {
      onerror(message(e))
    }
  }
  async function resetStation(station) {
    if (!confirm(tx.live.resetStationConfirm.replace('{name}', station.name))) return
    busy = true
    try {
      await api.live.resetStation(station.id)
      await refreshStations()
      selectedId = null
      onnotice(tx.live.resetStationDone)
    } catch (e) {
      onerror(message(e))
    } finally {
      busy = false
    }
  }
  async function resetAll() {
    if (!confirm(tx.live.resetAllConfirm)) return
    busy = true
    try {
      await api.live.resetAll()
      await refreshStations()
      selectedId = null
      onnotice(tx.live.resetAllDone)
    } catch (e) {
      onerror(message(e))
    } finally {
      busy = false
    }
  }
  async function saveChannel(c, change) {
    try {
      await api.live.setStation(c.id, change)
      await refreshStations()
    } catch (e) {
      onerror(message(e))
    }
  }
  async function saveSource(s, change) {
    try {
      await api.live.setChannel(s.id, change)
      await refreshStations()
    } catch (e) {
      onerror(message(e))
    }
  }
  /** Moving a source in the order: the new order is saved for all channel sources. */
  async function moveSource(station, index, step) {
    const order = [...station.sources]
    const [s] = order.splice(index, 1)
    order.splice(index + step, 0, s)
    try {
      for (const [i, src] of order.entries()) await api.live.setChannel(src.id, { priority: i + 1 })
      await refreshStations()
    } catch (e) {
      onerror(message(e))
    }
  }
  /** Moving a source to another channel by name (choice from a menu). */
  async function moveTo(s, name) {
    const target = channels.find((c) => c.name === name)
    if (target) await saveSource(s, { stationId: target.id })
  }
  /** All proposals at once (each into the channel with the most sources). */
  async function mergeAll() {
    busy = true
    try {
      for (const p of proposals) await api.live.decide(p.stations.map((s) => s.id), true)
      onnotice(tx.live.mergedAll.replace('{n}', proposals.length))
      await refreshStations()
    } catch (e) {
      onerror(message(e))
    } finally {
      busy = false
    }
  }
  /**
   * Checking the channel sources on the server: progress "Checking… N of M" – the list refreshes every 10 s
   * until all sources have a fresh result; when it does not make it (server restart, watching), it says so.
   */
  let checking = $state({})
  async function check(c) {
    try {
      const r = await api.live.check(c.id)
      const started = Date.now() - 5000
      const deadline = Date.now() + r.count * 40000 + 20000
      checking = { ...checking, [c.id]: { done: 0, total: r.count } }
      const tick = async () => {
        await refreshStations().catch(() => {})
        const station = channels.find((x) => x.id === c.id)
        const done = station?.sources.filter((s) => s.checkedAt && Date.parse(s.checkedAt) >= started).length ?? 0
        if (station && done < station.sources.length && Date.now() < deadline) {
          checking = { ...checking, [c.id]: { done, total: station.sources.length } }
          setTimeout(tick, 10000)
        } else {
          const { [c.id]: _, ...rest } = checking
          checking = rest
          if (station && done < station.sources.length) onerror(tx.live.checkIncomplete.replace('{n}', done).replace('{total}', station.sources.length))
        }
      }
      setTimeout(tick, 10000)
    } catch (e) {
      onerror(message(e))
    }
  }
  // A check in the server queue (even after a page reload or restart): the list refreshes until it finishes.
  $effect(() => {
    if (!channels.some((c) => c.checking) || Object.keys(checking).length) return
    const t = setTimeout(() => refreshStations().catch(() => {}), 15000)
    return () => clearTimeout(t)
  })
  const when = (iso) => new Date(iso).toLocaleString(tx.locale, { day: 'numeric', month: 'numeric', hour: '2-digit', minute: '2-digit' })
  /** The colour of the verification result (the same badges as for the broadcast check). */
  const VERDICT = { ok: 'ok', unsure: 'stall', wrong: 'dead' }
  const ICON = { ok: '✓', stall: '⚠', dead: '✗' }
  async function decide(p, accept) {
    try {
      await api.live.decide(p.stations.map((s) => s.id), accept)
      await refreshStations()
      if (accept) onnotice(tx.live.merged.replace('{name}', p.stations[0].name))
    } catch (e) {
      onerror(message(e))
    }
  }
  // Paging by 50: there are often hundreds of categories and even thousands of channels.
  const PAGE = 50
  let page = $state(0)
  $effect(() => {
    tab
    search
    onlyEnabled
    addonId
    filter
    groupFilter
    page = 0
  })
  // Alphabetically by the UI language collation (enabled categories first); channels alphabetically, for the selected add-on only those with its source.
  const collator = new Intl.Collator(tx.locale, { sensitivity: 'base', numeric: true })
  // Names starting with a symbol (provider separators "✶⋆✶ PLAY ✶⋆✶") go to the end.
  const symbol = (t) => (/^[\p{L}\p{N}]/u.test(t ?? '') ? 0 : 1)
  const byName = (a, b) => symbol(a) - symbol(b) || collator.compare(a, b)
  const shownCategories = $derived(
    categories
      .filter((c) => (!onlyEnabled || c.enabled) && (!search || fold(c.customName ?? c.name).includes(fold(search))))
      .sort((a, b) => Number(b.enabled) - Number(a.enabled) || byName(a.customName ?? a.name, b.customName ?? b.name)),
  )
  const broken = (c) => c.offAir || c.sources.every((s) => s.hidden || s.missing)
  // Counts by the channels that really exist now (filed channels of disabled sources do not count).
  const shownGroups = $derived(groups.map((g) => ({ ...g, stations: channels.filter((c) => c.groups.includes(g.id)).length })))
  const FILTERS = {
    all: () => true,
    noguide: (c) => !c.hidden && !guides[c.id]?.now,
    broken,
    unverified: (c) => !c.hidden && c.sources.some((s) => !s.verdict),
    wrong: (c) => c.sources.some((s) => s.verdict === 'wrong' || s.verdict === 'unsure'),
    hidden: (c) => c.hidden,
  }
  const filterCounts = $derived(Object.fromEntries(Object.entries(FILTERS).map(([f, test]) => [f, channels.filter(test).length])))
  const shownChannels = $derived(
    channels
      .filter((c) => !addonId || c.sources.some((s) => s.addonId === addonId))
      .filter((c) => !groupFilter || (groupFilter === 'none' ? !c.groups.length : c.groups.includes(Number(groupFilter))))
      .filter(FILTERS[filter])
      .filter((c) => !search || fold(c.name).includes(fold(search)) || c.sources.some((s) => fold(s.name).includes(fold(search))))
      .sort((a, b) => byName(a.name, b.name)),
  )
  /** The selected channels in selection order (those that disappeared meanwhile are skipped). */
  const pickedStations = $derived([...picked].map((id) => channels.find((c) => c.id === id)).filter(Boolean))
  /** The same edit of all selected channels; the selection stays for the next step. */
  async function bulk(change) {
    const list = pickedStations
    busy = true
    try {
      for (const c of list) await change(c)
      onnotice(tx.live.bulk.done.replace('{n}', list.length))
    } catch (e) {
      onerror(message(e))
    } finally {
      await refreshStations().catch(() => {})
      busy = false
    }
  }
  /** "Matches" is given only to sources not verified yet – an earlier result is not overwritten. */
  async function verify(c) {
    for (const s of c.sources) if (!s.verdict) await api.live.setChannel(s.id, { verdict: 'ok' })
  }
  async function mergePicked() {
    const [target, ...rest] = pickedStations
    if (!confirm(tx.live.bulk.mergeConfirm.replace('{names}', rest.map((c) => c.name).join(', ')).replace('{name}', target.name))) return
    busy = true
    try {
      await api.live.decide([target.id, ...rest.map((c) => c.id)], true)
      await refreshStations()
      picked = new Set()
      selectedId = target.id
      onnotice(tx.live.merged.replace('{name}', target.name))
    } catch (e) {
      onerror(message(e))
    } finally {
      busy = false
    }
  }
  const addonName = (id) => addons?.find((a) => a.id === id)?.name ?? id
  const enabledCount = $derived(categories.filter((c) => c.enabled).length)
  const shown = $derived(tab === 'categories' ? shownCategories : shownChannels)
  const station = $derived(channels.find((c) => c.id === selectedId) ?? null)
  $effect(() => {
    void selectedId
    guideQuery = ''
    guideResults = []
    pickFor = null
    pickQuery = ''
  })
  /** Target channels for merging / moving – without the channel being edited. */
  const pickList = $derived(
    station
      ? channels
          .filter((x) => x.id !== station.id && (!pickQuery || fold(x.name).includes(fold(pickQuery)) || x.sources.some((s) => fold(s.name).includes(fold(pickQuery)))))
          .sort((a, b) => byName(a.name, b.name))
          .slice(0, 30)
      : [],
  )
  /** Merges the selected channel into [target] (all sources); one channel stays in the list. */
  async function mergeInto(c, target) {
    try {
      await api.live.decide([target.id, c.id], true)
      await refreshStations()
      selectedId = target.id
      onnotice(tx.live.merged.replace('{name}', target.name))
    } catch (e) {
      onerror(message(e))
    }
  }
  /** Moves a source to the channel [target]; when the channel becomes empty by that, the target is selected. */
  async function moveSourceTo(c, s, target) {
    await saveSource(s, { stationId: target.id })
    pickFor = null
    if (c.sources.length === 1) selectedId = target.id
  }
  const pages = $derived(Math.max(1, Math.ceil(shown.length / PAGE)))
  const current = $derived(Math.min(page, pages - 1))
  const pageItems = $derived(shown.slice(current * PAGE, current * PAGE + PAGE))
  /** Page numbers to display: the first, the last and around the current one; null = skipped (…). */
  const pageNumbers = $derived.by(() => {
    const keep = new Set([0, pages - 1, current - 2, current - 1, current, current + 1, current + 2].filter((n) => n >= 0 && n < pages))
    const list = [...keep].sort((a, b) => a - b)
    return list.flatMap((n, i) => (i && n - list[i - 1] > 1 ? [null, n] : [n]))
  })
  function goPage(n) {
    page = n
    document.querySelector('.la-head')?.scrollIntoView({ block: 'nearest' })
  }
</script>

{#if addons && !addons.length}
  <div class="panel empty-panel"><Icon name="tv" size={28} /><p>{tx.live.noAddon}</p></div>
{:else if addons}
  <p class="muted small mm-intro"><Icon name="tv" size={16} />{tx.live.adminIntro}</p>
  <section class="panel">
    <div class="la-head">
      <div class="tabs" role="tablist">
        <button role="tab" aria-selected={tab === 'stations'} class:active={tab === 'stations'} onclick={() => (tab = 'stations')}>{tx.live.channels} ({channels.length})</button>
        <button role="tab" aria-selected={tab === 'groups'} class:active={tab === 'groups'} onclick={() => (tab = 'groups')}>{tx.live.groups.tab} ({groups.length})</button>
        <button role="tab" aria-selected={tab === 'categories'} class:active={tab === 'categories'} onclick={() => (tab = 'categories')}>{tx.live.providerCategories} ({enabledCount}/{categories.length})</button>
        {#if proposals.length}<button role="tab" aria-selected={tab === 'merge'} class:active={tab === 'merge'} onclick={() => (tab = 'merge')}>{tx.live.mergeTab} ({proposals.length})</button>{/if}
        <button role="tab" aria-selected={tab === 'swap'} class:active={tab === 'swap'} onclick={() => (tab = 'swap')}>{tx.live.swap.tab}</button>
        <button role="tab" aria-selected={tab === 'recording'} class:active={tab === 'recording'} onclick={() => (tab = 'recording')}>{tx.recordings.settings.title}</button>
      </div>
      <div class="la-actions">
        {#if addons.length > 1}
          <select bind:value={addonId} aria-label={tx.live.addon}><option value="">{tx.live.allAddons}</option>{#each addons as a (a.id)}<option value={a.id}>{a.name}</option>{/each}</select>
        {/if}
        <button class="adm-btn ghost" onclick={syncCategories} disabled={busy}><Icon name="scan" size={16} />{tx.live.loadCategories}</button>
        <button class="adm-btn ghost" onclick={syncChannels} disabled={busy || !enabledCount}><Icon name="scan" size={16} />{busy ? tx.live.syncing : tx.live.loadChannels}</button>
        <button class="adm-btn ghost" onclick={syncGuide} disabled={busy || !channels.length}><Icon name="clock" size={16} />{tx.live.loadGuide}</button>
        <button class="adm-btn ghost danger" onclick={resetAll} disabled={busy}>{tx.live.resetAll}</button>
      </div>
    </div>

    {#if tab === 'categories'}
      <div class="live-admin-row">
        <input type="search" placeholder={tx.live.filterCategories} bind:value={search} />
        <label class="check"><input type="checkbox" bind:checked={onlyEnabled} />{tx.live.onlyEnabled}</label>
        <span class="muted small live-admin-count">{tx.live.range.replace('{from}', shown.length ? current * PAGE + 1 : 0).replace('{to}', Math.min(shown.length, current * PAGE + PAGE)).replace('{n}', shown.length)}</span>
      </div>
      {#if !categories.length}
        <p class="muted">{tx.live.noCategories}</p>
      {:else}
        <ul class="live-admin-list">
          {#each pageItems as c (c.addonId + ':' + c.id)}
            <li class:off={!c.enabled}>
              <label class="check"><input type="checkbox" checked={c.enabled} onchange={() => toggle(c)} /></label>
              <input class="live-rename" value={c.customName ?? ''} placeholder={c.name} onchange={(e) => renameCategory(c, e.currentTarget.value.trim())} aria-label={tx.live.rename} />
              <span class="muted small">{#if !addonId && addons.length > 1}{addonName(c.addonId)}{#if c.enabled} · {/if}{/if}{c.enabled ? plural(tx.live.channelCount, c.channels, tx.locale) : ''}</span>
            </li>
          {/each}
        </ul>
      {/if}
    {:else if tab === 'groups'}
      <LiveGroups {tx} groups={shownGroups} active={groupsActive} onchange={groupsChanged} onshow={(id) => ((groupFilter = String(id)), (filter = 'all'), (search = ''), (addonId = ''), (tab = 'stations'))} {onnotice} {onerror} />
    {:else if tab === 'merge'}
      <p class="muted small">{tx.live.proposalsHint}</p>
      <button class="adm-btn primary live-proposals-all" onclick={mergeAll} disabled={busy}>{tx.live.mergeAll.replace('{n}', proposals.length)}</button>
      <ul class="live-admin-list la-merge">
        {#each proposals as p (p.stations.map((s) => s.id).join('-'))}
          <li>
            <span>{#each p.stations as s, i}{i ? ' + ' : ''}<strong>{s.name}</strong> <span class="muted small">({[...new Set(s.sources.map((x) => addonName(x.addonId)))].join(', ')} · {s.sources.length})</span>{/each}</span>
            <span class="live-proposal-actions">
              <button class="adm-btn primary" onclick={() => decide(p, true)}>{tx.live.merge}</button>
              <button class="adm-btn ghost" onclick={() => decide(p, false)}>{tx.live.dismiss}</button>
            </span>
          </li>
        {/each}
      </ul>
    {:else if tab === 'swap'}
      <LiveSwap {tx} onchange={refreshStations} {onnotice} {onerror} />
    {:else if tab === 'recording'}
      <LiveRecordings {tx} {channels} who />
      <h2 class="rec-head">{tx.recordings.settings.heading}</h2>
      <RecordingSettings {tx} {onnotice} {onerror} />
    {:else if !channels.length}
      <p class="muted">{tx.live.noChannels}</p>
    {:else}
      <div class="la-grid">
        <div class="la-list">
          <input type="search" placeholder={tx.live.filter} bind:value={search} />
          <div class="chips la-filters">
            {#each Object.keys(FILTERS) as f (f)}
              <button class="chip" class:active={filter === f} onclick={() => (filter = f)}>{tx.live.filters[f]} <span>{filterCounts[f]}</span></button>
            {/each}
          </div>
          {#if groups.length}
            <select bind:value={groupFilter} aria-label={tx.live.groups.filter}>
              <option value="">{tx.live.groups.all}</option>
              <option value="none">{tx.live.groups.none}</option>
              {#each shownGroups as g (g.id)}<option value={String(g.id)}>{g.name} ({g.stations})</option>{/each}
            </select>
          {/if}
          <div class="la-bulk">
            {#if picked.size}
              <strong>{tx.live.groups.picked.replace('{n}', picked.size)}</strong>
              {#if groups.length}
                <select bind:value={bulkGroup} aria-label={tx.live.groups.target}>{#each groups as g (g.id)}<option value={String(g.id)}>{g.name}</option>{/each}</select>
                <button class="adm-btn primary" onclick={() => assignPicked(true)}>{tx.live.groups.add}</button>
                <button class="adm-btn ghost" onclick={() => assignPicked(false)}>{tx.live.groups.remove}</button>
              {/if}
              <button class="adm-btn ghost" disabled={busy} onclick={() => bulk((c) => api.live.setStation(c.id, { hidden: true }))}>{tx.live.bulk.hide}</button>
              <button class="adm-btn ghost" disabled={busy} onclick={() => bulk((c) => api.live.setStation(c.id, { hidden: false }))}>{tx.live.bulk.show}</button>
              <button class="adm-btn ghost" disabled={busy} title={tx.live.bulk.verifyHint} onclick={() => bulk(verify)}>{tx.live.bulk.verify}</button>
              {#if pickedStations.length > 1}<button class="adm-btn ghost" disabled={busy} onclick={mergePicked}>{tx.live.bulk.merge}</button>{/if}
              <button class="adm-btn ghost" onclick={() => (picked = new Set())}>{tx.live.groups.clear}</button>
            {/if}
            {#if shownChannels.some((c) => !picked.has(c.id))}<button class="adm-btn ghost" onclick={() => (picked = new Set([...picked, ...shownChannels.map((c) => c.id)]))}>{tx.live.groups.pickShown.replace('{n}', shownChannels.length)}</button>{/if}
          </div>
          <ul class="la-stations">
            {#each pageItems as c (c.id)}
              <li class="la-pickable">
                <input type="checkbox" checked={picked.has(c.id)} onchange={() => togglePick(c.id)} aria-label={tx.live.groups.pick.replace('{name}', c.name)} />
                <button class="la-row" class:on={selectedId === c.id} class:off={c.hidden} onclick={() => (selectedId = c.id)}>
                  <span class="live-logo small">{#if c.logo}<img src={c.logo} alt="" loading="lazy" />{/if}</span>
                  <span class="la-num muted">{c.number ?? ''}</span>
                  <span class="la-name"><strong>{c.name}</strong>
                    <span class="small {guides[c.id]?.now ? 'muted' : 'warn-text'}">{#if guides[c.id]?.mode === 'none'}{tx.live.guideNone}{:else if guides[c.id]?.now}▶ {guides[c.id].now}{:else}{tx.live.guideMissing}{/if}{#if guides[c.id]?.mode === 'manual'} · {tx.live.guideManualShort}{/if}</span>
                  </span>
                  <span class="muted small">{tx.live.sourceCount.replace('{n}', c.sources.length)}{#if broken(c)} · <span class="warn-text">✗</span>{/if}</span>
                </button>
              </li>
            {/each}
          </ul>
          {#if pages > 1}
            <nav class="pager" aria-label={tx.live.pages}>
              <button class="adm-btn ghost" onclick={() => goPage(current - 1)} disabled={current === 0} aria-label={tx.live.prevPage}>‹</button>
              {#each pageNumbers as n, i (n ?? 'gap' + i)}
                {#if n === null}<span class="muted">…</span>
                {:else}<button class="adm-btn ghost" class:on={n === current} aria-current={n === current ? 'page' : undefined} onclick={() => goPage(n)}>{n + 1}</button>{/if}
              {/each}
              <button class="adm-btn ghost" onclick={() => goPage(current + 1)} disabled={current === pages - 1} aria-label={tx.live.nextPage}>›</button>
            </nav>
          {/if}
        </div>

        <div class="la-detail">
          {#if !station}
            <p class="muted la-pick">{tx.live.pickStation}</p>
          {:else}
            {@const c = station}
            <div class="la-detail-head">
              <span class="live-logo">{#if c.logo}<img src={c.logo} alt="" />{/if}</span>
              <div>
                <h3>{c.name}</h3>
                <span class="muted small">{[...new Set(c.sources.map((s) => addonName(s.addonId)))].join(', ')}</span>
              </div>
            </div>

            <h4>{tx.live.stationSection}</h4>
            <div class="la-fields">
              <label>{tx.live.rename}<input value={c.name === c.autoName ? '' : c.name} placeholder={c.autoName} onchange={(e) => saveChannel(c, { customName: e.currentTarget.value.trim() })} /></label>
              <label>{tx.live.number}<input type="number" min="0" value={c.number ?? ''} onchange={(e) => saveChannel(c, { customNumber: Number(e.currentTarget.value) || 0 })} /></label>
              <label class="check"><input type="checkbox" checked={!c.hidden} onchange={() => saveChannel(c, { hidden: !c.hidden })} />{tx.live.visible}</label>
            </div>

            <h4>{tx.live.groups.section}</h4>
            {#if groups.length}
              <div class="chips">
                {#each groups as g (g.id)}
                  {@const on = c.groups.includes(g.id)}
                  <button class="chip" class:active={on} aria-pressed={on} onclick={() => assign(g.id, [c.id], !on)}>{g.name}</button>
                {/each}
              </div>
            {:else}<p class="muted small">{tx.live.groups.noneYet}</p>{/if}

            <h4>{tx.live.logoSection}</h4>
            <div class="chips la-logos">
              <button class="chip" class:active={!c.customLogo && c.logoSource == null} onclick={() => setLogo(c, {})}>{tx.live.logoAuto}</button>
              {#each c.sources.filter((s) => s.logo) as s (s.id)}
                <button class="chip la-logo-pick" class:active={!c.customLogo && c.logoSource === s.id} title={s.name + ' · ' + addonName(s.addonId)} onclick={() => setLogo(c, { sourceId: s.id })}>
                  <span class="live-logo small"><img src={s.logo} alt={s.name} loading="lazy" /></span>
                </button>
              {/each}
              {#if c.customLogo}<span class="chip active">{tx.live.logoCustom}</span>{/if}
              <label class="chip">{tx.live.logoUpload}<input type="file" accept="image/png,image/jpeg,image/webp" hidden onchange={(e) => uploadLogo(c, e.currentTarget)} /></label>
            </div>
            <p class="muted small">{tx.live.logoHint}</p>

            <h4>{tx.live.guideSection}</h4>
            {@const g = guides[c.id] ?? { mode: 'auto' }}
            <div class="chips">
              <button class="chip" class:active={g.mode === 'auto'} onclick={() => setGuide(c, 'auto')}>{tx.live.guideAuto}</button>
              <button class="chip" class:active={g.mode === 'manual'} onclick={() => searchGuide(c.name)}>{tx.live.guideManual}</button>
              <button class="chip" class:active={g.mode === 'none'} onclick={() => setGuide(c, 'none')}>{tx.live.guideNone}</button>
            </div>
            <p class="small {g.now ? '' : 'warn-text'}">
              {#if g.mode === 'none'}{tx.live.guideNoneHint}
              {:else if g.now}{tx.live.guideNow.replace('{t}', g.now)}{#if g.mode === 'manual'} · <span class="muted">{g.guideId}</span>{:else if c.sources.find((s) => s.epgId)} · <span class="muted">EPG {c.sources.find((s) => s.epgId).epgId}</span>{/if}
              {:else}{g.mode === 'auto' ? tx.live.guideAutoMissing : tx.live.guideMissing}{/if}
            </p>
            <div class="la-guide-search">
              <input type="search" value={guideQuery} placeholder={tx.live.guideSearch} oninput={(e) => searchGuide(e.currentTarget.value)} />
              {#if guideSearching}<span class="muted small">{tx.live.guideSearching}</span>{/if}
              {#if guideResults.length}
                <ul class="la-guide-results">
                  {#each guideResults as r (r.id + ':' + r.source)}
                    <li>
                      <button class:on={g.mode === 'manual' && g.guideId === r.id} onclick={() => setGuide(c, 'manual', r.id)}>
                        <strong>{r.name}</strong>
                        <span class="muted small">{r.id} · {tx.live.guideSource.replace('{n}', r.source)}</span>
                        <span class="small">{r.now ? '▶ ' + r.now : tx.live.guideEmpty}</span>
                      </button>
                    </li>
                  {/each}
                </ul>
              {:else if guideQuery && !guideSearching}
                <p class="muted small">{tx.live.guideNoResults}</p>
              {/if}
            </div>

            <h4>{tx.live.sourcesSection}</h4>
            <div class="live-sources-head">
              {#if checking[c.id]}<span class="muted small">{tx.live.checkProgress.replace('{n}', checking[c.id].done).replace('{total}', checking[c.id].total)}</span>
              {:else if c.checking}<span class="muted small">{tx.live.checkQueued}</span>
              {:else}<button class="adm-btn ghost" onclick={() => check(c)}>{tx.live.check}</button>{/if}
            </div>
            <ol class="la-sources">
              {#each c.sources as s, i (s.id)}
                <li class:off={s.hidden || s.missing}>
                  <span class="live-source-order">
                    <button class="adm-btn ghost" disabled={i === 0} onclick={() => moveSource(c, i, -1)} aria-label={tx.live.up}>↑</button>
                    <button class="adm-btn ghost" disabled={i === c.sources.length - 1} onclick={() => moveSource(c, i, 1)} aria-label={tx.live.down}>↓</button>
                  </span>
                  <span class="live-source-name"><strong>{s.name}{#if s.checkStatus} <span class="live-check {s.checkStatus}">{ICON[s.checkStatus]} {tx.live.status[s.checkStatus]}</span>{/if}{#if s.verdict} <span class="live-check {VERDICT[s.verdict]}">{tx.live.verdicts[s.verdict]}</span>{/if}</strong>
                    <span class="muted small">{addonName(s.addonId)} · {s.categoryName ?? ''}{#if s.epgId} · EPG {s.epgId}{/if}{#if s.pinned} · {tx.live.pinned}{/if}{#if s.missing} · <span class="warn-text">{tx.live.missing}</span>{/if}</span>
                    {#if s.checkedAt}<span class="muted small">{[s.checkCodec?.toUpperCase(), s.checkWidth && s.checkHeight ? s.checkWidth + '×' + s.checkHeight : null, tx.live.checkedAt.replace('{t}', when(s.checkedAt))].filter(Boolean).join(' · ')}</span>{/if}
                  </span>
                  <span class="la-source-actions">
                    <label class="la-source-lang">{tx.live.audioLanguage}
                      <select value={s.audioLanguage ?? ''} onchange={(e) => saveSource(s, { audioLanguage: e.currentTarget.value })}>
                        <option value="">{tx.live.audioLanguageNone}</option>
                        {#each languageChoices(tx.code, s.audioLanguage) as l (l.code)}<option value={l.code}>{l.name}</option>{/each}
                      </select>
                    </label>
                    <label class="check"><input type="checkbox" checked={!s.hidden} onchange={() => saveSource(s, { hidden: !s.hidden })} />{tx.live.sourceOn}</label>
                    {#if c.sources.length > 1}<button class="adm-btn ghost" onclick={() => saveSource(s, { stationId: 0 })}>{tx.live.separate}</button>{/if}
                    <button class="adm-btn ghost" onclick={() => ((pickFor = s.id), (pickQuery = ''))}>{tx.live.moveTo}</button>
                  </span>
                  <div class="la-review">
                    <label>{tx.live.verdict}
                      <select value={s.verdict ?? ''} onchange={(e) => saveSource(s, { verdict: e.currentTarget.value })}>
                        <option value="">{tx.live.verdictNone}</option>
                        {#each Object.keys(VERDICT) as v (v)}<option value={v}>{tx.live.verdicts[v]}</option>{/each}
                      </select>
                    </label>
                    {#if s.realName || s.verdict === 'wrong' || s.verdict === 'unsure'}
                      <label>{tx.live.realName}<input type="text" maxlength="200" value={s.realName ?? ''} onchange={(e) => saveSource(s, { realName: e.currentTarget.value })} /></label>
                    {/if}
                    <label class="wide">{tx.live.note}<input type="text" maxlength="1000" value={s.note ?? ''} placeholder={tx.live.noteHint} onchange={(e) => saveSource(s, { note: e.currentTarget.value })} /></label>
                    {#if s.reviewedAt}<span class="muted small">{tx.live.reviewedAt.replace('{t}', when(s.reviewedAt))}</span>{/if}
                    {#if s.verdict === 'wrong'}<span class="small warn-text">{tx.live.verdictWrongHint}</span>{/if}
                  </div>
                  {#if pickFor === s.id}<div class="la-pick-wrap">{@render picker((t) => moveSourceTo(c, s, t))}</div>{/if}
                </li>
              {/each}
            </ol>

            <h4>{tx.live.mergeSection}</h4>
            {#if pickFor === 'station'}
              {@render picker((t) => mergeInto(c, t))}
            {:else}
              <button class="adm-btn ghost" onclick={() => ((pickFor = 'station'), (pickQuery = ''))}>{tx.live.mergeWith}</button>
              <span class="muted small">{tx.live.mergeWithHint}</span>
            {/if}

            <div class="la-reset">
              <button class="adm-btn ghost danger" onclick={() => resetStation(c)} disabled={busy}>{tx.live.resetStation}</button>
              <span class="muted small">{tx.live.resetStationHint}</span>
            </div>
          {/if}
        </div>
      </div>
    {/if}
  </section>
{/if}

{#snippet picker(onpick)}
  <div class="la-picker">
    <input type="search" placeholder={tx.live.pickTarget} value={pickQuery} oninput={(e) => (pickQuery = e.currentTarget.value)} />
    <ul>
      {#each pickList as t (t.id)}
        <li>
          <button onclick={() => onpick(t)}>
            <span class="live-logo small">{#if t.logo}<img src={t.logo} alt="" loading="lazy" />{/if}</span>
            <span><strong>{t.name}</strong><span class="muted small"> · {[...new Set(t.sources.map((x) => addonName(x.addonId)))].join(', ')} · {tx.live.sourceCount.replace('{n}', t.sources.length)}</span></span>
          </button>
        </li>
      {:else}
        <li class="muted small">{tx.live.guideNoResults}</li>
      {/each}
    </ul>
    <button class="adm-btn ghost" onclick={() => (pickFor = null)}>{tx.live.cancel}</button>
  </div>
{/snippet}
