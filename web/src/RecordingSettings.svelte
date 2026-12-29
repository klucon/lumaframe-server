<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Admin → Live TV → Recording: the folder, padding, free space and who may record. -->
<script>
  import { api, ApiError } from './api.js'
  import FolderPicker from './FolderPicker.svelte'

  let { tx, onnotice, onerror } = $props()
  const t = $derived(tx.recordings.settings)
  let form = $state(null)
  let folder = $state([])
  let users = $state([])
  let busy = $state(false)
  const message = (e) => (e instanceof ApiError ? e.message : String(e))
  const fill = (s) => {
    form = s
    folder = s.folder ? [s.folder] : []
  }
  Promise.all([api.admin.recordings(), api.admin.users()])
    .then(([s, u]) => {
      users = u.filter((x) => x.role !== 'admin')
      fill(s)
    })
    .catch((e) => onerror(message(e)))

  async function save(e) {
    e.preventDefault()
    busy = true
    try {
      fill(await api.admin.setRecordings({ ...form, folder: folder[0] ?? null, library: null }))
      onnotice(tx.admin.saved)
    } catch (err) {
      onerror(message(err))
    } finally {
      busy = false
    }
  }
  const toggle = (id) => (form.users = form.users.includes(id) ? form.users.filter((x) => x !== id) : [...form.users, id])
</script>

{#if form}
  <form class="rec-settings" onsubmit={save}>
    <p class="muted small">{t.intro}</p>
    <FolderPicker {tx} load={api.admin.folders} single label={t.folder} help={t.folderHelp} bind:selected={folder} onerror={(e) => onerror(message(e))} />
    {#if form.library}<p class="muted small">{t.library.replace('{name}', () => form.library)}</p>{/if}
    <div class="rec-numbers">
      <label>{t.before}<input type="number" min="0" max="60" required bind:value={form.beforeMinutes} /></label>
      <label>{t.after}<input type="number" min="0" max="180" required bind:value={form.afterMinutes} /></label>
      <label>{t.minFree}<input type="number" min="1" max="10000" required bind:value={form.minFreeGb} /></label>
      <label>{t.maxAge}<input type="number" min="0" max="3650" required bind:value={form.maxAgeDays} /></label>
      <label>{t.watchedAge}<input type="number" min="0" max="3650" required bind:value={form.watchedAgeDays} /></label>
    </div>
    <p class="muted small">{t.ageHelp}</p>
    {#if users.length}
      <fieldset class="rec-users">
        <legend>{t.users}</legend>
        {#each users as u (u.id)}<label><input type="checkbox" checked={form.users.includes(u.id)} onchange={() => toggle(u.id)} /> {u.displayName || u.username}</label>{/each}
      </fieldset>
    {/if}
    <button class="adm-btn primary" disabled={busy}>{tx.admin.save ?? tx.extensions.save}</button>
  </form>
{/if}
