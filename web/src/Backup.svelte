<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Admin → Advanced → Backup: download, nightly backups into a folder and restore at the next server start. -->
<script>
  import { api } from './api.js'
  import Icon from './Icon.svelte'

  let { tx, onnotice, onerror } = $props()
  const t = $derived(tx.admin.backup)
  let info = $state(null)
  let folder = $state('')
  let keep = $state(7)
  let file = $state(null)
  let busy = $state(false)
  const message = (e) => e.message ?? String(e)
  const when = (iso) => (iso ? new Date(iso).toLocaleString(tx.locale, { dateStyle: 'medium', timeStyle: 'short' }) : '')

  async function load() {
    try {
      info = await api.admin.backup()
      folder = info.folder ?? ''
      keep = info.keep
    } catch (e) {
      onerror(message(e))
    }
  }
  load()

  async function saveSettings() {
    try {
      await api.admin.setBackupSettings(folder.trim() || null, Number(keep))
      onnotice(tx.admin.saved)
      await load()
    } catch (e) {
      onerror(message(e))
    }
  }
  async function restore() {
    if (!file || !confirm(t.restoreConfirm)) return
    busy = true
    try {
      await api.admin.uploadRestore(file)
      onnotice(t.restoreReady)
      file = null
      await load()
    } catch (e) {
      onerror(message(e))
    } finally {
      busy = false
    }
  }
  async function cancel() {
    try {
      await api.admin.cancelRestore()
      onnotice(t.cancelled)
      await load()
    } catch (e) {
      onerror(message(e))
    }
  }
</script>

{#if info === null}
  <p class="muted">{tx.browse.loading}</p>
{:else}
  {#if info.pending}
    <section class="panel backup-pending" role="status">
      <strong><Icon name="info" size={18} /> {t.pendingTitle}</strong>
      <p>{t.pending.replace('{date}', when(info.pending.createdAt)).replace('{version}', info.pending.serverVersion)}</p>
      <button class="adm-btn ghost" onclick={cancel}>{t.cancel}</button>
    </section>
  {/if}
  {#if info.lastRestore}
    <p class={info.lastRestore.ok ? 'ok-text' : 'task-bad'}>
      {info.lastRestore.ok
        ? t.lastOk.replace('{at}', when(info.lastRestore.at)).replace('{date}', when(info.lastRestore.backupCreatedAt))
        : t.lastFailed.replace('{at}', when(info.lastRestore.at)).replace('{error}', info.lastRestore.error ?? '')}
    </p>
  {/if}

  <section class="panel task">
    <header class="task-head"><div><strong>{t.downloadTitle}</strong><p class="muted small">{t.downloadHelp}</p></div></header>
    <p class="small backup-warning"><Icon name="shield" size={16} /> {t.warning}</p>
    <div class="task-edit"><a class="adm-btn primary" href={api.admin.backupDownloadUrl} download><Icon name="download" size={18} />{t.download}</a></div>
  </section>

  <section class="panel task">
    <header class="task-head"><div><strong>{t.scheduledTitle}</strong><p class="muted small">{t.scheduledHelp}</p></div></header>
    <label class="field"><span>{t.folder}</span><input bind:value={folder} placeholder="/backups/lumaframe" /></label>
    <label class="field"><span>{t.keep}</span><input type="number" min="1" max="100" bind:value={keep} /></label>
    <div class="task-edit"><button class="adm-btn primary" onclick={saveSettings}>{tx.admin.save}</button></div>
  </section>

  <section class="panel task">
    <header class="task-head"><div><strong>{t.restoreTitle}</strong><p class="muted small">{t.restoreHelp}</p></div></header>
    <input type="file" accept=".zip,application/zip" onchange={(e) => (file = e.currentTarget.files?.[0] ?? null)} />
    <div class="task-edit"><button class="adm-btn ghost danger" disabled={!file || busy} onclick={restore}><Icon name="disk" size={18} />{busy ? t.uploading : t.restore}</button></div>
  </section>
{/if}
