<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Admin → Server → Server status: disks, tasks, add-ons, playback and events in one place. -->
<script>
  import { api } from './api.js'
  import { eventText } from './i18n.js'
  import Icon from './Icon.svelte'

  let { tx, onerror } = $props()
  const t = $derived(tx.admin.status)
  const locale = $derived(tx.locale)
  const LOW_SPACE = 0.1

  let overview = $state(null)
  let tasks = $state([])
  let addons = $state([])
  let playing = $state([])
  let events = $state([])
  let kind = $state('')

  const when = (iso) => (iso ? new Date(iso).toLocaleString(locale, { day: 'numeric', month: 'numeric', hour: '2-digit', minute: '2-digit' }) : '–')
  function bytes(n) {
    const units = ['B', 'kB', 'MB', 'GB', 'TB']
    let i = 0
    while (n >= 1024 && i < units.length - 1) {
      n /= 1024
      i++
    }
    return `${n.toLocaleString(locale, { maximumFractionDigits: n < 10 ? 1 : 0 })} ${units[i]}`
  }
  const taskName = (key) => tx.admin.tasks.names[key]?.[0] ?? key

  async function load() {
    try {
      ;[overview, tasks, addons, playing] = await Promise.all([api.admin.overview(), api.admin.tasks(), api.admin.extensions(), api.admin.playing()])
    } catch (e) {
      onerror(e.message ?? String(e))
    }
  }
  async function loadEvents() {
    try {
      events = await api.admin.events(kind || undefined)
    } catch (e) {
      onerror(e.message ?? String(e))
    }
  }
  $effect(() => {
    load()
    const timer = setInterval(load, 15000)
    return () => clearInterval(timer)
  })
  $effect(() => {
    kind
    loadEvents()
  })

  const running = $derived(tasks.filter((x) => x.running))
  const upcoming = $derived(tasks.filter((x) => x.enabled && !x.running && x.nextRun).sort((a, b) => Date.parse(a.nextRun) - Date.parse(b.nextRun)).slice(0, 5))
  const failedTasks = $derived(tasks.filter((x) => x.lastOk === false))
  const addonErrors = $derived(addons.filter((a) => a.enabled && a.lastError).sort((a, b) => Date.parse(b.lastError.at) - Date.parse(a.lastError.at)))
</script>

{#if overview?.update}
  <p class="panel status-update" role="status">
    <Icon name="download" size={18} /> {t.update.replace('{version}', overview.update.version)}
    <a href={overview.update.url} target="_blank" rel="noopener noreferrer">{t.updateNotes}</a>
  </p>
{/if}

<div class="status-grid">
  <article class="panel">
    <h3><Icon name="disk" size={18} /> {t.disks}</h3>
    {#if overview}
      <ul class="status-list">
        {#each overview.disks as d (d.labels.join())}
          {@const low = d.totalBytes > 0 && d.freeBytes / d.totalBytes < LOW_SPACE}
          <li class:warn={low}>
            <span>{d.labels.join(', ')}</span>
            <span>{t.free.replace('{free}', bytes(d.freeBytes)).replace('{total}', bytes(d.totalBytes))}{#if low} · <strong class="warn-text">{t.lowSpace}</strong>{/if}</span>
          </li>
        {/each}
      </ul>
    {/if}
  </article>

  <article class="panel">
    <h3><Icon name="clock" size={18} /> {t.tasks}</h3>
    <ul class="status-list">
      {#each running as x (x.key)}<li><span>{taskName(x.key)}</span><span class="ok-text">{t.running}{#if x.progressTotal} {x.progressDone}/{x.progressTotal}{/if}</span></li>{/each}
      {#each failedTasks as x (x.key)}<li class="warn"><span>{taskName(x.key)}</span><span class="warn-text">{t.failed} {when(x.lastEnd)}</span></li>{/each}
      {#each upcoming as x (x.key)}<li><span>{taskName(x.key)}</span><span class="muted">{t.next} {when(x.nextRun)}</span></li>{/each}
      {#if !running.length && !upcoming.length && !failedTasks.length}<li class="muted">{t.noTasks}</li>{/if}
    </ul>
  </article>

  <article class="panel">
    <h3><Icon name="plug" size={18} /> {t.addons}</h3>
    <ul class="status-list">
      {#each addonErrors as a (a.id)}
        <li class="warn"><span>{a.name}</span><span><span class="warn-text">{eventText(tx, a.lastError)}</span> <span class="muted">{when(a.lastError.at)}</span></span></li>
      {:else}
        <li class="muted">{t.addonsOk.replace('{n}', addons.filter((a) => a.enabled).length)}</li>
      {/each}
    </ul>
  </article>

  <article class="panel">
    <h3><Icon name="play" size={18} /> {t.playing}</h3>
    <ul class="status-list">
      {#each playing as p, i (i)}
        <li><span>{p.user}{p.profile ? ` · ${p.profile}` : ''}</span><span class="muted">{p.seriesTitle ? p.seriesTitle + ' – ' : ''}{p.item.title}</span></li>
      {:else}
        <li class="muted">{tx.admin.nothingPlaying}</li>
      {/each}
    </ul>
  </article>
</div>

<h2 class="sec"><span>{t.events}</span></h2>
<div class="chips">
  {#each ['', 'server', 'addon', 'scan', 'login', 'playback'] as k (k)}
    <button class="chip" class:active={kind === k} onclick={() => (kind = k)}>{t.kinds[k || 'all']}</button>
  {/each}
</div>
<ul class="status-list status-events">
  {#each events as e, i (i)}
    <li class:warn={e.level === 'error'}>
      <span class="muted">{when(e.at)}</span>
      <span class="chip-s">{t.kinds[e.kind]}</span>
      <span class:warn-text={e.level === 'error'}>{eventText(tx, e)}</span>
    </li>
  {:else}
    <li class="muted">{t.noEvents}</li>
  {/each}
</ul>
