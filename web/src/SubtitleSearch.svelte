<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Subtitles from add-ons: search for a video file, download next to the video (never overwrites an existing one) and removal of
     subtitles the server downloaded. Administrators only. -->
<script>
  import { plural } from './i18n.js'
  import Icon from './Icon.svelte'
  import { api, ApiError } from './api.js'

  let { tx, file, onclose, onchanged = () => {} } = $props()
  const t = $derived(tx.subs)
  let languages = $state('')
  let result = $state(null)
  let loading = $state(false)
  let busy = $state(null)
  let error = $state('')
  let notice = $state('')
  const message = (e) => (e instanceof ApiError ? e.message : String(e))

  async function search() {
    loading = true
    error = ''
    try {
      result = await api.admin.subtitles(file.id, languages.trim() || undefined)
    } catch (e) {
      error = message(e)
    } finally {
      loading = false
    }
  }

  async function download(h) {
    busy = h.provider + h.id
    error = ''
    try {
      const d = await api.admin.downloadSubtitles(file.id, { provider: h.provider, id: h.id, language: h.language, forced: h.forced, sdh: h.sdh })
      notice = t.saved.replace('{name}', d.name)
      result = { ...result, downloaded: [...result.downloaded, d] }
      onchanged()
    } catch (e) {
      error = message(e)
    } finally {
      busy = null
    }
  }

  async function remove(d) {
    busy = 'd' + d.id
    error = ''
    try {
      await api.admin.removeSubtitles(d.id)
      result = { ...result, downloaded: result.downloaded.filter((x) => x.id !== d.id) }
      notice = t.removed.replace('{name}', d.name)
      onchanged()
    } catch (e) {
      error = message(e)
    } finally {
      busy = null
    }
  }

  search()
</script>

<div class="drawer-shade" onclick={onclose} role="presentation"></div>
<div class="ext-modal-wrap">
  <div class="ext-modal" role="dialog" aria-modal="true" aria-labelledby="subs-title">
    <header class="ext-modal-head">
      <span class="ext-icon big"><Icon name="subtitles" size={28} /></span>
      <div class="ext-card-title">
        <h2 id="subs-title">{t.title}</h2>
        <span class="muted small">{file.name}</span>
      </div>
      <button class="icon-btn" onclick={onclose} aria-label={tx.health.close}><Icon name="close" size={18} /></button>
    </header>
    <div class="ext-modal-body">
      <form class="mm-form" onsubmit={(e) => { e.preventDefault(); search() }}>
        <label class="field mm-q"><span>{t.languages}</span><input bind:value={languages} placeholder={t.languagesHint} /></label>
        <button class="adm-btn primary" disabled={loading}><Icon name="search" size={16} />{loading ? t.searching : t.search}</button>
      </form>
      {#if error}<p class="error banner" role="alert">{error}</p>{/if}
      {#if notice}<p class="notice banner" role="status">{notice}</p>{/if}
      {#if result}
        {#each Object.entries(result.errors) as [provider, msg]}<p class="error banner">{provider}: {msg}</p>{/each}
        {#if result.downloaded.length}
          <h3 class="subs-h">{t.downloaded}</h3>
          <ul class="subs-list">
            {#each result.downloaded as d (d.id)}
              <li>
                <span><code class="small">{d.name}</code></span>
                <button class="adm-btn ghost" onclick={() => remove(d)} disabled={busy !== null}><Icon name="trash" size={16} />{t.remove}</button>
              </li>
            {/each}
          </ul>
        {/if}
        <h3 class="subs-h">{t.found}</h3>
        <ul class="subs-list">
          {#each result.hits as h (h.provider + h.id)}
            <li>
              <span class="subs-lang">{h.language.toUpperCase()}</span>
              <span class="subs-name">
                <span>{h.name}</span>
                <span class="muted small">
                  {plural(t.downloads, h.downloads, tx.locale)}
                  {#if h.hashMatch} · <strong class="subs-match">{t.hashMatch}</strong>{/if}
                  {#if h.forced} · {t.forced}{/if}
                  {#if h.sdh} · {t.sdh}{/if}
                </span>
              </span>
              <button class="adm-btn" onclick={() => download(h)} disabled={busy !== null}><Icon name="download" size={16} />{busy === h.provider + h.id ? t.downloading : t.download}</button>
            </li>
          {:else}
            <li class="muted">{loading ? t.searching : t.none}</li>
          {/each}
        </ul>
        <p class="muted small">{t.help}</p>
      {/if}
    </div>
  </div>
</div>
