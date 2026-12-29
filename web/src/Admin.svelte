<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Server administration: a top bar like the web, a menu by groups with icons, pages as a grid of panels. -->
<script>
  import { api, ApiError } from './api.js'
  import LibraryForm from './LibraryForm.svelte'
  import LibraryAccess from './LibraryAccess.svelte'
  import Profiles from './Profiles.svelte'
  import MediaRequests from './MediaRequests.svelte'
  import PlaybackPreferences from './PlaybackPreferences.svelte'
  import Extensions from './Extensions.svelte'
  import LiveTvAdmin from './LiveTvAdmin.svelte'
  import ScheduledTasks from './ScheduledTasks.svelte'
  import Webhooks from './Webhooks.svelte'
  import DisplayBoards from './DisplayBoards.svelte'
  import Backup from './Backup.svelte'
  import ServerStatus from './ServerStatus.svelte'
  import MediaHub from './MediaHub.svelte'
  import Icon from './Icon.svelte'
  import { qualityLabel } from './media.js'
  import { plural, countsSummary } from './i18n.js'
  import { METADATA_LANGUAGES, METADATA_COUNTRIES } from './types.js'

  let { tx, user, initialPage = 'overview', onhome, onlogout, onlanguage, onnavigate = () => {} } = $props()
  const isAdmin = $derived(user.role === 'admin')
  // The initial page by role; when the user changes, the component is created again ({#key} in App).
  // svelte-ignore state_referenced_locally
  let page = $state(user.role === 'admin' ? initialPage : 'account')
  let error = $state('')
  let notice = $state('')
  let overview = $state(null)
  let libraries = $state([])
  let users = $state([])
  let sessions = $state([])
  let activity = $state([])
  let editing = $state(null)
  let adding = $state(false)
  let confirming = $state(null)
  let passwordFor = $state(null)
  let newPassword = $state('')
  let newUser = $state({ username: '', displayName: '', password: '', role: 'user' })
  let own = $state({ current: '', next: '', again: '' })
  let language = $state('cs')
  let accessFor = $state(null)
  let cards = $state({})
  // Library health check (big test 27. 12.): the result under its library, kept for the session (back from a title)
  let health = $state(JSON.parse(sessionStorage.getItem('lumaframe.health') ?? '{}'))
  let checking = $state(null)
  const keepHealth = () => sessionStorage.setItem('lumaframe.health', JSON.stringify(health))
  function closeHealth(id) {
    delete health[id]
    health = { ...health }
    keepHealth()
  }
  // Activity: playback history and sign-ins
  let history = $state([])
  let activityTab = $state('playback')
  const loadHistory = () => api.admin.playbackHistory(200).then((h) => (history = h), () => (history = []))
  const methodOf = (h) => methodLabel({ method: h.method, hardware: h.hardware })
  const sourceOf = (h) => [qualityLabel(h.sourceWidth), h.sourceHdr && h.sourceHdr !== 'SDR' ? h.sourceHdr : null, h.sourceCodec?.toUpperCase()].filter(Boolean).join(' · ')
  const seconds = (ms) => (ms === null || ms === undefined ? '—' : ms < 1000 ? `${ms} ms` : `${(ms / 1000).toLocaleString(tx.locale, { maximumFractionDigits: 1 })} s`)
  const mbps = (kbps) => (kbps ? `${(kbps / 1000).toLocaleString(tx.locale, { maximumFractionDigits: 1 })} Mb/s` : '—')
  // Smoothness rating: no buffering = smooth, short = minor, otherwise a problem
  const smoothness = (h) => (h.error ? 'bad' : h.stalls === 0 ? 'ok' : h.stallMs < 5000 ? 'warn' : 'bad')

  async function checkHealth(l) {
    checking = l.id
    await run(async () => {
      health = { ...health, [l.id]: { data: await api.admin.libraryHealth(l.id), at: new Date().toISOString() } }
      keepHealth()
    })
    checking = null
  }

  // An item from a finding opens in the main window.
  // Only an address change: the app router leaves the admin by itself (onhome would rewrite the address to #/).
  function openItem(id) {
    location.hash = `#/item/${id}`
  }

  async function loadCards() {
    try {
      cards = Object.fromEntries((await api.libraries()).map((c) => [c.id, c]))
    } catch {
      cards = {}
    }
  }

  const scanLibrary = (id) =>
    run(async () => {
      await api.admin.scanLibrary(id)
      await loadCards()
    })
  let accessEdit = $state({ allLibraries: true, libraryIds: [] })

  async function editAccess(u) {
    if (accessFor === u.id) {
      accessFor = null
      return
    }
    await run(async () => {
      accessEdit = await api.admin.userLibraries(u.id)
      accessFor = u.id
    })
  }

  const saveAccess = (id) =>
    run(async () => {
      await api.admin.setUserLibraries(id, accessEdit)
      accessFor = null
    }, tx.admin.saved)

  // A menu by groups like Jellyfin / Emby; groups without content (logs, tasks, backups) are not shown yet.
  const nav = $derived(
    isAdmin
      ? [
          { group: tx.admin.nav.server, items: ['overview', 'status', 'settings', 'users', 'libraries'] },
          { group: tx.admin.nav.playback, items: ['transcoding', 'live'] },
          { group: tx.admin.nav.devices, items: ['devices', 'activity'] },
          { group: tx.admin.nav.media, items: ['media', 'requests'] },
          { group: tx.admin.nav.extensions, items: ['extensions'] },
          { group: tx.admin.nav.advanced, items: ['tasks', 'backup', 'webhooks', 'display'] },
        ]
      : [],
  )
  const icons = { overview: 'dashboard', status: 'health', libraries: 'libraries', users: 'users', devices: 'devices', activity: 'activity', settings: 'general', account: 'account', transcoding: 'transcoding', extensions: 'plug', media: 'film', identify: 'edit', check: 'health', write: 'disk', proposals: 'check', live: 'tv', tasks: 'clock', webhooks: 'send', display: 'image', backup: 'disk', requests: 'request' }
  const typeIcons = { movies: 'film', shows: 'tv', mixed: 'film', music: 'music', audiobooks: 'mic', podcasts: 'mic', photos: 'image', books: 'book', comics: 'book', musicvideos: 'video', videos: 'video', vod: 'play', livetv: 'tv', radio: 'music' }
  // The device icon by the name / User-Agent.
  const deviceIcon = (ua) => (!ua ? 'globe' : /TV|BRAVIA|tvOS/i.test(ua) ? 'tv' : /Android|iPhone|iPad|Mobile/i.test(ua) ? 'phone' : 'globe')
  // Messages as notifications at the bottom right, they disappear by themselves.
  let toastTimer = null
  $effect(() => {
    if (!notice && !error) return
    clearTimeout(toastTimer)
    toastTimer = setTimeout(() => {
      notice = ''
      error = ''
    }, error ? 8000 : 3500)
  })
  // Resources: memory of the whole server (the container without the reclaimable file cache, including ffmpeg) and the CPU.
  const memory = $derived(overview ? pct(overview.memoryUsedBytes, overview.memoryMaxBytes) : 0)
  const cpu = $derived(overview?.cpuPercent == null ? null : Math.round(overview.cpuPercent))
  const num = (n, d = 1) => n.toLocaleString(tx.locale, { maximumFractionDigits: d })
  const pct = (a, b) => (b ? Math.min(100, Math.round((a / b) * 100)) : 0)

  // Dashboard: what is playing right now (refresh every 10 s) and the transcoding state.
  let playing = $state([])
  let transcoding = $state(null)
  let playingTimer = null
  async function loadPlaying() {
    try {
      ;[playing, transcoding, overview] = await Promise.all([api.admin.playing(), api.admin.transcoding(), api.admin.overview()])
    } catch {
      /* the overview is supplementary */
    }
  }
  $effect(() => {
    clearInterval(playingTimer)
    if (isAdmin && (page === 'overview' || page === 'transcoding')) {
      loadPlaying()
      playingTimer = setInterval(loadPlaying, 10000)
    }
    return () => clearInterval(playingTimer)
  })
  const totals = $derived(
    Object.values(cards).reduce(
      (t, c) => ({ movies: t.movies + c.counts.movies, series: t.series + c.counts.series, episodes: t.episodes + c.counts.episodes, videos: t.videos + c.counts.videos }),
      { movies: 0, series: 0, episodes: 0, videos: 0 },
    ),
  )
  const scanAll = () =>
    run(async () => {
      for (const l of libraries) await api.admin.scanLibrary(l.id)
      await loadCards()
    }, tx.admin.scanAllStarted)
  const methodLabel = (p) => (p.method === 'direct' ? tx.admin.methodDirect : p.method === 'remux' ? tx.admin.methodRemux : p.hardware ? tx.admin.methodTranscodeHw : tx.admin.methodTranscode)
  const clockMs = (ms) => {
    const s = Math.floor(ms / 1000)
    const h = Math.floor(s / 3600)
    const m = Math.floor((s % 3600) / 60)
    return `${h ? `${h}:` : ''}${String(m).padStart(h ? 2 : 1, '0')}:${String(s % 60).padStart(2, '0')}`
  }

  $effect(() => {
    page
    error = ''
    notice = ''
    editing = null
    adding = false
    confirming = null
    passwordFor = null
  })

  async function run(action, message = '') {
    error = ''
    notice = ''
    try {
      await action()
      notice = message
      return true
    } catch (e) {
      error = e instanceof ApiError ? e.message : String(e)
      return false
    }
  }

  async function load() {
    if (!isAdmin) return
    await run(async () => {
      ;[overview, libraries, users, sessions, activity] = await Promise.all([
        api.admin.overview(),
        api.admin.libraries(),
        api.admin.users(),
        api.admin.sessions(),
        api.admin.activity(),
      ])
      language = overview.language
      await loadCards()
    })
  }

  // The admin page is in the address (#/admin/…): Back in the browser or F5 arrives here as a change of initialPage.
  $effect(() => {
    const target = isAdmin ? initialPage : 'account'
    if (target !== page) {
      page = target
      load()
      if (isAdmin && target === 'activity') loadHistory()
    }
  })

  // The Media manager is one screen; old addresses (#/admin/identify …) open its part.
  const MEDIA_PAGES = { media: 'titles', proposals: 'proposals', identify: 'titles', check: 'proposals', write: 'proposals' }
  let mediaSection = $state('titles')
  $effect(() => {
    if (MEDIA_PAGES[page] && page !== 'media') mediaSection = MEDIA_PAGES[page]
  })
  function go(target) {
    onnavigate(target)
    page = target
    if (isAdmin) load()
    if (isAdmin && target === 'activity') loadHistory()
  }

  // Media manager: the selected library and filter (going from the Overview to Identification).
  let mediaSelection = $state({ library: null, filter: 'all' })

  const showError = (e) => (error = e instanceof ApiError ? e.message : String(e))

  const addLibrary = ({ name, type, folders }) =>
    run(async () => {
      await api.admin.addLibrary(name, type, folders)
      adding = false
      libraries = await api.admin.libraries()
    }, tx.admin.saved)

  const saveLibrary = (id) => (body) =>
    run(async () => {
      await api.admin.updateLibrary(id, body)
      editing = null
      libraries = await api.admin.libraries()
    }, tx.admin.saved)

  const removeLibrary = (id) =>
    run(async () => {
      await api.admin.removeLibrary(id)
      confirming = null
      libraries = await api.admin.libraries()
    })

  const addUser = (e) => {
    e.preventDefault()
    run(async () => {
      await api.admin.addUser(newUser.username, newUser.displayName, newUser.password, newUser.role)
      newUser = { username: '', displayName: '', password: '', role: 'user' }
      users = await api.admin.users()
    }, tx.admin.saved)
  }

  const updateUser = (id, changes) =>
    run(async () => {
      await api.admin.updateUser(id, changes)
      users = await api.admin.users()
    }, tx.admin.saved)

  // When the server rejects a role change (e.g. the last administrator), the selection returns to the real role.
  async function changeRole(u, select) {
    const ok = await updateUser(u.id, { role: select.value })
    if (!ok) select.value = u.role
  }

  const setPassword = (id) =>
    run(async () => {
      await api.admin.resetPassword(id, newPassword)
      passwordFor = null
      newPassword = ''
    }, tx.admin.saved)

  const removeUser = (id) =>
    run(async () => {
      await api.admin.removeUser(id)
      confirming = null
      users = await api.admin.users()
    })

  const revoke = (s) =>
    run(async () => {
      await api.admin.revokeSession(s.id)
      if (s.current) onlogout()
      else sessions = await api.admin.sessions()
    })

  // The server metadata language and country; a library may have an exception.
  let metaLanguage = $state('cs')
  let metaCountry = $state('CZ')
  $effect(() => {
    if (overview) {
      metaLanguage = overview.metadataLanguage
      metaCountry = overview.metadataCountry
    }
  })
  const saveMetadataLocale = () => run(() => api.admin.setMetadataLocale(metaLanguage, metaCountry), tx.admin.saved)

  // Vault PIN: setting or removing it locks all sessions.
  let vaultPin = $state('')
  const saveVaultPin = (pin) => run(async () => { await api.vault.setPin(pin); vaultPin = '' }, tx.admin.saved)

  const saveLanguage = () =>
    run(async () => {
      await api.admin.setLanguage(language)
      onlanguage(language)
    }, tx.admin.saved)

  const changeOwn = (e) => {
    e.preventDefault()
    if (own.next !== own.again) {
      error = tx.passwordsDiffer
      return
    }
    run(async () => {
      await api.changeOwnPassword(own.current, own.next)
      own = { current: '', next: '', again: '' }
    }, tx.admin.passwordChanged)
  }

  const logout = () =>
    run(async () => {
      await api.logout()
      onlogout()
    })

  const locale = $derived(language === 'en' ? 'en-GB' : 'cs-CZ')
  const date = (iso) => (iso ? new Date(iso).toLocaleString(locale, { dateStyle: 'short', timeStyle: 'short' }) : tx.admin.never)
  const bytes = (n) => {
    const units = ['B', 'kB', 'MB', 'GB', 'TB']
    let i = 0
    while (n >= 1024 && i < units.length - 1) {
      n /= 1024
      i++
    }
    return `${n.toLocaleString(locale, { maximumFractionDigits: n < 10 ? 1 : 0 })} ${units[i]}`
  }
  const duration = (s) => {
    const d = Math.floor(s / 86400)
    const h = Math.floor((s % 86400) / 3600)
    const m = Math.floor((s % 3600) / 60)
    return [d && `${d} d`, h && `${h} h`, `${m} min`].filter(Boolean).join(' ')
  }
  const percent = (used, total) => (total ? Math.round((used / total) * 100) : 0)
  // A simplified device description from the User-Agent header (browser and system).
  const deviceName = (ua) => {
    if (!ua) return '—'
    if (!ua.includes('/')) return ua // app device name (e.g. Sony Android TV)
    const browser = /Edg\//.test(ua) ? 'Edge' : /Firefox\//.test(ua) ? 'Firefox' : /Chrome\//.test(ua) ? 'Chrome' : /Safari\//.test(ua) ? 'Safari' : ua.split(/[ /]/)[0]
    const os = /Android/.test(ua) ? 'Android' : /iPhone|iPad/.test(ua) ? 'iOS' : /Windows/.test(ua) ? 'Windows' : /Mac OS X/.test(ua) ? 'macOS' : /Linux/.test(ua) ? 'Linux' : ''
    return os ? `${browser} · ${os}` : browser
  }
  // Labels of folders on one disk: Configuration, Cache, Media: movies, series… (at most 4 media names).
  const diskLabel = (labels) => {
    const parts = labels.filter((l) => !l.startsWith('media:')).map((l) => (l === 'config' ? tx.admin.storageConfig : l === 'cache' ? tx.admin.storageCache : l))
    const media = labels.filter((l) => l.startsWith('media:')).map((l) => l.slice(6))
    if (media.length) parts.push(`${tx.admin.storageMedia}: ${media.slice(0, 4).join(', ')}${media.length > 4 ? ` +${media.length - 4}` : ''}`)
    return parts.join(' · ')
  }
  // The server reports folders on one disk mounted separately one by one – the same size and free space = one disk.
  const mergedDisks = $derived(
    Object.values(
      (overview?.disks ?? []).reduce((acc, d) => {
        const key = `${d.totalBytes}:${d.freeBytes}`
        acc[key] = acc[key] ? { ...acc[key], labels: [...acc[key].labels, ...d.labels] } : { ...d }
        return acc
      }, {}),
    ),
  )
  const initials = (name) => name.split(/\s+/).map((p) => p[0]).join('').slice(0, 2).toUpperCase()

  load()
  if (isAdmin && page === 'activity') loadHistory()
</script>

<div class="adm">
  <header class="adm-top">
    <button class="adm-back" onclick={onhome}><Icon name="back" size={18} /><span>{tx.home.back}</span></button>
    <div class="adm-brand">Lumaframe <span class="adm-pill">{tx.admin.title}</span></div>
    <div class="adm-me">
      <span class="adm-avatar">{initials(user.displayName)}</span>
      <span class="adm-me-text"><strong>{user.displayName}</strong><span>{tx.admin.roles[user.role]}</span></span>
    </div>
  </header>

  <div class="adm-body">
    <aside class="adm-side">
      <nav>
        {#each nav as section}
          <div class="adm-group">{section.group}</div>
          {#each section.items as key}
            <button class="adm-link" class:active={page === key} onclick={() => go(key)}><Icon name={icons[key]} /><span>{tx.admin.pages[key][0]}</span></button>
          {/each}
        {/each}
        <div class="adm-group">{tx.admin.pages.account[0]}</div>
        <button class="adm-link" class:active={page === 'account'} onclick={() => go('account')}><Icon name="account" /><span>{tx.admin.pages.account[0]}</span></button>
        <button class="adm-link" onclick={logout}><Icon name="logout" /><span>{tx.admin.logout}</span></button>
      </nav>
    </aside>

    <main class="adm-main">
      <header class="adm-head">
        <div>
          <h1>{(tx.admin.pages[page] ?? tx.admin.pages.overview)[0]}</h1>
          <p>{(tx.admin.pages[page] ?? tx.admin.pages.overview)[1]}</p>
        </div>
        <div class="adm-actions">
          {#if page === 'overview'}<button class="adm-btn primary" onclick={scanAll} disabled={!libraries.length}><Icon name="scan" size={18} />{tx.admin.scanAll}</button>{/if}
          {#if page === 'libraries'}<button class="adm-btn primary" onclick={() => { adding = true; editing = null }}><Icon name="plus" size={18} />{tx.admin.addLibraryButton.replace('+ ', '')}</button>{/if}
          {#if page === 'users'}<button class="adm-btn primary" onclick={() => (adding = true)}><Icon name="plus" size={18} />{tx.admin.addUser}</button>{/if}
        </div>
      </header>

      {#if page === 'overview' && overview}
        <section class="bento">
          <article class="panel server-panel">
            <div class="server-glow"></div>
            <span class="eyebrow">{tx.admin.serverCard}</span>
            <h2>{overview.name}</h2>
            <div class="chips">
              <span class="chip-s" class:ok={overview.databaseHealthy} class:bad={!overview.databaseHealthy}><Icon name="check" size={14} />{tx.admin.database}</span>
              {#if transcoding}<span class="chip-s" class:ok={!!transcoding.hardwareDevice}><Icon name={transcoding.hardwareDevice ? 'gpu' : 'cpu'} size={14} />{tx.admin.pages.transcoding[0]}: {transcoding.hardwareDevice ? tx.admin.gpu : tx.admin.cpu}</span>{/if}
              <span class="chip-s"><Icon name="clock" size={14} />{tx.admin.uptime} {duration(overview.uptimeSeconds)}</span>
            </div>
            <dl class="kv">
              <dt>{tx.admin.version}</dt><dd>{overview.version}</dd>
              <dt>{tx.admin.users}</dt><dd>{users.length}</dd>
              <dt>{tx.admin.sessions}</dt><dd>{sessions.length}</dd>
              <dt>{tx.admin.processors}</dt><dd>{overview.processors}</dd>
            </dl>
          </article>
          {#each [['movies', 'film', 'violet'], ['series', 'tv', 'blue'], ['episodes', 'episodes', 'cyan'], ['videos', 'video', 'rose']] as [key, icon, tone] (key)}
            <article class="panel stat {tone}">
              <span class="stat-icon"><Icon name={icon} size={22} /></span>
              <strong>{totals[key].toLocaleString(locale)}</strong>
              <span>{tx.admin.counts[key]}</span>
            </article>
          {/each}
        </section>

        <h2 class="sec"><span>{tx.admin.nowPlaying}</span>{#if playing.length}<span class="live"><span></span>{playing.length}</span>{/if}</h2>
        {#if playing.length === 0}
          <div class="panel empty-panel"><Icon name="play" size={28} /><p>{tx.admin.nothingPlaying}</p></div>
        {:else}
          <section class="playing">
            {#each playing as p, i (i)}
              <article class="play-card">
                {#if p.item.backdrop || p.item.image}<div class="play-bg" style="background-image: url('{p.item.backdrop ?? p.item.image}?width=960')"></div>{/if}
                <div class="play-shade"></div>
                <div class="play-content">
                  {#if p.item.image}<img class="play-poster" src="{p.item.image}?width=240" alt="" />{/if}
                  <div class="play-text">
                    <span class="play-device"><Icon name={deviceIcon(p.device)} size={16} />{deviceName(p.device)}</span>
                    <span class="play-kind">{tx.admin.playKinds[p.item.kind] ?? p.item.kind}</span>
                    {#if p.seriesTitle}
                      <strong>{p.seriesTitle}</strong>
                      <span class="play-episode">S{String(p.item.season ?? 0).padStart(2, '0')}E{String(p.item.episode ?? 0).padStart(2, '0')} · {p.item.title}</span>
                    {:else}
                      <strong>{p.item.title}{#if p.item.year} <span class="muted">({p.item.year})</span>{/if}</strong>
                    {/if}
                    <span class="play-user">{p.user}{p.profile ? ` · ${p.profile}` : ''}</span>
                    <span class="method" class:hw={p.hardware} class:direct={p.method === 'direct'}>{methodLabel(p)}</span>
                  </div>
                </div>
                {#if p.durationMs}
                  <div class="play-progress">
                    <div class="bar"><div style="width: {pct(p.positionMs, p.durationMs)}%"></div></div>
                    <span>{clockMs(p.positionMs)} / {clockMs(p.durationMs)}</span>
                  </div>
                {/if}
              </article>
            {/each}
          </section>
        {/if}

        <section class="bento lower">
          <article class="panel">
            <h3 class="panel-title"><Icon name="activity" size={18} />{tx.admin.recentLogins}<button class="more" onclick={() => go('activity')}>›</button></h3>
            {#if activity.length === 0}<p class="muted">{tx.admin.noActivity}</p>{/if}
            <ol class="timeline">
              {#each activity.slice(0, 7) as a}
                <li class:bad={!a.success}><span class="tl-dot"></span><span><strong>{a.username}</strong> · {a.success ? tx.admin.success : tx.admin.failure}</span><time>{date(a.at)}</time></li>
              {/each}
            </ol>
          </article>
          <article class="panel">
            <h3 class="panel-title"><Icon name="disk" size={18} />{tx.admin.storage}</h3>
            {#each mergedDisks as d}
              {@const used = pct(d.totalBytes - d.freeBytes, d.totalBytes)}
              <div class="disk">
                <div class="disk-head"><span>{diskLabel(d.labels)}</span><strong>{used} %</strong></div>
                <div class="bar" class:warn={used > 90}><div style="width: {used}%"></div></div>
                <span class="disk-free">{bytes(d.freeBytes)} {tx.admin.free} {tx.admin.of} {bytes(d.totalBytes)}</span>
              </div>
            {/each}
          </article>
          <article class="panel">
            <h3 class="panel-title"><Icon name="cpu" size={18} />{tx.admin.resources}</h3>
            <div class="rings">
              <div class="ring" style="--p: {memory}">
                <div><strong>{memory} %</strong><span>{tx.admin.memory}</span></div>
              </div>
              <div class="ring" style="--p: {cpu ?? 0}">
                <div><strong>{cpu == null ? '–' : `${cpu} %`}</strong><span>{tx.admin.cpuUse}</span></div>
              </div>
            </div>
            <dl class="res-facts">
              <dt>{tx.admin.memory}</dt>
              <dd>{bytes(overview.memoryUsedBytes)} {tx.admin.of} {bytes(overview.memoryMaxBytes)}{overview.memoryLimited ? '' : ` (${tx.admin.hostRam})`}</dd>
              {#if overview.memoryCacheBytes}<dt>{tx.admin.fileCache}</dt><dd>{bytes(overview.memoryCacheBytes)} <span class="muted">· {tx.admin.reclaimable}</span></dd>{/if}
              {#if overview.hostMemoryTotalBytes}<dt>{tx.admin.hostMemory}</dt><dd>{bytes(overview.hostMemoryUsedBytes)} {tx.admin.of} {bytes(overview.hostMemoryTotalBytes)}</dd>{/if}
              <dt>{tx.admin.processors}</dt>
              <dd>{overview.processors}{#if overview.loadAverage != null} · {tx.admin.load} {num(overview.loadAverage, 2)}{/if}</dd>
              {#if transcoding}<dt>{tx.admin.pages.transcoding[0]}</dt><dd>{transcoding.activeSessions} / {transcoding.maxSessions}</dd>{/if}
              <dt>{tx.admin.heap}</dt>
              <dd>{bytes(overview.heapUsedBytes)} {tx.admin.of} {bytes(overview.heapMaxBytes)}</dd>
            </dl>
          </article>
        </section>
      {:else if page === 'transcoding'}
        {#if transcoding}
          <section class="bento">
            <article class="panel server-panel">
              <div class="server-glow"></div>
              <span class="eyebrow">{tx.admin.acceleration}</span>
              <h2>{transcoding.hardwareDevice ? tx.admin.gpu : tx.admin.cpu}</h2>
              <div class="chips">
                <span class="chip-s" class:ok={transcoding.available} class:bad={!transcoding.available}><Icon name="check" size={14} />FFmpeg</span>
                {#if transcoding.hardwareDevice}<span class="chip-s ok"><Icon name="gpu" size={14} />VAAPI · {transcoding.hardwareDevice}</span>{/if}
              </div>
              <p class="lead">{transcoding.hardwareDevice ? tx.admin.gpuHint : tx.admin.cpuHint}</p>
            </article>
            <article class="panel stat violet">
              <span class="stat-icon"><Icon name="transcoding" size={22} /></span>
              <strong>{transcoding.activeSessions} / {transcoding.maxSessions}</strong>
              <span>{tx.admin.concurrent}</span>
            </article>
          </section>
          <h2 class="sec"><span>{tx.admin.nowPlaying}</span></h2>
          {#if playing.length === 0}<div class="panel empty-panel"><Icon name="play" size={28} /><p>{tx.admin.nothingPlaying}</p></div>{/if}
          <div class="rows">
            {#each playing as p}
              <div class="row-item"><span class="row-icon"><Icon name={deviceIcon(p.device)} /></span><div class="row-main"><strong>{p.item.title}</strong><span>{p.user} · {deviceName(p.device)}</span></div><span class="method" class:hw={p.hardware} class:direct={p.method === 'direct'}>{methodLabel(p)}</span></div>
            {/each}
          </div>
        {/if}
      {:else if page === 'libraries'}
        <div class="rows">
          {#each libraries as l}
            {@const card = cards[l.id]}
            <article class="row-item lib" class:muted-row={!l.supported && !['vod', 'livetv', 'radio'].includes(l.type)}>
              <span class="row-icon big"><Icon name={typeIcons[l.type] ?? 'folder'} size={24} /></span>
              <div class="row-main">
                <strong>{l.name} <span class="tag">{tx.types[l.type]}</span>{#if !l.supported && !['vod', 'livetv', 'radio'].includes(l.type)}<span class="tag bad">{tx.browse.unsupported}</span>{/if}</strong>
                <span class="paths">{#each l.folders as f}<code>{f}</code>{/each}</span>
                {#if l.type === 'vod' || l.type === 'livetv' || l.type === 'radio'}
                  <span class="lib-meta">{l.type === 'vod' ? tx.admin.vodLibraryHelp : l.type === 'radio' ? tx.admin.radioLibraryHelp : tx.admin.liveLibraryHelp}</span>
                {:else if card}
                  <span class="lib-meta">
                    {countsSummary(tx, card.counts) ?? tx.catalog.empty}
                    {#if card.counts.unidentified} · <span class="warn-text">{plural(tx.catalog.unidentified, card.counts.unidentified)}</span>{/if}
                    ·
                    {#if !card.scan}{tx.catalog.neverScanned}
                    {:else if card.scan.state === 'running'}<span class="scan-run">{plural(tx.catalog.scanning, card.scan.filesSeen, tx.locale)}</span>
                    {:else if card.scan.state === 'queued'}{tx.catalog.queued}
                    {:else if card.scan.state === 'failed'}<span class="warn-text">{tx.catalog.failed}: {card.scan.error}</span>
                    {:else}{tx.catalog.lastScan} {date(card.scan.finishedAt)}{/if}
                  </span>
                {/if}
              </div>
              <div class="row-actions">
                {#if confirming === 'lib' + l.id}
                  <span class="confirm-text">{tx.confirmRemove}</span>
                  <button class="adm-btn danger" onclick={() => removeLibrary(l.id)}>{tx.yes}</button>
                  <button class="adm-btn ghost" onclick={() => (confirming = null)}>{tx.no}</button>
                {:else}
                  {#if !['vod', 'livetv', 'radio'].includes(l.type)}
                    <button class="icon-btn" title={tx.catalog.scan} aria-label={tx.catalog.scan} onclick={() => scanLibrary(l.id)}><Icon name="scan" size={18} /></button>
                    <button class="icon-btn" class:spinning={checking === l.id} disabled={checking === l.id} title={tx.health.check} aria-label={tx.health.check} onclick={() => checkHealth(l)}><Icon name="health" size={18} /></button>
                  {/if}
                  <button class="icon-btn" title={tx.admin.edit} aria-label={tx.admin.edit} onclick={() => { editing = l.id; adding = false }}><Icon name="edit" size={18} /></button>
                  <button class="icon-btn danger" title={tx.removeLibrary} aria-label={tx.removeLibrary} onclick={() => (confirming = 'lib' + l.id)}><Icon name="trash" size={18} /></button>
                {/if}
              </div>
            </article>
            {#if checking === l.id}<p class="muted small health-running" role="status"><Icon name="health" size={16} />{tx.health.running}</p>{/if}
            {#if health[l.id]}
            <article class="panel health-panel">
              <h3 class="panel-title"><Icon name="health" size={18} />{tx.health.title.replace('{name}', l.name)}<button class="more" onclick={() => closeHealth(l.id)} aria-label={tx.health.close}><Icon name="close" size={16} /></button></h3>
              <p class="muted small health-when">{tx.health.checkedAt.replace('{time}', date(health[l.id].at))} · {plural(tx.health.problems, Object.values(health[l.id].data.counts).reduce((a, n) => a + n, 0))} <button class="link" onclick={() => checkHealth(l)} disabled={checking === l.id}>{tx.health.again}</button></p>
              {#if Object.keys(health[l.id].data.counts).length === 0}
                <p class="ok-text">{tx.health.ok}</p>
              {:else}
                {#if health[l.id].data.scannedAt}<p class="muted small">{tx.health.basedOn.replace('{date}', date(health[l.id].data.scannedAt))}</p>{/if}
                {#each Object.entries(health[l.id].data.counts) as [code, n]}
                  {@const rows = health[l.id].data.problems.filter((p) => p.code === code)}
                  <details class="health-group">
                    <summary><span class="tag bad">{n}</span> {tx.health.codes[code] ?? code}</summary>
                    <ul>
                      {#each rows as p}
                        <li>
                          {#if p.itemId}<button class="link" onclick={() => openItem(p.itemId)}>{p.title}</button>{/if}
                          <code>{p.path}</code>
                          {#if p.detail}<span class="muted small">{p.detail}</span>{/if}
                        </li>
                      {/each}
                      {#if n > rows.length}<li class="muted small">{tx.health.more.replace('{n}', n - rows.length)}</li>{/if}
                    </ul>
                  </details>
                {/each}
              {/if}
            </article>
            {/if}
          {/each}
        </div>
      {:else if page === 'users'}
        <section class="cards">
          {#each users as u}
            <article class="panel person" class:muted-row={u.disabled}>
              <div class="person-head">
                <span class="adm-avatar big">{initials(u.displayName)}</span>
                <div>
                  <strong>{u.displayName}</strong>
                  <span class="muted small">@{u.username}{#if u.id === user.id} · {tx.admin.you}{/if}</span>
                </div>
                <span class="tag" class:accent={u.role === 'admin'}>{#if u.role === 'admin'}<Icon name="shield" size={13} />{/if}{tx.admin.roles[u.role]}</span>
              </div>
              <dl class="kv small-kv">
                <dt>{tx.admin.lastLogin}</dt><dd>{date(u.lastLoginAt)}</dd>
                <dt>{tx.admin.role}</dt>
                <dd>
                  <select value={u.role} disabled={u.id === user.id} title={u.id === user.id ? tx.admin.selfLocked : undefined} onchange={(e) => changeRole(u, e.currentTarget)}>
                    <option value="admin">{tx.admin.roles.admin}</option>
                    <option value="user">{tx.admin.roles.user}</option>
                  </select>
                </dd>
              </dl>
              {#if u.disabled}<span class="tag bad">{tx.admin.disabled}</span>{/if}
              {#if confirming === 'user' + u.id}
                <div class="inline-confirm"><span>{tx.admin.confirmRemoveUser}</span><button class="adm-btn danger" onclick={() => removeUser(u.id)}>{tx.yes}</button><button class="adm-btn ghost" onclick={() => (confirming = null)}>{tx.no}</button></div>
              {:else if passwordFor === u.id}
                <div class="inline-confirm">
                  <input type="password" bind:value={newPassword} placeholder={tx.admin.newPassword} autocomplete="new-password" minlength="8" />
                  <button class="adm-btn primary" onclick={() => setPassword(u.id)}>{tx.admin.save}</button>
                  <button class="adm-btn ghost" onclick={() => (passwordFor = null)}>{tx.admin.cancel}</button>
                </div>
              {:else}
                <div class="person-actions">
                  {#if u.role !== 'admin'}<button class="adm-btn ghost" class:on={accessFor === u.id} onclick={() => editAccess(u)}><Icon name="libraries" size={16} />{tx.access.edit}</button>{/if}
                  {#if u.id !== user.id}<button class="icon-btn" title={u.disabled ? tx.admin.enable : tx.admin.disable} aria-label={u.disabled ? tx.admin.enable : tx.admin.disable} onclick={() => updateUser(u.id, { disabled: !u.disabled })}><Icon name={u.disabled ? 'unlock' : 'lock'} size={18} /></button>{/if}
                  <button class="icon-btn" title={tx.admin.setPassword} aria-label={tx.admin.setPassword} onclick={() => { passwordFor = u.id; newPassword = '' }}><Icon name="key" size={18} /></button>
                  {#if u.id !== user.id}<button class="icon-btn danger" title={tx.admin.removeUser} aria-label={tx.admin.removeUser} onclick={() => (confirming = 'user' + u.id)}><Icon name="trash" size={18} /></button>{/if}
                </div>
              {/if}
              {#if accessFor === u.id}
                <div class="access-box">
                  <strong>{tx.access.title}</strong>
                  <LibraryAccess {tx} {libraries} bind:access={accessEdit} />
                  <div class="person-actions"><button class="adm-btn ghost" onclick={() => (accessFor = null)}>{tx.admin.cancel}</button><button class="adm-btn primary" onclick={() => saveAccess(u.id)}>{tx.admin.save}</button></div>
                </div>
              {/if}
            </article>
          {/each}
        </section>
        <p class="muted small foot-note">{tx.access.adminAll}</p>
      {:else if page === 'devices'}
        <section class="cards">
          {#each sessions as s}
            <article class="panel device" class:current={s.current}>
              <span class="device-icon"><Icon name={deviceIcon(s.userAgent)} size={26} /></span>
              <div class="device-main">
                <strong>{deviceName(s.userAgent)}</strong>
                <span>{s.displayName} <span class="muted">@{s.username}</span></span>
                <span class="muted small">{s.ip ?? '—'} · {date(s.lastSeenAt)}</span>
                {#if s.device?.report || s.device?.declared}
                  <details class="device-caps">
                    <summary class="small">{tx.admin.deviceCaps.title}{s.device.report?.model ? ' · ' + s.device.report.model : ''}</summary>
                    {#if s.device.declared}
                      <p class="small"><span class="muted">{tx.admin.deviceCaps.video}</span> {s.device.declared.videoCodecs.join(', ') || '—'}
                        {#if s.device.declared.maxWidth} · {s.device.declared.maxWidth >= 3840 ? '4K' : s.device.declared.maxWidth + ' px'}{/if}
                        {#if s.device.declared.hdr} · HDR{/if}{#if s.device.declared.dolbyVision} · Dolby Vision{/if}</p>
                      <p class="small"><span class="muted">{tx.admin.deviceCaps.audio}</span> {s.device.declared.audioCodecs.join(', ') || '—'}</p>
                    {/if}
                    {#if s.device.report}
                      {#if s.device.report.tests.length}
                        <ul class="device-tests">
                          {#each s.device.report.tests as test}
                            <li class:bad={!test.ok}><Icon name={test.ok ? 'check' : 'close'} size={14} /> {test.test}{test.detail ? ' – ' + test.detail : ''}</li>
                          {/each}
                        </ul>
                      {/if}
                      <p class="small muted">
                        {#if s.device.report.maxQuality}{tx.admin.deviceCaps.quality.replace('{q}', s.device.report.maxQuality)} · {/if}
                        {#if s.device.report.maxStreams}{tx.admin.deviceCaps.streams.replace('{n}', s.device.report.maxStreams)} · {/if}
                        {tx.admin.deviceCaps.tested.replace('{at}', date(s.device.report.at))}
                      </p>
                    {:else}
                      <p class="small muted">{tx.admin.deviceCaps.untested}</p>
                    {/if}
                  </details>
                {/if}
              </div>
              {#if s.current}<span class="tag accent">{tx.admin.thisDevice}</span>{/if}
              <button class="adm-btn ghost" onclick={() => revoke(s)}>{tx.admin.revoke}</button>
            </article>
          {/each}
        </section>
      {:else if MEDIA_PAGES[page]}
        <MediaHub {tx} {libraries} bind:section={mediaSection} bind:selection={mediaSelection} onnotice={(m) => (notice = m)} onerror={(m) => (error = m)} />
      {:else if page === 'live'}
        <LiveTvAdmin {tx} onnotice={(m) => (notice = m)} onerror={(m) => (error = m)} />
      {:else if page === 'requests'}
        <MediaRequests {tx} admin onnotice={(m) => (notice = m)} onerror={(m) => (error = m)} />
      {:else if page === 'status'}
        <ServerStatus {tx} onerror={(m) => (error = m)} />
      {:else if page === 'tasks'}
        <ScheduledTasks {tx} onnotice={(m) => (notice = m)} onerror={(m) => (error = m)} />
      {:else if page === 'backup'}
        <Backup {tx} onnotice={(m) => (notice = m)} onerror={(m) => (error = m)} />
      {:else if page === 'display'}
        <DisplayBoards {tx} {libraries} onnotice={(m) => (notice = m)} onerror={(m) => (error = m)} />
      {:else if page === 'webhooks'}
        <Webhooks {tx} onnotice={(m) => (notice = m)} onerror={(m) => (error = m)} />
      {:else if page === 'extensions'}
        <Extensions {tx} {libraries} onnotice={(m) => (notice = m)} onerror={(m) => (error = m)} />
      {:else if page === 'activity'}
        <div class="tabs" role="tablist">
          <button role="tab" aria-selected={activityTab === 'playback'} class:active={activityTab === 'playback'} onclick={() => { activityTab = 'playback'; loadHistory() }}><Icon name="play" size={16} />{tx.admin.historyTab}</button>
          <button role="tab" aria-selected={activityTab === 'logins'} class:active={activityTab === 'logins'} onclick={() => (activityTab = 'logins')}><Icon name="key" size={16} />{tx.admin.loginsTab}</button>
        </div>
        {#if activityTab === 'playback'}
          {#if history.length === 0}<div class="panel empty-panel"><Icon name="play" size={28} /><p>{tx.admin.noHistory}</p></div>{/if}
          <div class="rows">
            {#each history as h (h.id)}
              <article class="row-item hist">
                <span class="row-icon big smooth-{smoothness(h)}"><Icon name={deviceIcon(h.device)} size={24} /></span>
                <div class="row-main">
                  <strong>{h.title}{#if sourceOf(h)}<span class="tag">{sourceOf(h)}</span>{/if}<span class="method" class:hw={h.hardware} class:direct={h.method === 'direct'}>{methodOf(h)}</span></strong>
                  <span>{h.user}{h.profile ? ` · ${h.profile}` : ''} · {deviceName(h.device)} · <code>{h.ip ?? '—'}</code></span>
                  <span class="hist-stats">
                    <span title={tx.admin.histStarted}><Icon name="clock" size={14} />{date(h.startedAt)}</span>
                    <span title={tx.admin.histWatched}><Icon name="play" size={14} />{clockMs(h.watchedMs)} ({clockMs(h.startPositionMs)} → {clockMs(h.positionMs)})</span>
                    <span title={tx.admin.histStartup}>⏱ {seconds(h.startupMs)}</span>
                    <span class="smooth-text-{smoothness(h)}" title={tx.admin.histStalls}>{h.stalls ? tx.admin.histStallsValue.replace('{n}', h.stalls).replace('{t}', seconds(h.stallMs)) : tx.admin.histSmooth}</span>
                    <span title={tx.admin.histBandwidth}>⇣ {mbps(h.bandwidthKbps)}</span>
                    {#if h.droppedFrames}<span title={tx.admin.histDropped}>{plural(tx.admin.histDroppedValue, h.droppedFrames, tx.locale)}</span>{/if}
                  </span>
                  {#if h.error}<span class="warn-text">{tx.error}: {h.error}</span>{/if}
                </div>
              </article>
            {/each}
          </div>
        {:else}
          <article class="panel">
            {#if activity.length === 0}<p class="muted">{tx.admin.noActivity}</p>{/if}
            <ol class="timeline wide">
              {#each activity as a}
                <li class:bad={!a.success}>
                  <span class="tl-dot"></span>
                  <span><strong>{a.username}</strong> · {a.success ? tx.admin.success : tx.admin.failure} <code>{a.ip}</code></span>
                  <time>{date(a.at)}</time>
                </li>
              {/each}
            </ol>
          </article>
        {/if}
      {:else if page === 'settings' && overview}
        <section class="cards two">
          <article class="panel">
            <h3 class="panel-title"><Icon name="globe" size={18} />{tx.admin.serverLanguage}</h3>
            <div class="field-row">
              <select bind:value={language}><option value="cs">Čeština</option><option value="en">English</option></select>
              <button class="adm-btn primary" onclick={saveLanguage}>{tx.admin.save}</button>
            </div>
          </article>
          <article class="panel">
            <h3 class="panel-title"><Icon name="info" size={18} />{tx.admin.metadataTitle}</h3>
            <p class="muted small">{tx.admin.metadataText}</p>
            <div class="field-row">
              <label class="field"><span>{tx.admin.metadataLanguage}</span>
                <select bind:value={metaLanguage}>{#each METADATA_LANGUAGES as code}<option value={code}>{tx.languages[code] ?? code}</option>{/each}</select>
              </label>
              <label class="field"><span>{tx.admin.metadataCountry}</span>
                <select bind:value={metaCountry}>{#each METADATA_COUNTRIES as code}<option value={code}>{tx.countries[code] ?? code}</option>{/each}</select>
              </label>
            </div>
            <div class="row"><button class="adm-btn primary" onclick={saveMetadataLocale}>{tx.admin.save}</button></div>
          </article>
          <article class="panel">
            <h3 class="panel-title"><Icon name="key" size={18} />{tx.vault.title}</h3>
            <p class="muted small">{tx.vault.adminHelp}</p>
            <form class="field-row" onsubmit={(e) => { e.preventDefault(); saveVaultPin(vaultPin) }}>
              <input type="password" inputmode="numeric" pattern="[0-9]{4,8}" maxlength="8" placeholder={tx.vault.pinPlaceholder} bind:value={vaultPin} autocomplete="new-password" required />
              <button class="adm-btn primary">{tx.admin.save}</button>
              <button type="button" class="adm-btn" onclick={() => saveVaultPin('')}>{tx.vault.removePin}</button>
            </form>
          </article>
          <article class="panel">
            <h3 class="panel-title"><Icon name="devices" size={18} />{tx.admin.network}</h3>
            <dl class="kv">
              <dt>{tx.accessPort}</dt><dd><code>{overview.port}</code></dd>
              <dt>{tx.admin.publicUrl}</dt><dd>{#if overview.publicUrl}<code>{overview.publicUrl}</code>{:else}<span class="muted">{tx.admin.notSet}</span>{/if}</dd>
              <dt>{tx.admin.trustedProxies}</dt><dd>{overview.trustedProxies.length ? overview.trustedProxies.join(', ') : tx.admin.notSet}</dd>
            </dl>
            <p class="muted small">{tx.admin.networkNote}</p>
          </article>
        </section>
      {:else if page === 'account'}
        <div class="account-page">
          <Profiles {tx} onerror={(m) => { error = m; notice = '' }} onsaved={() => { error = ''; notice = tx.admin.saved }} />
          <PlaybackPreferences {tx} onerror={(m) => { error = m; notice = '' }} onsaved={() => { error = ''; notice = tx.admin.saved }} />
          <MediaRequests {tx} onnotice={(m) => { error = ''; notice = m }} onerror={(m) => { error = m; notice = '' }} />
          <article class="panel narrow-panel">
            <h3 class="panel-title"><Icon name="key" size={18} />{tx.admin.changePassword}</h3>
            <form class="stack" onsubmit={changeOwn}>
              <label>{tx.admin.currentPassword}<input type="password" bind:value={own.current} autocomplete="current-password" required /></label>
              <label>{tx.admin.newPassword}<input type="password" bind:value={own.next} autocomplete="new-password" minlength="8" required /></label>
              <label>{tx.passwordAgain}<input type="password" bind:value={own.again} autocomplete="new-password" required /></label>
              <button class="adm-btn primary">{tx.admin.changePassword}</button>
            </form>
          </article>
        </div>
      {/if}
    </main>
  </div>

  <!-- Slide-out panel: a new / edited library, a new user -->
  {#if (page === 'libraries' && (adding || editing !== null)) || (page === 'users' && adding)}
    <div class="drawer-shade" onclick={() => { adding = false; editing = null }} role="presentation"></div>
    <aside class="drawer" aria-modal="true" role="dialog">
      <header>
        <h2>{page === 'users' ? tx.admin.addUser : editing !== null ? `${tx.admin.edit}: ${libraries.find((l) => l.id === editing)?.name ?? ''}` : tx.addLibrary}</h2>
        <button class="icon-btn" aria-label={tx.admin.cancel} onclick={() => { adding = false; editing = null }}><Icon name="close" size={18} /></button>
      </header>
      {#if page === 'users'}
        <form class="stack" onsubmit={(e) => { addUser(e); adding = false }}>
          <label>{tx.username}<input bind:value={newUser.username} autocomplete="off" required /></label>
          <label>{tx.displayName}<input bind:value={newUser.displayName} /></label>
          <label>{tx.password}<input type="password" bind:value={newUser.password} autocomplete="new-password" minlength="8" required /></label>
          <label>{tx.admin.role}
            <select bind:value={newUser.role}><option value="user">{tx.admin.roles.user}</option><option value="admin">{tx.admin.roles.admin}</option></select>
          </label>
          <button class="adm-btn primary">{tx.admin.addUser}</button>
        </form>
      {:else if editing !== null}
        <LibraryForm {tx} serverLanguage={overview?.metadataLanguage} loadFolders={api.admin.folders} initial={libraries.find((l) => l.id === editing)} submitLabel={tx.admin.save} onsubmit={saveLibrary(editing)} oncancel={() => (editing = null)} onerror={showError} />
      {:else}
        <LibraryForm {tx} loadFolders={api.admin.folders} submitLabel={tx.addLibrary} onsubmit={addLibrary} oncancel={() => (adding = false)} onerror={showError} />
      {/if}
    </aside>
  {/if}

  {#if error || notice}
    <div class="toast" class:bad={!!error} role={error ? 'alert' : 'status'}>
      <Icon name={error ? 'close' : 'check'} size={18} /><span>{error ? `${tx.error}: ${error}` : notice}</span>
    </div>
  {/if}
</div>
