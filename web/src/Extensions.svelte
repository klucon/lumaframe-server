<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Admin → Add-ons: a grid of cards with full data; a card opens the add-on's own page
     (#/admin/extensions/<id>/<part>) with a side menu Settings, Video-on-demand categories, Overview, Changes and Log.
     After installation add-ons are disabled and send nothing. -->
<script>
  import { api, ApiError } from './api.js'
  import { eventText, plural } from './i18n.js'
  import Icon from './Icon.svelte'
  import { guardLeave } from './leaveGuard.js'
  import VodCategories from './VodCategories.svelte'
  import ExtensionLive from './ExtensionLive.svelte'
  import AddonItems from './AddonItems.svelte'

  let { tx, libraries = [], onnotice = () => {}, onerror = () => {} } = $props()
  let list = $state(null)
  let openId = $state(null)
  let tab = $state('overview')
  let draft = $state({})
  // Fields that were typed into: their toggles wait, so a half-typed address is not saved.
  let manual = $state({})
  let scope = $state({ all: true, ids: [] })
  let events = $state([])
  let testing = $state(false)
  let testResult = $state(null)
  // Page tabs: installed add-ons, the catalog from sources, source management
  let view = $state('installed')
  let catalog = $state(null)
  let sources = $state(null)
  let newSource = $state('')
  let busySource = $state(null)
  // A catalog add-on has its own page: #/admin/extensions/catalog/<source>/<id>/<part>
  let entryKey = $state(null)
  let entryTab = $state('overview')
  const entry = $derived(entryKey && catalog ? (catalog.find((e) => String(e.sourceId) === entryKey.source && e.id === entryKey.id) ?? null) : null)
  const ENTRY_PARTS = ['overview', 'permissions', 'changelog']
  const showEntry = (ext, which = '') => (location.hash = `#/admin/extensions/catalog/${ext.sourceId}/${ext.id}` + (which ? `/${which}` : ''))

  const open = $derived(list?.find((e) => e.id === openId) ?? null)
  let onlyErrors = $state(false)
  const shownEvents = $derived(onlyErrors ? events.filter((ev) => ev.level === 'error') : events)
  const ICONS = new Set(['dashboard', 'general', 'users', 'libraries', 'transcoding', 'devices', 'activity', 'account', 'scan', 'health', 'key', 'tv', 'phone', 'globe', 'film', 'episodes', 'play', 'disk', 'cpu', 'check', 'download', 'shield', 'lock', 'folder', 'clock', 'bell', 'search', 'music', 'image', 'book', 'mic', 'video', 'info', 'plug', 'heart'])
  // Add-on pages: the add-on defines them in its manifest; for add-ons without them they are derived from settings and points.
  // The admin always adds Updates, Log and About.
  function pagesOf(ext) {
    const own = ext.pages?.length
      ? ext.pages.map((p) => ({ id: p.id, label: text(p.label), icon: ICONS.has(p.icon) ? p.icon : 'general', help: text(p.help), widgets: p.widgets, settings: ext.settings.filter((s) => s.page === p.id) }))
      : derivedPages(ext)
    const t = tx.extensions.pages
    return [...own, { id: 'updates', label: t.updates, icon: 'download', widgets: [], settings: [] }, { id: 'log', label: tx.extensions.log, icon: 'activity', widgets: [], settings: [] }, { id: 'about', label: t.about, icon: 'info', widgets: [], settings: [] }]
  }
  function derivedPages(ext) {
    const t = tx.extensions.pages
    const section = (s) => (SECTIONS.includes(s.section) ? s.section : 'general')
    const out = []
    const connection = ext.settings.filter((s) => section(s) === 'connection')
    if (connection.length) out.push({ id: 'connection', label: t.connection, icon: 'key', widgets: [], settings: connection })
    for (const sec of ['features', 'rules', 'general']) {
      const items = ext.settings.filter((s) => section(s) === sec)
      if (items.length) out.push({ id: sec, label: tx.extensions.sections[sec], icon: sec === 'rules' ? 'shield' : 'general', widgets: [], settings: items })
    }
    if (usesLibraries(ext)) {
      const host = out.find((p) => p.id === 'features') ?? out.find((p) => p.id === 'general')
      if (host) host.widgets = ['libraries']
      else out.push({ id: 'libraries', label: tx.extensions.sections.libraries, icon: 'libraries', widgets: ['libraries'], settings: [] })
    }
    if (ext.points.includes('video-on-demand')) out.push({ id: 'vod', label: tx.extensions.vodCategories.tab, icon: 'film', widgets: ['vod-categories'], settings: [] })
    if (ext.points.includes('live-tv')) out.push({ id: 'live', label: t.live, icon: 'tv', widgets: ['live-categories', 'live-stream'], settings: [] })
    if (ext.items) out.push({ id: 'items', label: text(ext.items.label), icon: 'download', widgets: ['items'], settings: [] })
    return out
  }
  const pages = $derived(open ? pagesOf(open) : [])
  const part = $derived(pages.find((p) => p.id === tab) ?? pages.find((p) => p.id === LEGACY[tab]) ?? pages[0] ?? null)
  const replaceExt = (updated) => (list = list.map((e) => (e.id === updated.id ? updated : e)))
  async function setServerOption(ext, key, value) {
    try {
      replaceExt(await api.admin.extensionServerOptions(ext.id, { [key]: value }))
      onnotice(tx.admin.saved)
      if (openId === ext.id) loadEvents()
    } catch (e) {
      onerror(message(e))
    }
  }
  const message = (e) => (e instanceof ApiError ? e.message : String(e))
  const lang = $derived(tx.code ?? 'cs')
  const locale = $derived(lang === 'en' ? 'en-GB' : 'cs-CZ')
  const text = (map) => map?.[lang] ?? map?.en ?? map?.cs ?? ''
  // Settings sections in display order; the add-on itself carries the label (manifest), the web only as a fallback.
  const SECTIONS = ['connection', 'features', 'rules', 'general']
  const settingLabel = (ext, s) => text(s.label) || (tx.extensions.settings[ext.id]?.[s.key] ?? tx.extensions.settings.common?.[s.key] ?? s.key)
  const value = (ext, s) => draft[s.key] ?? ext.values[s.key] ?? s.default ?? ''
  const time = (iso) => (iso ? new Date(iso).toLocaleString(locale, { day: 'numeric', month: 'numeric', year: 'numeric', hour: '2-digit', minute: '2-digit' }) : '')
  const date = (iso) => new Date(iso).toLocaleDateString(locale, { day: 'numeric', month: 'long', year: 'numeric' })
  const usesLibraries = (ext) => !['video-on-demand', 'live-tv', 'downloads'].some((p) => ext.points.includes(p)) && !ext.extends?.length
  // An enrichment add-on: the names of the base add-ons and whether any of them is enabled.
  const baseNames = (ext) => (ext.extends ?? []).map((id) => list.find((e) => e.id === id)?.name ?? id).join(', ')
  const baseOff = (ext) => ext.extends?.length && !ext.extends.some((id) => list.find((e) => e.id === id)?.enabled)
  // The server address from the settings: the add-on gets network access to it (host:port), the administrator confirms it by saving.
  function endpoint(text) {
    try {
      const u = new URL(String(text ?? '').trim())
      if (!['http:', 'https:'].includes(u.protocol) || !u.hostname || u.username) return null
      return u.hostname + ':' + (u.port || (u.protocol === 'https:' ? '443' : '80'))
    } catch {
      return null
    }
  }
  // A file on the server instead of an address: an absolute path as the server sees it (e.g. /media/…/playlist.m3u).
  const isFile = (line) => /^\/[^\0]+\.(m3u8?|xml|gz)$/i.test(line) && !line.split('/').includes('..')
  // Several addresses on lines (type urls): servers of all lines with an address, null when any line is invalid.
  function endpoints(text) {
    const lines = String(text ?? '').split('\n').map((l) => l.trim()).filter((l) => l && !isOff(l))
    if (!lines.length || !lines.every((l) => isFile(l) || endpoint(l))) return null
    const all = lines.filter((l) => !isFile(l)).map(endpoint)
    return all.length ? [...new Set(all)].join(', ') : null
  }
  // Lines of a urls setting: each line = an address or a file; an empty line waits to be filled in.
  const MAX_ROWS = 10
  const rows = (ext, s) => {
    const v = String(value(ext, s))
    return v === '' ? [''] : v.split('\n')
  }
  // A disabled line has the prefix "#off ": it stays saved, the add-on does not get it.
  const OFF = '#off '
  const isOff = (row) => row.startsWith(OFF)
  const rowText = (row) => (isOff(row) ? row.slice(OFF.length) : row)
  const allOff = (list) => list.some((r) => rowText(r).trim()) && !list.some((r) => r.trim() && !isOff(r))
  function toggleRow(ext, s, i) {
    const next = rows(ext, s).map((r, n) => (n !== i ? r : isOff(r) ? rowText(r) : OFF + r))
    const text = next.join('\n')
    // Disabling the last source cannot be saved: it waits in the bar until another one is enabled.
    if (manual[s.key] || (s.required && allOff(next))) draft[s.key] = text
    else saveSwitch(ext, s, text)
  }
  const setRows = (s, list) => setDraft(s.key, list.join('\n'))
  const setRow = (ext, s, i, text) => setRows(s, rows(ext, s).map((r, n) => (n !== i ? r : (isOff(r) && text.trim() ? OFF : '') + text.replace(/[\r\n]/g, ''))))
  const addRow = (ext, s) => setRows(s, [...rows(ext, s), ''])
  const removeRow = (ext, s, i) => setRows(s, rows(ext, s).filter((_, n) => n !== i))
  const isUrl = (s) => s.type === 'url' || s.type === 'urls'
  const endpointOf = (s, v) => (s.type === 'urls' ? endpoints(v) : endpoint(v))
  const usable = (ext) => libraries.filter((l) => !ext.libraryTypes.length || ext.libraryTypes.includes(l.type))
  const typesLabel = (ext) => (ext.libraryTypes.length ? ext.libraryTypes.map((t) => tx.types[t] ?? t).join(', ') : tx.extensions.allTypes)
  const scopeLabel = (ext) =>
    ext.libraryIds === null ? tx.extensions.allLibraries : libraries.filter((l) => ext.libraryIds.includes(l.id)).map((l) => l.name).join(', ') || '–'

  async function load() {
    try {
      list = await api.admin.extensions()
    } catch (e) {
      onerror(message(e))
      list = []
    }
  }
  load()

  // Add-on updates from the catalog; without the add-on runner the API is unavailable and the panel is not shown.
  let updates = $state(null)
  let checking = $state(false)
  async function loadUpdates() {
    try {
      updates = await api.admin.extensionUpdates()
    } catch {
      updates = null
    }
  }
  loadUpdates()
  async function checkUpdates() {
    checking = true
    try {
      updates = await api.admin.checkExtensionUpdates()
      if (updates.updated.length) {
        onnotice(tx.extensions.updates.updatedNotice.replace('{n}', updates.updated.length))
        await load()
      } else {
        onnotice(updates.updates.length ? tx.extensions.updates.foundNotice.replace('{n}', updates.updates.length) : tx.extensions.updates.noneNotice)
      }
    } catch (e) {
      onerror(message(e))
    } finally {
      checking = false
    }
  }
  async function setAutoUpdate(on) {
    try {
      updates = await api.admin.setExtensionAutoUpdate(on)
    } catch (e) {
      onerror(message(e))
    }
  }
  async function applyUpdate(u) {
    const question = (u.needsConsent ? tx.extensions.updates.consentConfirm : tx.extensions.updates.confirm)
      .replace('{name}', u.name).replace('{version}', u.available)
    if (!confirm(question)) return
    busySource = u.id
    try {
      await api.admin.installExtension(u.sourceId, u.id, u.consent)
      onnotice(tx.extensions.updates.done.replace('{name}', u.name).replace('{version}', u.available))
      await Promise.all([load(), loadUpdates()])
    } catch (e) {
      onerror(message(e))
    } finally {
      busySource = null
    }
  }
  const updateOf = (ext) => updates?.updates.find((u) => u.id === ext.id)

  async function loadCatalog() {
    try {
      ;[catalog, sources] = await Promise.all([api.admin.extensionCatalog(), api.admin.extensionSources()])
    } catch (e) {
      onerror(message(e))
      catalog = catalog ?? []
      sources = sources ?? []
    }
  }
  function switchView(v) {
    view = v
    if (v !== 'installed' && catalog === null) loadCatalog()
  }

  async function addSource(e) {
    e.preventDefault()
    busySource = 'new'
    try {
      await api.admin.addExtensionSource(newSource)
      newSource = ''
      onnotice(tx.extensions.sourceAdded)
      await loadCatalog()
    } catch (err) {
      onerror(message(err))
    } finally {
      busySource = null
    }
  }
  async function refreshSource(s) {
    busySource = s.id
    try {
      const r = await api.admin.refreshExtensionSource(s.id)
      if (r.error) onerror(`${tx.extensions.sourceError}: ${r.error}`)
      else onnotice(tx.extensions.sourceRefreshed)
      await loadCatalog()
    } catch (err) {
      onerror(message(err))
    } finally {
      busySource = null
    }
  }
  async function removeSource(s) {
    if (!confirm(tx.extensions.removeSourceConfirm.replace('{name}', s.name ?? s.url))) return
    try {
      await api.admin.removeExtensionSource(s.id)
      onnotice(tx.extensions.sourceRemoved)
      await loadCatalog()
    } catch (err) {
      onerror(message(err))
    }
  }

  // The add-on page has its own address: F5, Back in the browser and a link open the same part.
  const ROUTE = /^#\/admin\/extensions\/(?!catalog\/)([a-z0-9][a-z0-9-]*)(?:\/([a-zA-Z0-9-]+))?/
  const CATALOG_ROUTE = /^#\/admin\/extensions\/catalog\/(\d+)\/([a-z0-9][a-z0-9-]*)(?:\/([a-z]+))?/
  // Old part addresses lead to the corresponding page.
  const LEGACY = { overview: 'about', changelog: 'updates', vodCategories: 'vod' }
  const show = (ext, which = '') => (location.hash = `#/admin/extensions/${ext.id}` + (which ? `/${which}` : ''))
  const close = () => (location.hash = '#/admin/extensions')
  function routeChanged() {
    const c = location.hash.match(CATALOG_ROUTE)
    entryKey = c ? { source: c[1], id: c[2] } : null
    entryTab = ENTRY_PARTS.includes(c?.[3]) ? c[3] : 'overview'
    if (c) {
      switchView('catalog')
      window.scrollTo(0, 0)
    }
    const m = location.hash.match(ROUTE)
    const id = m?.[1] ?? null
    tab = m?.[2] ?? ''
    if (id === openId) return
    openId = id
    draft = {}
    manual = {}
    testResult = null
    events = []
    scopeFor = null
    if (id) {
      loadEvents()
      window.scrollTo(0, 0)
    }
  }
  // The library scope is taken over once after the page opens (even if the add-on list arrives after the address).
  let scopeFor = null
  $effect(() => {
    const ext = open
    if (ext && scopeFor !== ext.id) {
      scopeFor = ext.id
      scope = { all: ext.libraryIds === null, ids: ext.libraryIds ?? usable(ext).map((l) => l.id) }
    }
  })
  routeChanged()

  async function loadEvents() {
    try {
      events = await api.admin.extensionEvents(openId, 50)
    } catch {
      events = []
    }
  }

  // Deleting the log of the open add-on only; other add-ons stay.
  async function clearEvents() {
    if (!confirm(tx.extensions.pages.clearLogConfirm.replace('{name}', open?.name ?? openId))) return
    try {
      await api.admin.clearExtensionEvents(openId)
      events = []
      await load()
      onnotice?.(tx.extensions.pages.logCleared)
    } catch (e) {
      onerror?.(e.message ?? String(e))
    }
  }

  async function patch(ext, body, done) {
    try {
      const updated = await api.admin.updateExtension(ext.id, body)
      list = list.map((e) => (e.id === updated.id ? updated : e))
      onnotice(done)
      if (openId === ext.id) loadEvents()
      return true
    } catch (e) {
      onerror(message(e))
      return false
    }
  }

  const toggle = (ext) => patch(ext, { enabled: !ext.enabled }, ext.enabled ? tx.extensions.disabledNotice : tx.extensions.enabledNotice)

  // Unsaved changes of typed fields and library selection; toggles and options save themselves.
  let leaving = $state(null)
  let queue = Promise.resolve()
  const setDraft = (key, text) => {
    manual[key] = true
    draft[key] = text
  }
  const plain = (text) => String(text ?? '').split('\n').filter((r) => r.trim()).join('\n')
  const changedKeys = $derived(
    !open ? [] : Object.keys(draft).filter((key) => {
      const s = open.settings.find((x) => x.key === key)
      if (!s) return false
      if (s.type === 'secret') return draft[key] === null || draft[key] !== ''
      return plain(draft[key]) !== plain(open.values[key] ?? s.default)
    }),
  )
  const scopeChanged = $derived.by(() => {
    if (!open || !usesLibraries(open)) return false
    if (scope.all || open.libraryIds === null) return scope.all !== (open.libraryIds === null)
    return [...scope.ids].sort().join() !== [...open.libraryIds].sort().join()
  })
  const dirty = $derived(changedKeys.length > 0 || scopeChanged)
  function discard() {
    draft = {}
    manual = {}
    if (open) scope = { all: open.libraryIds === null, ids: open.libraryIds ?? usable(open).map((l) => l.id) }
  }

  /** A toggle or option: saved right away and separately; saves run one after another. */
  function saveSwitch(ext, s, text) {
    draft[s.key] = text
    queue = queue.then(async () => {
      const ok = await patch(ext, { settings: { [s.key]: text } }, tx.admin.saved)
      if (draft[s.key] === text) delete draft[s.key]
      if (!ok || !list.find((e) => e.id === ext.id)?.enabled) return
      if (ext.points.includes('live-tv') && s.type === 'urls') await reloadChannels(ext)
    })
  }

  // Leaving an add-on with an unsaved change: the address stays and a dialog decides. Tabs of the same add-on do not count.
  $effect(() =>
    guardLeave((target) => {
      if (!dirty || target.match(ROUTE)?.[1] === openId) return false
      leaving = target || '#/'
      return true
    }),
  )
  async function leave(withSave) {
    const target = leaving
    if (withSave && !(await save(open))) {
      leaving = null
      return
    }
    discard()
    leaving = null
    location.hash = target
  }
  const unload = (e) => {
    if (dirty) e.preventDefault()
  }
  const focusIn = (node) => node.focus()

  async function save(ext) {
    await queue
    const keys = changedKeys
    const body = { settings: Object.fromEntries(keys.map((key) => [key, draft[key]])) }
    if (usesLibraries(ext)) {
      if (scope.all) body.allLibraries = true
      else body.libraryIds = scope.ids
    }
    // After saving credentials the server verifies the connection right away – the result is below the form.
    const signIn = keys.some((key) => ext.settings.find((s) => s.key === key && (s.type === 'secret' || s.section === 'connection')))
    const sources = ext.points.includes('live-tv') && keys.some((key) => ext.settings.find((s) => s.key === key && s.type === 'urls'))
    if (await patch(ext, body, tx.admin.saved)) {
      draft = {}
      manual = {}
      const on = list.find((e) => e.id === ext.id)?.enabled
      const after = async () => {
        if (sources && on) await reloadChannels(ext)
        if (signIn && on) test(ext)
      }
      after()
      return true
    }
    return false
  }

  // Changed live TV sources: channels of a disabled source disappear right away, those of an enabled one appear.
  async function reloadChannels(ext) {
    testing = true
    try {
      await api.live.sync(ext.id, 'categories')
      const r = await api.live.sync(ext.id, 'channels')
      onnotice(plural(tx.live.channelsLoaded, r?.count ?? 0, tx.locale))
    } catch (e) {
      onerror(message(e))
    } finally {
      testing = false
    }
  }

  async function test(ext) {
    testing = true
    try {
      testResult = await api.admin.testExtension(ext.id)
      loadEvents()
    } catch (e) {
      onerror(message(e))
    } finally {
      testing = false
    }
  }

  // Permissions of a catalog add-on in addition to domains.
  const permissionIcon = (p) => (p === 'folders' ? 'folder' : p === 'resources' ? 'cpu' : p === 'wildcard-domains' ? 'globe' : 'plug')
  const permissionText = (p) => {
    const text = tx.extensions.permissionNames[p] ?? p
    return text.charAt(0).toUpperCase() + text.slice(1)
  }
  const installProblem = (ext) => tx.extensions.installProblems[ext.installProblem] ?? tx.extensions.installLater
  async function installAddon(ext) {
    if (!ext.installable || !ext.installConsent || busySource !== null) return
    const extra = (ext.permissions ?? []).map((p) => '• ' + (tx.extensions.permissionNames[p] ?? p))
    const question = [tx.extensions.installConfirm.replace('{name}', ext.name), ...(extra.length ? ['', tx.extensions.installPermissions, ...extra] : [])]
    if (!confirm(question.join('\n'))) return
    busySource = ext.id
    try {
      await api.admin.installExtension(ext.sourceId, ext.id, ext.installConsent)
      await Promise.all([load(), loadCatalog()])
      switchView('installed')
      const added = list?.find((item) => item.id === ext.id)
      if (added) show(added, '')
    } catch (e) {
      onerror(message(e))
    } finally {
      busySource = null
    }
  }
  async function uninstallAddon(ext) {
    if (!confirm(tx.extensions.uninstallConfirm.replace('{name}', ext.name))) return
    // Add-on data (e.g. archives of downloaded videos): OK deletes it, Cancel keeps it for a later installation.
    const deleteData = confirm(tx.extensions.uninstallData.replace('{name}', ext.name))
    try {
      await api.admin.uninstallExtension(ext.id, deleteData)
      close()
      await Promise.all([load(), loadCatalog()])
    } catch (e) {
      onerror(message(e))
    }
  }

  // A newer version in the catalog than the installed one (comparing version numbers part by part).
  const newer = (ext) => {
    const parts = (v) => (v ?? '').split(/[.-]/).map((p) => Number.parseInt(p, 10) || 0)
    const [a, b] = [parts(ext.version), parts(ext.installedVersion)]
    for (let i = 0; i < Math.max(a.length, b.length); i++) if ((a[i] ?? 0) !== (b[i] ?? 0)) return (a[i] ?? 0) > (b[i] ?? 0)
    return false
  }
  const toggleLibrary = (id) => (scope.ids = scope.ids.includes(id) ? scope.ids.filter((x) => x !== id) : [...scope.ids, id])
  const onKey = (e) => {
    if (e.key === 'Escape' && entryKey) location.hash = '#/admin/extensions' 
  }
</script>

<svelte:window onkeydown={onKey} onhashchange={routeChanged} onbeforeunload={unload} />

{#if entryKey}
  <div class="ext-page">
    <a class="ext-back" href="#/admin/extensions"><Icon name="back" size={16} />{tx.extensions.catalogBack}</a>
    {#if catalog === null}
      <p class="muted">…</p>
    {:else if !entry}
      <p class="muted">{tx.extensions.catalogMissing}</p>
    {:else}
    <header class="ext-page-head">
      <span class="ext-icon big">{#if entry.logo}<img src={entry.logo} alt="" />{:else}<Icon name={entry.icon} size={30} />{/if}</span>
      <div class="ext-card-title">
        <h2>{entry.name}</h2>
        <span class="muted small">{tx.extensions.version} {entry.version} · {entry.author} · {entry.sourceName}</span>
      </div>
      {#if entry.installedVersion && !newer(entry)}
        <span class="ext-state on"><Icon name="check" size={16} />{tx.extensions.installedVersion.replace('{v}', entry.installedVersion)}</span>
        {#if list?.some((e) => e.id === entry.id)}<a class="adm-btn ghost" href="#/admin/extensions/{entry.id}" onclick={() => switchView('installed')}><Icon name="general" size={16} />{tx.extensions.configure}</a>{/if}
      {:else}
        <button class="adm-btn primary" disabled={!entry.installable || busySource !== null} onclick={() => installAddon(entry)}><Icon name="plus" size={16} />{entry.installedVersion ? tx.extensions.update : tx.extensions.install}</button>
      {/if}
    </header>
    {#if !entry.installable && !(entry.installedVersion && !newer(entry))}<p class="warn-text">{installProblem(entry)}</p>{/if}
    <div class="ext-page-body">
      <nav class="ext-nav" aria-label={entry.name}>
        {#each [['overview', tx.extensions.tabOverview, 'info'], ['permissions', tx.extensions.permissions, 'shield'], ['changelog', tx.extensions.changelog, 'episodes']] as [key, title, icon]}
          <a href="#/admin/extensions/catalog/{entry.sourceId}/{entry.id}/{key}" class:active={entryTab === key} aria-current={entryTab === key ? 'page' : undefined}><Icon name={icon} size={16} />{title}</a>
        {/each}
      </nav>
      <div class="ext-page-main">
      {#if entryTab === 'overview'}
        <h3 class="ext-page-title">{tx.extensions.tabOverview}</h3>
        <p class="ext-desc">{text(entry.description)}</p>
        <dl class="ext-facts">
          <dt>{tx.extensions.author}</dt><dd>{entry.author}</dd>
          <dt>{tx.extensions.version}</dt><dd>{entry.version}{#if entry.changelog[0]?.date} · {date(entry.changelog[0].date)}{/if}</dd>
          <dt>{tx.extensions.license}</dt><dd>{entry.license}</dd>
          {#if entry.homepage}<dt>{tx.extensions.homepage}</dt><dd><a href={entry.homepage} target="_blank" rel="noopener noreferrer">{entry.homepage} ↗</a></dd>{/if}
          <dt>{tx.extensions.provides}</dt><dd>{entry.points.map((p) => tx.extensions.points[p] ?? p).join(', ') || '–'}</dd>
          <dt>{tx.extensions.libraryTypes}</dt><dd>{typesLabel(entry)}</dd>
          <dt>{tx.extensions.source}</dt><dd>{entry.sourceName}</dd>
          <dt>{tx.extensions.status}</dt><dd>{entry.installedVersion ? tx.extensions.installedVersion.replace('{v}', entry.installedVersion) : tx.extensions.notInstalled}{#if newer(entry)} · <span class="warn-text">{tx.extensions.updateAvailable}</span>{/if}</dd>
        </dl>
      {:else if entryTab === 'permissions'}
        <h3 class="ext-page-title">{tx.extensions.permissions}</h3>
        <ul class="ext-perms">
          <li><Icon name="globe" size={16} />{tx.extensions.providerNetwork}</li>
          {#if entry.publicStreams}<li><Icon name="globe" size={16} />{tx.extensions.publicStreamsPermission}</li>{/if}
          {#each entry.permissions ?? [] as p}<li><Icon name={permissionIcon(p)} size={16} />{permissionText(p)}</li>{/each}
          <li><Icon name="lock" size={16} />{tx.extensions.isolated}</li>
          {#if !(entry.permissions ?? []).includes('folders')}<li><Icon name="lock" size={16} />{tx.extensions.noMediaWrite}</li>{/if}
        </ul>
      {:else}
        <h3 class="ext-page-title">{tx.extensions.changelog}</h3>
        {#each entry.changelog as rel, i (rel.version)}
          <section class="ext-release" class:latest={i === 0}>
            <h3>{tx.extensions.version} {rel.version}{#if i === 0}<span class="tag accent">{tx.extensions.current}</span>{/if}{#if rel.date}<span class="muted small">{date(rel.date)}</span>{/if}</h3>
            <ul>{#each rel.changes[lang] ?? rel.changes.en ?? rel.changes.cs ?? [] as change}<li>{change}</li>{/each}</ul>
          </section>
        {:else}
          <p class="muted">{tx.extensions.noChangelog}</p>
        {/each}
      {/if}
      </div>
    </div>
    {/if}
  </div>
{:else if !open}
<div class="tabs ext-tabs" role="tablist">
  {#each [['installed', tx.extensions.installed, 'plug'], ['catalog', tx.extensions.catalog, 'libraries'], ['sources', tx.extensions.sources, 'globe']] as [key, title, icon]}
    <button role="tab" aria-selected={view === key} class:active={view === key} onclick={() => switchView(key)}><Icon name={icon} size={16} />{title}</button>
  {/each}
</div>

{#if view === 'catalog'}
  {#if catalog === null}
    <p class="muted">…</p>
  {:else if catalog.length === 0}
    <article class="panel ext-empty">
      <Icon name="libraries" size={28} />
      <div>
        <h3>{tx.extensions.catalogEmptyTitle}</h3>
        <p class="muted">{tx.extensions.catalogEmptyText}</p>
        <button class="adm-btn ghost" onclick={() => switchView('sources')}><Icon name="plus" size={16} />{tx.extensions.addSource}</button>
      </div>
    </article>
  {:else}
    <p class="muted small ext-intro"><Icon name="shield" size={16} />{tx.extensions.catalogNote}</p>
    <div class="ext-grid">
      {#each catalog as ext (ext.sourceId + ':' + ext.id)}
        <article class="ext-card">
          <button class="ext-card-open" onclick={() => showEntry(ext)} aria-label="{tx.extensions.details}: {ext.name}"></button>
          <header class="ext-card-head">
            <span class="ext-icon">{#if ext.logo}<img src={ext.logo} alt="" />{:else}<Icon name={ext.icon} size={26} />{/if}</span>
            <div class="ext-card-title">
              <h3>{ext.name}</h3>
              <span class="muted small">{tx.extensions.version} {ext.version} · {ext.author}</span>
            </div>
          </header>
          <p class="ext-desc">{text(ext.description)}</p>
          <div class="ext-chips">
            {#each ext.points as p}<span class="tag accent">{tx.extensions.points[p] ?? p}</span>{/each}
            <span class="tag">{typesLabel(ext)}</span>
          </div>
          <dl class="ext-meta">
            <dt>{tx.extensions.source}</dt><dd>{ext.sourceName}</dd>
            <dt>{tx.extensions.status}</dt>
            <dd>{ext.installedVersion ? tx.extensions.installedVersion.replace('{v}', ext.installedVersion) : tx.extensions.notInstalled}{#if newer(ext)} · <span class="warn-text">{tx.extensions.updateAvailable}</span>{/if}</dd>
          </dl>
          <footer class="ext-card-foot">
            {#if ext.installedVersion && !newer(ext)}
              <span class="ext-state on"><Icon name="check" size={16} />{tx.extensions.installedShort}</span>
            {:else}
              <button class="adm-btn primary" disabled={!ext.installable || busySource !== null} title={ext.installable ? tx.extensions.install : installProblem(ext)} onclick={() => installAddon(ext)}><Icon name="plus" size={16} />{ext.installedVersion ? tx.extensions.update : tx.extensions.install}</button>
            {/if}
            <button class="adm-btn ghost" onclick={() => showEntry(ext, 'changelog')}><Icon name="episodes" size={16} />{tx.extensions.changelog}</button>
          </footer>
        </article>
      {/each}
    </div>
  {/if}
{:else if view === 'sources'}
  <article class="panel ext-sources">
    <h3 class="panel-title"><Icon name="globe" size={18} />{tx.extensions.sources}</h3>
    <p class="muted small">{tx.extensions.sourcesText}</p>
    <form class="field-row ext-source-form" onsubmit={addSource}>
      <input type="url" required placeholder="https://…/catalog.json" bind:value={newSource} aria-label={tx.extensions.sourceUrl} />
      <button class="adm-btn primary" disabled={busySource === 'new'}><Icon name="plus" size={16} />{tx.extensions.addSource}</button>
    </form>
    {#if sources === null}
      <p class="muted">…</p>
    {:else if sources.length === 0}
      <p class="muted">{tx.extensions.noSources}</p>
    {:else}
      <ul class="ext-source-list">
        {#each sources as src (src.id)}
          <li>
            <div class="ext-source-main">
              <strong>{src.name ?? src.url}{#if src.builtIn} <span class="tag accent" title={tx.extensions.officialSourceTitle}>{tx.extensions.officialSource}</span>{/if}</strong>
              <code class="small">{src.url}</code>
              <span class="muted small">{tx.extensions.sourceCount.replace('{n}', src.extensions)}{#if src.fetchedAt} · {tx.extensions.fetched} {time(src.fetchedAt)}{/if}</span>
              {#if src.error}<span class="ext-error small"><Icon name="close" size={14} />{src.error}</span>{/if}
            </div>
            <button class="icon-btn" onclick={() => refreshSource(src)} disabled={busySource === src.id} title={tx.extensions.refresh} aria-label={tx.extensions.refresh}><Icon name="scan" size={18} /></button>
            {#if !src.builtIn}<button class="icon-btn danger" onclick={() => removeSource(src)} title={tx.extensions.removeSource} aria-label={tx.extensions.removeSource}><Icon name="trash" size={18} /></button>{/if}
          </li>
        {/each}
      </ul>
    {/if}
    <details class="ext-format">
      <summary>{tx.extensions.formatTitle}</summary>
      <pre>{`{
  "format": 1,
  "name": "…",
  "extensions": [{
    "id": "opensubtitles", "name": "OpenSubtitles", "version": "1.0.0",
    "author": "…", "license": "MIT", "homepage": "https://…", "icon": "episodes",
    "description": { "cs": "…", "en": "…" },
    "points": ["subtitles"], "libraryTypes": ["movies", "shows"],
    "domains": ["opensubtitles.com"],
    "changelog": [{ "version": "1.0.0", "date": "2026-11-20", "changes": { "cs": ["…"] } }],
    "package": { "url": "https://…/opensubtitles-1.0.0.zip", "sha256": "…" }
  }]
}`}</pre>
    </details>
  </article>
{:else if list === null}
  <p class="muted">…</p>
{:else if list.length === 0}
  <article class="panel ext-empty">
    <Icon name="plug" size={28} />
    <div>
      <h3>{tx.extensions.emptyTitle}</h3>
      <p class="muted">{tx.extensions.emptyText}</p>
    </div>
  </article>
{:else}
  <p class="muted small ext-intro"><Icon name="shield" size={16} />{tx.extensions.privacy}</p>
  {#if updates}
    <section class="panel ext-updates">
      <div class="ext-updates-head">
        <h3>{tx.extensions.updates.title}</h3>
        <span class="muted small">{updates.lastCheck ? tx.extensions.updates.lastCheck.replace('{t}', time(updates.lastCheck)) : tx.extensions.updates.never}</span>
        <label class="check"><input type="checkbox" checked={updates.autoUpdate} onchange={(e) => setAutoUpdate(e.currentTarget.checked)} />{tx.extensions.updates.auto}</label>
        <button class="adm-btn ghost" onclick={checkUpdates} disabled={checking}><Icon name="scan" size={16} />{checking ? tx.extensions.updates.checking : tx.extensions.updates.check}</button>
      </div>
      <p class="muted small">{tx.extensions.updates.hint}</p>
      {#if updates.updates.length}
        <ul class="ext-updates-list">
          {#each updates.updates as u (u.id)}
            <li>
              <strong>{u.name}</strong> <span class="muted">{u.installed} → {u.available}</span>
              {#if u.needsConsent}<span class="warn-text small">{tx.extensions.updates.needsConsent}</span>{/if}
              <button class="adm-btn primary" disabled={busySource !== null} onclick={() => applyUpdate(u)}>{tx.extensions.update}</button>
            </li>
          {/each}
        </ul>
      {:else}
        <p class="small">{tx.extensions.updates.upToDate}</p>
      {/if}
    </section>
  {/if}
  <div class="ext-grid">
    {#each list as ext (ext.id)}
      <article class="ext-card" class:on={ext.enabled}>
        <button class="ext-card-open" onclick={() => show(ext, '')} aria-label="{tx.extensions.details}: {ext.name}"></button>
        <header class="ext-card-head">
          <span class="ext-icon">{#if ext.logo}<img src={ext.logo} alt="" />{:else}<Icon name={ext.icon} size={26} />{/if}</span>
          <div class="ext-card-title">
            <h3>{ext.name}{#if ext.enabled && ext.recentErrors}<span class="ext-dot warn" title={tx.extensions.status24h.replace('{n}', ext.recentErrors)}></span>{:else if ext.enabled}<span class="ext-dot ok" title={tx.extensions.statusOk}></span>{/if}</h3>
            <span class="muted small">{tx.extensions.version} {ext.version} · {ext.author}</span>
          </div>
          <label class="switch ext-switch" title={ext.enabled ? tx.extensions.enabled : tx.extensions.disabled}>
            <input type="checkbox" role="switch" checked={ext.enabled} onchange={(e) => { e.currentTarget.checked = ext.enabled; toggle(ext) }} aria-label="{ext.name}: {ext.enabled ? tx.extensions.enabled : tx.extensions.disabled}" />
            <span class="switch-track"><span class="switch-dot"></span></span>
          </label>
        </header>
        <p class="ext-desc">{text(ext.description)}</p>
        <div class="ext-chips">
          {#each ext.points as p}<span class="tag accent">{tx.extensions.points[p] ?? p}</span>{/each}
          <span class="tag">{typesLabel(ext)}</span>
        </div>
        <dl class="ext-meta">
          <dt>{tx.extensions.status}</dt>
          <dd><span class="ext-state" class:on={ext.enabled}>{ext.enabled ? tx.extensions.enabled : tx.extensions.disabled}</span></dd>
          {#if ext.extends?.length}<dt>{tx.extensions.extendsLabel}</dt><dd>{baseNames(ext)}</dd>{/if}
          {#if updateOf(ext)}<dt>{tx.extensions.updates.available}</dt><dd><span class="warn-text">{updateOf(ext).available}</span></dd>{/if}
          {#if ext.stats}
            <dt>{tx.extensions.imagesFound}</dt>
            <dd>{ext.stats.imagesFound.toLocaleString(locale)} <span class="muted">· {tx.extensions.imagesMissing} {ext.stats.imagesMissing.toLocaleString(locale)}</span></dd>
          {/if}
          {#if ext.changelog[0]}<dt>{tx.extensions.updated}</dt><dd>{date(ext.changelog[0].date)}</dd>{/if}
        </dl>
        {#if ext.enabled && baseOff(ext)}<p class="warn-text small">{tx.extensions.baseOff.replace('{base}', baseNames(ext))}</p>{/if}
        <footer class="ext-card-foot">
          <button class="adm-btn ghost" onclick={() => show(ext, '')}><Icon name="general" size={16} />{tx.extensions.configure}</button>
          <button class="adm-btn ghost" onclick={() => show(ext, 'updates')}><Icon name="episodes" size={16} />{tx.extensions.changelog}</button>
        </footer>
      </article>
    {/each}
  </div>
{/if}

{:else}
  <div class="ext-page">
    <a class="ext-back" href="#/admin/extensions"><Icon name="back" size={16} />{tx.extensions.allExtensions}</a>
    <header class="ext-page-head">
      <span class="ext-icon big">{#if open.logo}<img src={open.logo} alt="" />{:else}<Icon name={open.icon} size={30} />{/if}</span>
      <div class="ext-card-title">
        <h2>{open.name}</h2>
        <span class="muted small">{tx.extensions.version} {open.version} · {open.author}</span>
      </div>
      <label class="ext-modal-state" title={open.enabled ? tx.extensions.enabledHint : tx.extensions.disabledHint}>
        <span class="switch">
          <input type="checkbox" role="switch" checked={open.enabled} onchange={(e) => { e.currentTarget.checked = open.enabled; toggle(open) }} aria-label="{open.name}: {open.enabled ? tx.extensions.enabled : tx.extensions.disabled}" />
          <span class="switch-track"><span class="switch-dot"></span></span>
        </span>
        <strong class="ext-state" class:on={open.enabled}>{open.enabled ? tx.extensions.enabled : tx.extensions.disabled}</strong>
      </label>
      <button class="adm-btn ghost" onclick={() => test(open)} disabled={testing}><Icon name="activity" size={18} />{testing ? tx.extensions.testing : tx.extensions.test}</button>
    </header>
    {#if testResult && !part?.settings.length}<p class={testResult.ok ? 'ok-text' : 'warn-text'}>{testResult.ok ? tx.extensions.testOk : `${tx.extensions.testFailed}: ${testResult.message}`}</p>{/if}

    <div class="ext-page-body">
      <nav class="ext-nav" aria-label={open.name}>
        {#each pages as p (p.id)}
          <a href="#/admin/extensions/{open.id}/{p.id}" class:active={part?.id === p.id} aria-current={part?.id === p.id ? 'page' : undefined}><Icon name={p.icon} size={16} />{p.label}{#if p.id === 'log' && open.recentErrors}<span class="ext-badge" title={tx.extensions.status24h.replace('{n}', open.recentErrors)}>{open.recentErrors}</span>{/if}</a>
        {/each}
      </nav>
      <div class="ext-page-main">
      {#if part}
        <h3 class="ext-page-title">{part.label}</h3>
        {#if part.help}<p class="muted ext-page-help">{part.help}</p>{/if}
      {/if}
      {#if part?.id === 'about'}
      <p class="ext-desc">{text(open.description)}</p>
      {#if !usesLibraries(open)}<button class="adm-btn danger" onclick={() => uninstallAddon(open)}>{tx.extensions.uninstall}</button>{/if}
      <dl class="ext-facts">
        <dt>{tx.extensions.author}</dt><dd>{open.author}</dd>
        <dt>{tx.extensions.version}</dt><dd>{open.version}{#if open.changelog[0]} · {date(open.changelog[0].date)}{/if}</dd>
        <dt>{tx.extensions.license}</dt><dd>{open.license}</dd>
        {#if open.homepage}<dt>{tx.extensions.homepage}</dt><dd><a href={open.homepage} target="_blank" rel="noopener noreferrer">{open.homepage} ↗</a></dd>{/if}
        <dt>{tx.extensions.provides}</dt><dd>{open.points.map((p) => tx.extensions.points[p] ?? p).join(', ')}</dd>
        {#if open.extends?.length}<dt>{tx.extensions.extendsLabel}</dt><dd>{baseNames(open)}{#if baseOff(open)} · <span class="warn-text">{tx.extensions.baseOffShort}</span>{/if}</dd>{/if}
        {#if usesLibraries(open)}
          <dt>{tx.extensions.libraryTypes}</dt><dd>{typesLabel(open)}</dd>
          <dt>{tx.extensions.libraries}</dt><dd>{scopeLabel(open)}</dd>
        {/if}
        {#if open.stats}
          <dt>{tx.extensions.imagesFound}</dt><dd>{open.stats.imagesFound.toLocaleString(locale)}</dd>
          <dt>{tx.extensions.imagesMissing}</dt><dd>{open.stats.imagesMissing.toLocaleString(locale)}</dd>
          {#if open.stats.lastLookup}<dt>{tx.extensions.lastLookup}</dt><dd>{time(open.stats.lastLookup)}</dd>{/if}
        {/if}
      </dl>
      <h3 class="ext-subtitle"><Icon name="shield" size={16} />{tx.extensions.permissions}</h3>
      <ul class="ext-perms">
        <li><Icon name="globe" size={16} />{tx.extensions.providerNetwork}</li>
        {#each open.settings.filter(isUrl) as s}
          <li><Icon name="globe" size={16} />{tx.extensions.endpointPermission}{#if !endpointOf(s, value(open, s))} · <span class="muted">{tx.extensions.endpointUnset}</span>{/if}</li>
        {/each}
        {#if open.publicStreams}<li><Icon name="globe" size={16} />{tx.extensions.publicStreamsPermission}</li>{/if}
        {#if open.settings.some((s) => s.type === 'secret')}<li><Icon name="key" size={16} />{tx.extensions.secretPermission}</li>{/if}
        {#each open.permissions ?? [] as p}<li><Icon name={permissionIcon(p)} size={16} />{permissionText(p)}</li>{/each}
        {#if !(open.permissions ?? []).includes('folders')}<li><Icon name="lock" size={16} />{tx.extensions.noMediaWrite}</li>{/if}
      </ul>
      {:else if part?.id === 'updates'}
        <section class="set-group">
          <div class="set-row">
            <div class="set-text"><label for="ext-auto">{tx.extensions.pages.autoUpdate}</label><p>{updates && !updates.autoUpdate ? tx.extensions.pages.autoUpdateGlobalOff : tx.extensions.pages.autoUpdateHelp}</p></div>
            <div class="set-control">
              <span class="switch">
                <input id="ext-auto" type="checkbox" role="switch" checked={open.values['server.autoUpdate'] !== 'false'} onchange={(e) => setServerOption(open, 'server.autoUpdate', e.currentTarget.checked ? null : 'false')} />
                <span class="switch-track"><span class="switch-dot"></span></span>
              </span>
            </div>
          </div>
          {#if updateOf(open)}
            <div class="set-row">
              <div class="set-text"><span class="set-label">{tx.extensions.updates.available}: {updateOf(open).available}</span>{#if updateOf(open).needsConsent}<p class="warn-text">{tx.extensions.updates.needsConsent}</p>{/if}</div>
              <div class="set-control"><button class="adm-btn primary" disabled={busySource !== null} onclick={() => applyUpdate(updateOf(open))}>{tx.extensions.update}</button></div>
            </div>
          {/if}
        </section>
        <h3 class="ext-subtitle"><Icon name="episodes" size={16} />{tx.extensions.changelog}</h3>
        {#each open.changelog as rel, i (rel.version)}
          <section class="ext-release" class:latest={i === 0}>
            <h3>{tx.extensions.version} {rel.version}{#if i === 0}<span class="tag accent">{tx.extensions.current}</span>{/if}<span class="muted small">{date(rel.date)}</span></h3>
            <ul>{#each rel.changes[lang] ?? rel.changes.en ?? rel.changes.cs ?? [] as change}<li>{change}</li>{/each}</ul>
          </section>
        {:else}
          <p class="muted">{tx.extensions.noChangelog}</p>
        {/each}
      {:else if part?.id === 'log'}
        <div class="live-admin-row">
          <label class="check"><input type="checkbox" bind:checked={onlyErrors} />{tx.extensions.pages.onlyErrors}</label>
          <button class="adm-btn ghost" onclick={loadEvents}><Icon name="scan" size={16} />{tx.extensions.pages.refresh}</button>
          <button class="adm-btn ghost" onclick={clearEvents} disabled={!events.length}><Icon name="trash" size={16} />{tx.extensions.pages.clearLog}</button>
        </div>
        {#if shownEvents.length}
          <ul class="ext-events">
            {#each shownEvents as ev}<li class:bad={ev.level === 'error'}><span class="muted">{time(ev.at)}</span><span>{eventText(tx, ev)}</span></li>{/each}
          </ul>
        {:else}
          <p class="muted">{tx.extensions.logEmpty}</p>
        {/if}
      {:else if part}
        {#if part.settings.length}
          <section class="set-group">
            {#each part.settings as s (s.key)}
              <div class="set-row" class:stack={s.type === 'choice' || s.type === 'urls'}>
                <div class="set-text">
                  <label for="set-{s.key}">{settingLabel(open, s)}{#if s.required}<span class="req" aria-hidden="true"> *</span>{/if}</label>
                  {#if text(s.help)}<p>{text(s.help)}</p>{/if}
                </div>
                <div class="set-control">
                  {#if s.type === 'secret'}
                    <div class="field-row">
                      <input id="set-{s.key}" type="password" autocomplete="off" placeholder={open.secretsSet.includes(s.key) ? tx.extensions.secretSet : tx.extensions.secretEmpty} value={draft[s.key] ?? ''} oninput={(e) => setDraft(s.key, e.currentTarget.value)} />
                      {#if open.secretsSet.includes(s.key)}<button type="button" class="adm-btn ghost" onclick={() => setDraft(s.key, null)}>{draft[s.key] === null ? '✓ ' : ''}{tx.extensions.removeSecret}</button>{/if}
                    </div>
                  {:else if s.type === 'boolean'}
                    <span class="switch">
                      <input id="set-{s.key}" type="checkbox" role="switch" checked={value(open, s) === 'true'} onchange={(e) => saveSwitch(open, s, String(e.currentTarget.checked))} />
                      <span class="switch-track"><span class="switch-dot"></span></span>
                    </span>
                  {:else if s.type === 'choice'}
                    <div class="set-options" role="radiogroup" aria-label={settingLabel(open, s)}>
                      {#each s.choices as c, n}
                        {@const opt = s.options.find((o) => o.value === c)}
                        <label class="set-option" class:on={value(open, s) === c}>
                          <input id={n === 0 ? `set-${s.key}` : undefined} type="radio" name="set-{s.key}" value={c} checked={value(open, s) === c} onchange={() => saveSwitch(open, s, c)} />
                          <span><strong>{opt ? text(opt.label) : (tx.extensions.choices[open.id]?.[s.key]?.[c] ?? c)}</strong>{#if opt && text(opt.help)}<small>{text(opt.help)}</small>{/if}</span>
                        </label>
                      {/each}
                    </div>
                  {:else if s.type === 'urls'}
                    {@const list = rows(open, s)}
                    <div class="url-rows">
                      {#each list as row, i (i)}
                        <div class="url-row" class:off={isOff(row)}>
                          <span class="switch" title={isOff(row) ? tx.extensions.rowOff : tx.extensions.rowOn}>
                            <input type="checkbox" role="switch" aria-label="{tx.extensions.rowUse} {i + 1}" checked={!isOff(row)} disabled={!rowText(row).trim()} onchange={() => toggleRow(open, s, i)} />
                            <span class="switch-track"><span class="switch-dot"></span></span>
                          </span>
                          <input id={i === 0 ? `set-${s.key}` : undefined} type="text" spellcheck="false" autocomplete="off" aria-label="{settingLabel(open, s)} {i + 1}" placeholder={tx.extensions.urlsPlaceholder} value={rowText(row)} oninput={(e) => setRow(open, s, i, e.currentTarget.value)} />
                          <button type="button" class="row-remove" onclick={() => removeRow(open, s, i)}><Icon name="trash" size={16} />{tx.extensions.removeRow}</button>
                        </div>
                      {/each}
                      <button type="button" class="row-add" disabled={list.length >= MAX_ROWS} onclick={() => addRow(open, s)}><Icon name="plus" size={16} />{tx.extensions.addRow}</button>
                    </div>
                    <p class="muted small">{tx.extensions.urlsHint}</p>
                    {#if s.required && allOff(list)}<p class="warn-text small">{tx.extensions.allRowsOff}</p>{/if}
                    {#if endpoints(value(open, s))}<p class="muted small">{tx.extensions.endpointNote}</p>{/if}
                  {:else}
                    <input id="set-{s.key}" type={s.type === 'number' ? 'number' : s.type === 'url' ? 'url' : 'text'} placeholder={s.type === 'url' ? 'http://server:port' : undefined} value={value(open, s)} oninput={(e) => setDraft(s.key, e.currentTarget.value)} />
                    {#if s.type === 'url' && endpoint(value(open, s))}<p class="muted small">{tx.extensions.endpointNote}</p>{/if}
                  {/if}
                </div>
              </div>
            {/each}
          </section>
        {/if}
        {#each part.widgets as w (w)}
          {#if w === 'vod-categories'}
            <section class="set-group"><h3>{tx.extensions.vodCategories.tab}</h3><div class="ext-block"><VodCategories addon={open} {tx} /></div></section>
          {:else if w === 'libraries' && usesLibraries(open)}
      <section class="set-group">
        <h3>{tx.extensions.sections.libraries}</h3>
        <div class="set-row stack">
          <div class="set-text"><span class="set-label">{tx.extensions.libraries}</span><p>{tx.extensions.librariesHelp}</p></div>
          <div class="set-control">
            <div class="set-options" role="radiogroup" aria-label={tx.extensions.libraries}>
              <label class="set-option" class:on={scope.all}><input type="radio" name="ext-scope" checked={scope.all} onchange={() => (scope.all = true)} /><span><strong>{tx.extensions.allLibraries}</strong><small>{typesLabel(open)}</small></span></label>
              <label class="set-option" class:on={!scope.all}><input type="radio" name="ext-scope" checked={!scope.all} onchange={() => (scope.all = false)} /><span><strong>{tx.extensions.someLibraries}</strong></span></label>
            </div>
            {#if !scope.all}
              <div class="ext-libs">
                {#each usable(open) as l (l.id)}
                  <label class="check"><input type="checkbox" checked={scope.ids.includes(l.id)} onchange={() => toggleLibrary(l.id)} />{l.name}</label>
                {:else}
                  <span class="muted small">{tx.extensions.noLibraries}</span>
                {/each}
              </div>
            {/if}
          </div>
        </div>
      </section>
                {:else if w === 'live-categories' || w === 'live-stream'}
            <ExtensionLive addon={open} {tx} widget={w} {onnotice} {onerror} onupdated={replaceExt} />
          {:else if w === 'items' && open.items}
            <AddonItems addon={open} {tx} {onnotice} {onerror} />
          {/if}
        {/each}
        {#if testing || testResult}
          <div class="ext-page-actions">
          {#if testing}<span class="muted">{tx.extensions.testing}</span>{:else if testResult}<span class={testResult.ok ? 'ok-text' : 'warn-text'}>{testResult.ok ? tx.extensions.testOk : `${tx.extensions.testFailed}: ${testResult.message}`}</span>{/if}
        </div>
        {/if}
      {/if}
      </div>
    </div>
  </div>
{/if}

{#if open && dirty}
  <div class="save-bar" role="region" aria-label={tx.extensions.unsaved}>
    <span>{tx.extensions.unsaved}</span>
    <button class="adm-btn ghost" onclick={discard}>{tx.extensions.discard}</button>
    <button class="adm-btn primary" onclick={() => save(open)}><Icon name="check" size={18} />{tx.extensions.save}</button>
  </div>
{/if}
{#if leaving !== null}
  <div class="modal-backdrop">
    <div class="modal panel leave-dialog" role="alertdialog" aria-modal="true" aria-labelledby="leave-title" tabindex="-1" onkeydown={(e) => e.key === 'Escape' && (leaving = null)}>
      <h3 id="leave-title">{tx.extensions.leaveTitle}</h3>
      <p class="muted">{tx.extensions.leaveText.replace('{name}', open?.name ?? '')}</p>
      <div class="ext-page-actions">
        <button class="adm-btn ghost" onclick={() => (leaving = null)}>{tx.extensions.stay}</button>
        <button class="adm-btn" onclick={() => leave(false)}>{tx.extensions.discard}</button>
        <button class="adm-btn primary" use:focusIn onclick={() => leave(true)}>{tx.extensions.saveLeave}</button>
      </div>
    </div>
  </div>
{/if}
