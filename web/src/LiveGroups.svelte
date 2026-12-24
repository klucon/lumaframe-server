<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Custom live TV categories: creation, name, order, deletion and enabling in apps. Channels are filed in the channel list. -->
<script>
  import { plural } from './i18n.js'
  import { api, ApiError } from './api.js'

  let { tx, groups, active, onchange, onshow, onnotice, onerror } = $props()
  const t = $derived(tx.live.groups)
  const message = (e) => (e instanceof ApiError ? e.message : String(e))
  let name = $state('')
  let busy = $state(false)

  async function run(fn, notice) {
    busy = true
    try {
      await fn()
      if (notice) onnotice(notice)
    } catch (e) {
      onerror(message(e))
    } finally {
      await onchange()
      busy = false
    }
  }
  function create(e) {
    e.preventDefault()
    const value = name.trim()
    if (!value) return
    run(async () => {
      await api.live.createGroup(value)
      name = ''
    })
  }
  function rename(g, input) {
    const value = input.value.trim()
    if (!value || value === g.name) return (input.value = g.name)
    run(() => api.live.renameGroup(g.id, value))
  }
  function move(index, step) {
    const order = groups.map((g) => g.id)
    const [id] = order.splice(index, 1)
    order.splice(index + step, 0, id)
    run(() => api.live.setGroups({ order }))
  }
  function remove(g) {
    if (!g.stations || confirm(t.deleteConfirm.replace('{name}', g.name).replace('{n}', g.stations))) run(() => api.live.deleteGroup(g.id))
  }
  const assigned = $derived(groups.some((g) => g.stations))
</script>

<p class="muted small">{t.help}</p>
<label class="check lg-active">
  <input type="checkbox" checked={active} disabled={busy || (!active && !assigned)} onchange={(e) => run(() => api.live.setGroups({ active: e.currentTarget.checked }), e.currentTarget.checked ? t.activeOn : t.activeOff)} />
  <span><strong>{t.active}</strong><span class="muted small">{active ? t.activeHelpOn : assigned ? t.activeHelpOff : t.activeEmpty}</span></span>
</label>
<form class="live-admin-row" onsubmit={create}>
  <input placeholder={t.newName} bind:value={name} maxlength="100" aria-label={t.newName} />
  <button class="adm-btn primary" disabled={busy || !name.trim()}>{t.create}</button>
</form>
{#if groups.length}
  <ol class="lg-list">
    {#each groups as g, i (g.id)}
      <li>
        <span class="live-source-order">
          <button class="adm-btn ghost" disabled={busy || i === 0} onclick={() => move(i, -1)} aria-label={tx.live.up}>↑</button>
          <button class="adm-btn ghost" disabled={busy || i === groups.length - 1} onclick={() => move(i, 1)} aria-label={tx.live.down}>↓</button>
        </span>
        <input class="live-rename" value={g.name} maxlength="100" aria-label={t.name} onchange={(e) => rename(g, e.currentTarget)} />
        <button class="adm-btn ghost" onclick={() => onshow(g.id)}>{plural(tx.live.channelCount, g.stations, tx.locale)}</button>
        <button class="adm-btn ghost danger" disabled={busy} onclick={() => remove(g)}>{t.delete}</button>
      </li>
    {/each}
  </ol>
{:else}
  <p class="muted">{t.empty}</p>
{/if}
