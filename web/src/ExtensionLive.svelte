<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Live TV blocks on the add-on page: provider categories with loading channels and the guide
     (`live-categories`) and server options for streams (`live-stream`). The add-on itself decides where to place them. -->
<script>
  import { plural } from './i18n.js'
  import Icon from './Icon.svelte'
  import { api, ApiError } from './api.js'

  let { addon, tx, widget, onnotice = () => {}, onerror = () => {}, onupdated = () => {} } = $props()
  const t = $derived(tx.extensions.live)
  const message = (e) => (e instanceof ApiError ? e.message : String(e))
  const fold = (s) => (s ?? '').normalize('NFD').replace(/\p{M}+/gu, '').toLowerCase()

  let categories = $state(null)
  let search = $state('')
  let busy = $state(false)

  async function load() {
    try {
      categories = await api.live.categories(addon.id)
    } catch (e) {
      categories = []
      onerror(message(e))
    }
  }
  $effect(() => {
    if (widget === 'live-categories' && addon.enabled) load()
  })

  const shown = $derived((categories ?? []).filter((c) => !search || fold(c.customName ?? c.name).includes(fold(search))))
  const enabledCount = $derived((categories ?? []).filter((c) => c.enabled).length)

  async function toggle(c) {
    try {
      await api.live.setCategory(addon.id, c.id, { enabled: !c.enabled })
      c.enabled = !c.enabled
    } catch (e) {
      onerror(message(e))
    }
  }
  // Applies to the ones currently shown – without a search to all, with a search only to the found ones
  async function setShown(on) {
    const change = shown.filter((c) => c.enabled !== on)
    busy = true
    try {
      await api.live.setCategories(addon.id, change.map((c) => c.id), on)
      for (const c of change) c.enabled = on
    } catch (e) {
      onerror(message(e))
    } finally {
      busy = false
    }
  }
  async function sync(what, notice) {
    busy = true
    try {
      const r = await api.live.sync(addon.id, what)
      onnotice(plural(notice, r?.count ?? 0, tx.locale))
      await load()
    } catch (e) {
      onerror(message(e))
    } finally {
      busy = false
    }
  }

  const quality = $derived(addon.values['server.live.quality'] ?? 'addon')
  const connections = $derived(addon.values['server.live.maxConnections'] ?? '')
  const recording = $derived(addon.values['server.live.recording'] !== 'false')
  async function setOption(key, value) {
    try {
      onupdated(await api.admin.extensionServerOptions(addon.id, { [key]: value || null }))
      onnotice(tx.admin.saved)
    } catch (e) {
      onerror(message(e))
    }
  }
</script>

{#if widget === 'live-categories'}
  <section class="set-group">
    <h3>{t.categories}</h3>
    <div class="ext-block">
    <p class="muted small ext-page-help">{t.categoriesHelp}</p>
    {#if !addon.enabled}
      <p class="muted">{t.enableFirst}</p>
    {:else}
      <div class="live-admin-row">
        <button class="adm-btn ghost" onclick={() => sync('categories', tx.live.categoriesLoaded)} disabled={busy}><Icon name="scan" size={16} />{tx.live.loadCategories}</button>
        <button class="adm-btn ghost" onclick={() => sync('channels', tx.live.channelsLoaded)} disabled={busy || !enabledCount}><Icon name="scan" size={16} />{busy ? tx.live.syncing : tx.live.loadChannels}</button>
        <button class="adm-btn ghost" onclick={() => sync('guide', tx.live.guideLoaded)} disabled={busy || !enabledCount}><Icon name="clock" size={16} />{tx.live.loadGuide}</button>
      </div>
      {#if categories === null}
        <p class="muted">…</p>
      {:else if !categories.length}
        <p class="muted">{tx.live.noCategories}</p>
      {:else}
        <div class="live-admin-row">
          <input type="search" placeholder={tx.live.filterCategories} bind:value={search} />
          <button class="adm-btn ghost" onclick={() => setShown(true)} disabled={busy || !shown.some((c) => !c.enabled)}>{search ? t.enableFound : t.enableAll}</button>
          <button class="adm-btn ghost" onclick={() => setShown(false)} disabled={busy || !shown.some((c) => c.enabled)}>{search ? t.disableFound : t.disableAll}</button>
          <span class="muted small live-admin-count">{t.enabledCount.replace('{on}', enabledCount).replace('{n}', categories.length)}</span>
        </div>
        <ul class="live-admin-list">
          {#each shown as c (c.id)}
            <li class:off={!c.enabled}>
              <label class="check"><input type="checkbox" checked={c.enabled} onchange={() => toggle(c)} />{c.customName ?? c.name}</label>
              {#if c.enabled}<span class="muted small">{plural(tx.live.channelCount, c.channels, tx.locale)}</span>{/if}
            </li>
          {/each}
        </ul>
      {/if}
      <p class="muted small"><a href="#/admin/live">{t.stationsLink}</a></p>
    {/if}
    </div>
  </section>
{:else if widget === 'live-stream'}
  <section class="set-group">
    <h3>{t.stream}</h3>
    <div class="set-row stack">
      <div class="set-text"><span class="set-label">{t.quality}</span><p>{t.qualityHelp}</p></div>
      <div class="set-control">
        <div class="set-options" role="radiogroup" aria-label={t.quality}>
          <label class="set-option" class:on={quality === 'addon'}><input type="radio" name="live-quality" checked={quality === 'addon'} onchange={() => setOption('server.live.quality', null)} /><span><strong>{t.qualityAddon}</strong><small>{t.qualityAddonHelp}</small></span></label>
          <label class="set-option" class:on={quality === 'highest'}><input type="radio" name="live-quality" checked={quality === 'highest'} onchange={() => setOption('server.live.quality', 'highest')} /><span><strong>{t.qualityHighest}</strong><small>{t.qualityHighestHelp}</small></span></label>
        </div>
      </div>
    </div>
    <div class="set-row">
      <div class="set-text"><label for="live-connections">{t.connections}</label><p>{t.connectionsHelp}</p></div>
      <div class="set-control">
        <input id="live-connections" type="number" min="1" max="20" placeholder={t.connectionsAddon} value={connections} onchange={(e) => setOption('server.live.maxConnections', e.currentTarget.value.trim())} />
      </div>
    </div>
    <div class="set-row">
      <div class="set-text"><label for="live-recording">{tx.recordings.addon}</label><p>{tx.recordings.addonHelp}</p></div>
      <div class="set-control"><input id="live-recording" type="checkbox" checked={recording} onchange={(e) => setOption('server.live.recording', e.currentTarget.checked ? null : 'false')} /></div>
    </div>
  </section>
{/if}
