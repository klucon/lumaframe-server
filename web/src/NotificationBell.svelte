<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Notifications: a bell with the unread count, a list and kind selection. -->
<script>
  import { api, ApiError } from './api.js'
  import Icon from './Icon.svelte'
  import { describe } from './notifications.js'

  let { tx, owner = true, admin = false, onadmin } = $props()
  const t = $derived(tx.notifications)
  const POLL_MS = 2 * 60000
  let open = $state(false)
  let unread = $state(0)
  let items = $state([])
  let settings = $state(null)
  let error = $state('')
  let root = $state(null)
  const shown = $derived(items.map((n) => ({ ...n, ...describe(tx, n) })).filter((n) => n.title))
  const when = (iso) => new Date(iso).toLocaleString(tx.locale, { day: 'numeric', month: 'numeric', hour: '2-digit', minute: '2-digit' })
  const fail = (e) => (error = e instanceof ApiError ? e.message : String(e))

  async function load() {
    try {
      const r = await api.notifications.list()
      items = r.items
      unread = r.unread
      error = ''
    } catch (e) {
      if (open) fail(e)
    }
  }
  async function toggle() {
    open = !open
    settings = null
    if (!open) return
    await load()
    // Opening marks them read; unread ones stay highlighted in the list until closing.
    if (unread && items.length) api.notifications.read(Math.max(...items.map((n) => n.id))).then(() => (unread = 0)).catch(fail)
  }
  async function remove(id) {
    try {
      await (id ? api.notifications.remove(id) : api.notifications.clear())
      items = id ? items.filter((n) => n.id !== id) : []
    } catch (e) {
      fail(e)
    }
  }
  async function showSettings() {
    if (settings) return (settings = null)
    try {
      settings = await api.notifications.settings()
    } catch (e) {
      fail(e)
    }
  }
  async function change(s) {
    const enabled = !s.enabled
    try {
      await api.notifications.set(s.kind, enabled)
      settings = settings.map((x) => (x.kind === s.kind ? { ...x, enabled } : x))
    } catch (e) {
      fail(e)
      settings = [...settings]
    }
  }
  // Where a notification leads (big test 27. 12.): a title, the library of a download (newest first), the add-on page.
  const linkOf = (n) => (n.itemId ? `#/item/${n.itemId}` : n.libraryId ? `#/library/${n.libraryId}?sort=added` : n.extensionId && admin ? `#/admin/extensions/${encodeURIComponent(n.extensionId)}` : null)
  function follow(n) {
    open = false
    // The admin overview only for an administrator main profile; for others only the menu closes.
    if (!linkOf(n) && admin) onadmin?.()
  }
  load()
  $effect(() => {
    const timer = setInterval(() => document.visibilityState === 'visible' && load(), POLL_MS)
    return () => clearInterval(timer)
  })
</script>

<svelte:window onclick={(e) => open && !e.composedPath().includes(root) && (open = false)} onkeydown={(e) => e.key === 'Escape' && (open = false)} />

<div class="bell" bind:this={root}>
  <button class="search-link bell-btn" aria-label={unread ? t.unread.replace('{n}', unread) : t.title} title={t.title} aria-haspopup="dialog" aria-expanded={open} onclick={toggle}>
    <Icon name="bell" size={22} />
    {#if unread}<span class="bell-count" aria-hidden="true">{unread > 99 ? '99+' : unread}</span>{/if}
  </button>
  {#if open}
    <div class="bell-panel" role="dialog" aria-label={t.title}>
      <header>
        <strong>{t.title}</strong>
        {#if owner}<button class="icon-btn" class:active={settings} aria-pressed={!!settings} aria-label={t.choose} title={t.choose} onclick={showSettings}><Icon name="general" size={16} /></button>{/if}
        {#if shown.length && !settings}<button class="icon-btn" aria-label={t.clear} title={t.clear} onclick={() => remove(null)}><Icon name="trash" size={16} /></button>{/if}
      </header>
      {#if error}<p class="error" role="alert">{error}</p>{/if}
      {#if settings}
        <p class="muted small">{t.chooseHint}</p>
        {#each settings.filter((s) => t.kinds[s.kind]) as s (s.kind)}
          <label class="bell-setting"><input type="checkbox" checked={s.enabled} onchange={() => change(s)} /> {t.kinds[s.kind]}</label>
        {/each}
      {:else if !shown.length}
        <p class="muted">{t.empty}</p>
      {:else}
        <ul>
          {#each shown as n (n.id)}
            <li class:unread={!n.read}>
              <a href={linkOf(n) ?? (location.hash || '#/')} onclick={(e) => { if (!linkOf(n)) e.preventDefault(); follow(n) }}>
                <strong>{n.title}</strong>
                {#if n.text}<span>{n.text}</span>{/if}
                <small class="muted">{when(n.at)}</small>
              </a>
              <button class="icon-btn" aria-label={t.remove} title={t.remove} onclick={() => remove(n.id)}><Icon name="close" size={14} /></button>
            </li>
          {/each}
        </ul>
      {/if}
    </div>
  {/if}
</div>
