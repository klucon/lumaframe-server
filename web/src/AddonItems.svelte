<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Add-on download items, e.g. watched channels: a list, the state of the last download and the own settings of each item. -->
<script>
  import { api, ApiError } from './api.js'
  import Icon from './Icon.svelte'
  import FolderPicker from './FolderPicker.svelte'

  let { addon, tx, onnotice = () => {}, onerror = () => {} } = $props()
  const t = $derived(tx.extensions.items)
  const spec = $derived(addon.items)
  const lang = $derived(tx.code ?? 'cs')
  const locale = $derived(lang === 'en' ? 'en-GB' : 'cs-CZ')
  const text = (map) => map?.[lang] ?? map?.en ?? map?.cs ?? ''
  const message = (e) => (e instanceof ApiError ? e.message : String(e))
  const time = (iso) => (iso ? new Date(iso).toLocaleString(locale, { day: 'numeric', month: 'numeric', hour: '2-digit', minute: '2-digit' }) : '')

  let items = $state(null)
  // The edited item: { id | null (new), enabled, values }.
  let editing = $state(null)
  let busy = $state(false)
  // The selected folder by the setting key (FolderPicker works with a list).
  let folders = $state({})

  async function load() {
    try {
      items = await api.admin.addonItems(addon.id)
    } catch (e) {
      onerror(message(e))
    }
  }
  $effect(() => {
    addon.id
    load()
  })

  const defaults = () => Object.fromEntries(spec.settings.filter((s) => s.default != null).map((s) => [s.key, s.default]))
  function begin(id, enabled, values) {
    folders = Object.fromEntries(spec.settings.filter((s) => s.type === 'folder').map((s) => [s.key, values[s.key] ? [values[s.key]] : []]))
    editing = { id, enabled, values }
  }
  const startAdd = () => begin(null, true, defaults())
  const startEdit = (item) => begin(item.id, item.enabled, { ...defaults(), ...item.values })
  const titleOf = (item) => item.values[spec.titleKey] || '—'
  const groups = $derived(spec.groups.length ? spec.groups.map((g) => ({ ...g, settings: spec.settings.filter((s) => s.page === g.id) })) : [{ id: '', label: null, help: null, settings: spec.settings }])

  async function save() {
    busy = true
    try {
      for (const [key, list] of Object.entries(folders)) editing.values[key] = list.at(-1) ?? ''
      const values = Object.fromEntries(spec.settings.map((s) => [s.key, editing.values[s.key] === '' || editing.values[s.key] == null ? null : String(editing.values[s.key])]))
      if (editing.id == null) await api.admin.addAddonItem(addon.id, { enabled: editing.enabled, values })
      else await api.admin.updateAddonItem(editing.id, { enabled: editing.enabled, values })
      editing = null
      onnotice(t.saved)
      await load()
    } catch (e) {
      onerror(message(e))
    } finally {
      busy = false
    }
  }

  async function toggle(item) {
    try {
      await api.admin.updateAddonItem(item.id, { enabled: !item.enabled })
      await load()
    } catch (e) {
      onerror(message(e))
    }
  }

  async function run(item) {
    try {
      await api.admin.runAddonItem(item.id)
      onnotice(t.started.replace('{name}', titleOf(item)))
    } catch (e) {
      onerror(message(e))
    }
  }

  async function remove(item) {
    if (!confirm(t.removeConfirm.replace('{name}', titleOf(item)))) return
    try {
      await api.admin.removeAddonItem(item.id)
      await load()
    } catch (e) {
      onerror(message(e))
    }
  }

  function status(item) {
    if (!item.lastRun) return t.never
    const when = time(item.lastRun)
    if (!item.lastOk) return t.failed.replace('{time}', when) + (item.lastMessage ? ` – ${item.lastMessage}` : '')
    return t.done.replace('{time}', when).replace('{count}', item.lastCount ?? 0)
  }
</script>

<section class="set-group">
  <h3>{text(spec.label)}</h3>
  {#if editing}
    <div class="items-form">
      <label class="check"><input type="checkbox" bind:checked={editing.enabled} />{t.enabled}</label>
      {#each groups as g (g.id)}
        {#if g.label}<h4>{text(g.label)}</h4>{#if text(g.help)}<p class="muted small">{text(g.help)}</p>{/if}{/if}
        {#each g.settings as s (s.key)}
          <div class="set-row" class:stack={s.type === 'folder' || s.type === 'choice'}>
            <div class="set-text">
              <label for="item-{s.key}">{text(s.label) || s.key}{#if s.required}<span class="req" aria-hidden="true"> *</span>{/if}</label>
              {#if text(s.help)}<p>{text(s.help)}</p>{/if}
            </div>
            <div class="set-control">
              {#if s.type === 'boolean'}
                <span class="switch">
                  <input id="item-{s.key}" type="checkbox" role="switch" checked={editing.values[s.key] === 'true'} onchange={(e) => (editing.values[s.key] = String(e.currentTarget.checked))} />
                  <span class="switch-track"><span class="switch-dot"></span></span>
                </span>
              {:else if s.type === 'choice'}
                <select id="item-{s.key}" value={editing.values[s.key] ?? ''} onchange={(e) => (editing.values[s.key] = e.currentTarget.value)}>
                  {#if !s.required && s.default == null}<option value="">—</option>{/if}
                  {#each s.options as o (o.value)}<option value={o.value}>{text(o.label) || o.value}</option>{/each}
                </select>
              {:else if s.type === 'folder'}
                <FolderPicker {tx} load={api.admin.folders} single label={t.chooseFolder} bind:selected={folders[s.key]} onerror={(e) => onerror(message(e))} />
              {:else}
                <input id="item-{s.key}" type={s.type === 'number' ? 'number' : 'text'} value={editing.values[s.key] ?? ''} oninput={(e) => (editing.values[s.key] = e.currentTarget.value)} />
              {/if}
            </div>
          </div>
        {/each}
      {/each}
      <div class="ext-page-actions">
        <button class="adm-btn ghost" onclick={() => (editing = null)}>{t.cancel}</button>
        <button class="adm-btn primary" disabled={busy} onclick={save}><Icon name="check" size={18} />{tx.extensions.save}</button>
      </div>
    </div>
  {:else if items === null}
    <p class="muted">{t.loading}</p>
  {:else}
    {#if items.length}
      <ul class="items-list">
        {#each items as item (item.id)}
          <li class:off={!item.enabled}>
            <span class="switch" title={t.enabled}>
              <input type="checkbox" role="switch" aria-label="{t.enabled}: {titleOf(item)}" checked={item.enabled} onchange={() => toggle(item)} />
              <span class="switch-track"><span class="switch-dot"></span></span>
            </span>
            <div class="items-text">
              <strong>{titleOf(item)}</strong>
              <span class="muted small" class:warn-text={item.lastRun && !item.lastOk}>{status(item)}</span>
            </div>
            <div class="items-actions">
              <button class="adm-btn ghost" disabled={!item.enabled || !addon.enabled} onclick={() => run(item)}><Icon name="download" size={16} />{t.run}</button>
              <button class="adm-btn ghost" onclick={() => startEdit(item)}><Icon name="general" size={16} />{t.edit}</button>
              <button class="adm-btn ghost" onclick={() => remove(item)}><Icon name="trash" size={16} />{t.remove}</button>
            </div>
          </li>
        {/each}
      </ul>
    {:else}
      <p class="muted">{t.empty}</p>
    {/if}
    {#if !addon.enabled}<p class="muted small">{t.addonOff}</p>{/if}
    <div class="ext-page-actions"><button class="adm-btn primary" onclick={startAdd}><Icon name="plus" size={18} />{t.add}</button></div>
  {/if}
</section>
