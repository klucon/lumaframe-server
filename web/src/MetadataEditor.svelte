<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Media manager: manual editing of title metadata, taking priority over the NFO and add-ons; each field can be reverted. -->
<script>
  import Icon from './Icon.svelte'
  import { api, ApiError } from './api.js'

  let { tx, row, start = 'fields', onclose, onsaved, onnotice, onerror } = $props()
  let data = $state(null)
  let form = $state({})
  let initial = $state.raw({})
  let saving = $state(false)
  // Metadata history: a second view of the dialog.
  let tab = $state('fields')
  let changes = $state(null)
  const message = (e) => (e instanceof ApiError ? e.message : String(e))

  // A value from the API (JSON) → a form value and back.
  function toForm(f) {
    const v = f.value == null ? null : JSON.parse(f.value)
    if (f.type === 'genres') return new Set(v ?? [])
    if (f.type === 'list') return (v ?? []).join(', ')
    return v == null ? '' : String(v)
  }
  function toJson(f, v) {
    if (f.type === 'genres') return JSON.stringify([...v])
    if (f.type === 'list') return JSON.stringify(v.split(',').map((s) => s.trim()).filter(Boolean))
    if (f.type === 'int') return JSON.stringify(Number.parseInt(v, 10))
    if (f.type === 'number') return JSON.stringify(Number.parseFloat(String(v).replace(',', '.')))
    return JSON.stringify(v.trim())
  }
  const same = (f, a, b) => (f.type === 'genres' ? a.size === b.size && [...a].every((x) => b.has(x)) : a === b)

  async function load() {
    try {
      data = await api.admin.itemMetadata(row.item.id)
      const next = {}
      for (const f of data.fields) next[f.name] = toForm(f)
      form = next
      initial = Object.fromEntries(data.fields.map((f) => [f.name, toForm(f)]))
    } catch (e) {
      onerror(message(e))
      onclose()
    }
  }
  load()

  const changed = $derived(data ? data.fields.filter((f) => !same(f, form[f.name], initial[f.name]) && !(f.type !== 'genres' && String(form[f.name]).trim() === '')) : [])

  async function save() {
    saving = true
    try {
      await api.admin.updateItemMetadata(row.item.id, Object.fromEntries(changed.map((f) => [f.name, toJson(f, form[f.name])])))
      onnotice(tx.media.metaSaved)
      onsaved()
      await load()
    } catch (e) {
      onerror(message(e))
    } finally {
      saving = false
    }
  }
  async function revert(f) {
    try {
      await api.admin.revertItemMetadata(row.item.id, f.name)
      onnotice(tx.media.metaReverted.replace('{field}', tx.media.fieldNames[f.name] ?? f.name))
      onsaved()
      await load()
    } catch (e) {
      onerror(message(e))
    }
  }
  // Metadata lock: a locked field is not changed by scans or add-ons.
  async function lock(fields, text) {
    try {
      await api.admin.lockItemMetadata(row.item.id, fields)
      onnotice(text)
      onsaved()
      await load()
    } catch (e) {
      onerror(message(e))
    }
  }
  async function unlock(f) {
    try {
      await api.admin.unlockItemMetadata(row.item.id, f.name)
      onnotice(tx.media.unlocked.replace('{field}', tx.media.fieldNames[f.name] ?? f.name))
      onsaved()
      await load()
    } catch (e) {
      onerror(message(e))
    }
  }
  async function loadHistory() {
    try {
      changes = (await api.admin.itemMetadataHistory(row.item.id)).changes
    } catch (e) {
      onerror(message(e))
    }
  }
  function showTab(next) {
    tab = next
    if (next === 'history') loadHistory()
  }
  // From the title menu straight to the history (big test 27. 12.).
  // svelte-ignore state_referenced_locally
  if (start === 'history') showTab('history')
  async function restore(c) {
    try {
      await api.admin.restoreItemMetadata(row.item.id, c.id)
      onnotice(tx.media.historyRestored.replace('{field}', fieldName(c.field)))
      onsaved()
      await Promise.all([load(), loadHistory()])
    } catch (e) {
      onerror(message(e))
    }
  }
  const fieldName = (name) => tx.media.fieldNames[name] ?? name
  function changeSource(s) {
    if (s.startsWith('provider:')) return tx.media.historySources.provider.replace('{id}', s.slice(9))
    return tx.media.historySources[s] ?? s
  }
  // A JSON value as short readable text.
  function shown(json) {
    if (json == null) return tx.media.historyEmptyValue
    const v = JSON.parse(json)
    const text = Array.isArray(v) ? v.join(', ') : String(v)
    return text.length > 140 ? text.slice(0, 140) + '…' : text
  }
  const when = (iso) => new Date(iso).toLocaleString(tx.locale ?? undefined, { dateStyle: 'medium', timeStyle: 'short' })
  function toggleGenre(key) {
    const next = new Set(form.genres)
    if (next.has(key)) next.delete(key)
    else next.add(key)
    form.genres = next
  }
  const sourceLabel = (s) => tx.media.sources[s] ?? s
</script>

<div class="drawer-shade" onclick={onclose} role="presentation"></div>
<div class="ext-modal-wrap">
  <div class="ext-modal meta-modal" role="dialog" aria-modal="true" aria-labelledby="meta-title">
    <header class="ext-modal-head">
      <span class="ext-icon big"><Icon name="edit" size={28} /></span>
      <div class="ext-card-title">
        <h2 id="meta-title">{tx.media.editTitle}</h2>
        <span class="muted small">{row.localTitle}{row.localYear ? ` (${row.localYear})` : ''}</span>
      </div>
      <button class="icon-btn" onclick={onclose} aria-label={tx.health.close}><Icon name="close" size={18} /></button>
    </header>
    <div class="ext-modal-body">
      {#if !data}
        <p class="muted">{tx.browse.loading}</p>
      {:else}
        <div class="tabs meta-tabs" role="tablist">
          <button role="tab" aria-selected={tab === 'fields'} class:active={tab === 'fields'} onclick={() => showTab('fields')}>{tx.media.editTitle}</button>
          <button role="tab" aria-selected={tab === 'history'} class:active={tab === 'history'} onclick={() => showTab('history')}>{tx.media.history}</button>
        </div>
      {/if}
      {#if data && tab === 'history'}
        <p class="muted small">{tx.media.historyHint}</p>
        {#if !changes}
          <p class="muted">{tx.browse.loading}</p>
        {:else if !changes.length}
          <p class="muted">{tx.media.historyEmpty}</p>
        {:else}
          <ul class="meta-history">
            {#each changes as c (c.id)}
              <li>
                <div class="meta-history-head">
                  <strong>{fieldName(c.field)}</strong>
                  <span class="meta-src">{changeSource(c.source)}</span>
                  {#if c.actor}<span class="muted small">{c.actor}</span>{/if}
                  <span class="muted small">{when(c.changedAt)}</span>
                  <span class="spacer"></span>
                  {#if c.restorable}<button class="link-btn small" onclick={() => restore(c)}>{tx.media.historyRestore}</button>{/if}
                </div>
                <div class="meta-history-diff small"><s class="muted">{shown(c.oldValue)}</s> → <span>{shown(c.newValue)}</span></div>
              </li>
            {/each}
          </ul>
        {/if}
      {:else if data}
        <p class="muted small">{tx.media.editHint}</p>
        <div class="meta-grid">
          {#each data.fields as f (f.name)}
            <div class="meta-field" class:wide={f.type === 'longtext' || f.type === 'genres'} class:edited={!same(f, form[f.name], initial[f.name])} class:locked={f.locked}>
              <div class="meta-label">
                <label for="meta-{f.name}">{tx.media.fieldNames[f.name] ?? f.name}</label>
                {#if f.source}<span class="meta-src {f.source}">{sourceLabel(f.source)}</span>{/if}
                {#if f.locked}
                  <span class="meta-lock" title={tx.media.lockedHint}><Icon name="lock" size={14} />{tx.media.locked}</span>
                  <button class="link-btn small" onclick={() => unlock(f)}>{tx.media.unlock}</button>
                {:else}
                  {#if f.overridden}<button class="link-btn small" onclick={() => revert(f)}>{tx.media.revert}</button>{/if}
                  {#if f.value != null}<button class="link-btn small" title={tx.media.lockHint} onclick={() => lock([f.name], tx.media.lockedOne.replace('{field}', tx.media.fieldNames[f.name] ?? f.name))}>{tx.media.lock}</button>{/if}
                {/if}
              </div>
              {#if f.type === 'longtext'}
                <textarea id="meta-{f.name}" rows="5" bind:value={form[f.name]}></textarea>
              {:else if f.type === 'genres'}
                <div class="meta-genres" id="meta-{f.name}">
                  {#each data.genreChoices as g (g.key)}
                    <button type="button" class="chip" class:active={form.genres.has(g.key)} onclick={() => toggleGenre(g.key)}>{g.name}</button>
                  {/each}
                </div>
              {:else}
                <input id="meta-{f.name}" type={f.type === 'date' ? 'date' : 'text'} inputmode={f.type === 'int' || f.type === 'number' ? 'decimal' : undefined} bind:value={form[f.name]} placeholder={f.type === 'list' ? tx.media.listHint : ''} />
              {/if}
            </div>
          {/each}
        </div>
      {/if}
    </div>
    <footer class="ext-modal-foot">
      {#if changed.length}<span class="muted small">{tx.media.changedCount.replace('{n}', changed.length)}</span>{/if}
      <span class="spacer"></span>
      {#if data && data.fields.some((f) => f.value != null && !f.locked)}<button class="adm-btn ghost" title={tx.media.lockHint} onclick={() => lock([], tx.media.lockedAll)}><Icon name="lock" size={18} />{tx.media.lockAll}</button>{/if}
      <button class="adm-btn ghost" onclick={onclose}>{tx.health.close}</button>
      <button class="adm-btn primary" onclick={save} disabled={!changed.length || saving}><Icon name="check" size={18} />{tx.admin.save}</button>
    </footer>
  </div>
</div>
