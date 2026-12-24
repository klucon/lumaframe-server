<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Swapping the live TV provider: channels of the old provider get the new sources and the administrator edits stay.
     Automatic matching is exact only (the same guide ID or name), the administrator assigns the rest manually. -->
<script>
  import { api, ApiError } from './api.js'

  let { tx, onchange, onnotice, onerror } = $props()
  const t = $derived(tx.live.swap)
  const message = (e) => (e instanceof ApiError ? e.message : String(e))
  let addons = $state([])
  let from = $state('')
  let to = $state('')
  let data = $state(null)
  let busy = $state(false)
  let search = $state('')
  // Matched channels to move (old channel id) and manual assignment: old id → new channel id
  let accepted = $state(new Set())
  let manual = $state({})

  async function load() {
    try {
      const r = await api.live.swap(from, to)
      addons = r.addons
      data = from && to && from !== to ? r : null
      accepted = new Set(r.pairs.map((p) => p.old.id))
      manual = {}
    } catch (e) {
      onerror(message(e))
    }
  }
  load()

  const taken = $derived(new Set(Object.values(manual).filter(Boolean).map(Number)))
  const chosen = $derived(data ? [...data.pairs.filter((p) => accepted.has(p.old.id)).map((p) => ({ stationId: p.old.id, sourceStationId: p.new.id })), ...Object.entries(manual).filter(([, v]) => v).map(([k, v]) => ({ stationId: Number(k), sourceStationId: Number(v) }))] : [])
  const match = (s) => !search.trim() || s.name.toLowerCase().includes(search.trim().toLowerCase())
  const label = (s) => (s.number != null ? `${s.number}. ` : '') + s.name

  function toggle(id) {
    const next = new Set(accepted)
    if (next.has(id)) next.delete(id)
    else next.add(id)
    accepted = next
  }
  async function apply() {
    if (!chosen.length) return
    busy = true
    try {
      const r = await api.live.applySwap(from, to, chosen)
      onnotice(t.done.replace('{n}', r.moved))
      await onchange()
      await load()
    } catch (e) {
      onerror(message(e))
    } finally {
      busy = false
    }
  }
</script>

<p class="muted small">{t.help}</p>
<div class="live-admin-row">
  <label>{t.from}<select bind:value={from} onchange={load}><option value="">—</option>{#each addons as a (a.id)}<option value={a.id}>{a.name}</option>{/each}</select></label>
  <label>{t.to}<select bind:value={to} onchange={load}><option value="">—</option>{#each addons.filter((a) => a.id !== from) as a (a.id)}<option value={a.id}>{a.name}</option>{/each}</select></label>
</div>
{#if data}
  <p class="swap-summary">
    {t.summary.replace('{pairs}', data.pairs.length).replace('{unmatched}', data.unmatched.length).replace('{unused}', data.unused.length)}{#if data.done} · {t.already.replace('{n}', data.done)}{/if}
  </p>
  <div class="live-admin-row">
    <input type="search" placeholder={t.search} bind:value={search} />
    <button class="adm-btn primary" onclick={apply} disabled={busy || !chosen.length}>{t.apply.replace('{n}', chosen.length)}</button>
  </div>
  {#if data.pairs.length}
    <h3>{t.paired}</h3>
    <ul class="live-admin-list swap-list">
      {#each data.pairs.filter((p) => match(p.old) || match(p.new)) as p (p.old.id)}
        <li>
          <label class="check"><input type="checkbox" checked={accepted.has(p.old.id)} onchange={() => toggle(p.old.id)} /></label>
          <span><strong>{label(p.old)}</strong>{#if p.old.hidden} <span class="muted small">({t.hidden})</span>{/if} ← {p.new.name}</span>
          <span class="muted small">{p.by === 'epg' ? t.byEpg : t.byName}</span>
        </li>
      {/each}
    </ul>
  {/if}
  {#if data.unmatched.length}
    <h3>{t.unmatched}</h3>
    <p class="muted small">{t.unmatchedHelp}</p>
    <ul class="live-admin-list swap-list">
      {#each data.unmatched.filter(match) as s (s.id)}
        <li>
          <span></span>
          <span><strong>{label(s)}</strong>{#if s.hidden} <span class="muted small">({t.hidden})</span>{/if}<span class="muted small"> · {s.sources.join(', ')}</span></span>
          <select aria-label={t.assign.replace('{name}', s.name)} value={manual[s.id] ?? ''} onchange={(e) => (manual = { ...manual, [s.id]: e.currentTarget.value })}>
            <option value="">{t.none}</option>
            {#each data.unused.filter((u) => !taken.has(u.id) || Number(manual[s.id]) === u.id) as u (u.id)}<option value={u.id}>{u.name}</option>{/each}
          </select>
        </li>
      {/each}
    </ul>
  {/if}
  {#if data.unused.length}
    <h3>{t.unused}</h3>
    <p class="muted small">{t.unusedHelp}</p>
    <p class="small swap-unused">{data.unused.filter(match).map((u) => u.name).join(' · ')}</p>
  {/if}
{/if}

<style>
  .swap-summary { margin: 12px 0; font-weight: 600; }
  .swap-list > li { grid-template-columns: 28px minmax(0, 1fr) minmax(160px, max-content); }
  .swap-unused { line-height: 1.7; }
  h3 { margin: 20px 0 8px; font-size: 16px; }
  label { display: inline-grid; }
</style>
