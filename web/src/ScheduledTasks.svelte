<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Admin → Advanced → Scheduled tasks: schedule (interval / daily / cron), enabling, Run now, history. -->
<script>
  import { api } from './api.js'
  import { eventText } from './i18n.js'
  import Icon from './Icon.svelte'

  let { tx, onnotice, onerror } = $props()
  const t = $derived(tx.admin.tasks)
  const lastText = (task) => eventText(tx, { message: task.lastMessage, code: task.lastCode, params: task.lastParams })
  let tasks = $state(null)
  let edit = $state({})
  let open = $state(null)
  let now = $state(Date.now())
  $effect(() => {
    const tick = setInterval(() => (now = Date.now()), 1000)
    return () => clearInterval(tick)
  })
  const locale = $derived(tx.locale)
  const when = (iso) => (iso ? new Date(iso).toLocaleString(locale, { day: 'numeric', month: 'numeric', hour: '2-digit', minute: '2-digit' }) : '–')
  const seconds = (a, b) => Math.max(0, Math.round((Date.parse(b) - Date.parse(a)) / 1000))
  const duration = (s) => (s < 60 ? `${s} s` : s < 3600 ? `${Math.round(s / 60)} min` : `${(s / 3600).toFixed(1)} h`)

  // The schedule as a form: every:<min> → an interval in hours/minutes, daily:HH:MM → a time, cron:… → an expression.
  function form(schedule) {
    const [kind, value] = [schedule.slice(0, schedule.indexOf(':')), schedule.slice(schedule.indexOf(':') + 1)]
    const minutes = kind === 'every' ? Number(value) : 360
    return {
      kind,
      amount: minutes % 60 === 0 ? minutes / 60 : minutes,
      unit: minutes % 60 === 0 ? 'h' : 'min',
      time: kind === 'daily' ? value : '03:00',
      cron: kind === 'cron' ? value : '0 3 * * *',
    }
  }
  const scheduleOf = (f) => (f.kind === 'every' ? `every:${Math.round(Number(f.amount) * (f.unit === 'h' ? 60 : 1))}` : f.kind === 'daily' ? `daily:${f.time}` : `cron:${f.cron.trim()}`)
  function describe(schedule) {
    const f = form(schedule)
    if (f.kind === 'every') return t.everyText.replace('{n}', f.amount).replace('{u}', f.unit === 'h' ? t.hours : t.minutes)
    if (f.kind === 'daily') return t.dailyText.replace('{t}', f.time)
    return t.cronText.replace('{c}', f.cron)
  }

  async function load() {
    try {
      tasks = await api.admin.tasks()
      for (const task of tasks) if (!edit[task.key]) edit[task.key] = { enabled: task.enabled, days: task.days, ...form(task.schedule) }
    } catch (e) {
      onerror(e.message ?? String(e))
      tasks = tasks ?? []
    }
  }
  load()

  // Maintenance window: demanding tasks start only in it.
  let windowForm = $state(null)
  let windowSaved = $state.raw(null)
  async function loadWindow() {
    try {
      const w = await api.admin.maintenanceWindow()
      windowSaved = w
      windowForm = { on: w.start != null, start: w.start ?? '01:00', end: w.end ?? '06:00', offline: w.offline }
    } catch (e) {
      onerror(e.message ?? String(e))
    }
  }
  loadWindow()
  const windowChanged = $derived(
    windowForm && windowSaved && (windowForm.on !== (windowSaved.start != null) || windowForm.offline !== windowSaved.offline || (windowForm.on && (windowForm.start !== windowSaved.start || windowForm.end !== windowSaved.end))),
  )
  async function saveWindow() {
    try {
      await api.admin.setMaintenanceWindow(windowForm.on ? { start: windowForm.start, end: windowForm.end, offline: windowForm.offline } : { offline: false })
      onnotice(tx.admin.saved)
      await Promise.all([loadWindow(), load()])
    } catch (e) {
      onerror(e.message ?? String(e))
    }
  }
  $effect(() => {
    const timer = setInterval(() => {
      if (tasks?.some((x) => x.running)) load()
    }, 2000)
    return () => clearInterval(timer)
  })

  async function save(task) {
    const f = edit[task.key]
    try {
      await api.admin.setTask(task.key, { enabled: f.enabled, schedule: scheduleOf(f), ...(task.days === null ? {} : { days: Number(f.days) }) })
      onnotice(tx.admin.saved)
      await load()
      // The form from the stored values – without an intermediate null state on which the template would crash.
      const fresh = tasks?.find((x) => x.key === task.key)
      if (fresh) edit[task.key] = { enabled: fresh.enabled, days: fresh.days, ...form(fresh.schedule) }
    } catch (e) {
      onerror(e.message ?? String(e))
    }
  }
  async function run(task) {
    try {
      await api.admin.runTask(task.key)
      onnotice(t.runStarted)
      await load()
    } catch (e) {
      onerror(e.message ?? String(e))
    }
  }
  const reset = (task) => (edit[task.key] = { enabled: edit[task.key].enabled, days: task.defaultDays, ...form(task.defaultSchedule) })
  const changed = (task) => {
    const f = edit[task.key]
    return f && (f.enabled !== task.enabled || scheduleOf(f) !== task.schedule || Number(f.days ?? 0) !== (task.days ?? 0))
  }
</script>

{#if tasks === null}
  <p class="muted">{t.loading}</p>
{:else}
  {#if windowForm}
    <section class="panel task maint-window">
      <header class="task-head">
        <div>
          <strong>{t.window}</strong>
          <p class="muted small">{t.windowHelp}</p>
        </div>
        <label class="task-switch"><input type="checkbox" bind:checked={windowForm.on} /><span>{windowForm.on ? t.on : t.off}</span></label>
      </header>
      {#if windowForm.on}
        <div class="task-edit">
          <label>{t.windowFrom} <input type="time" bind:value={windowForm.start} /></label>
          <label>{t.windowTo} <input type="time" bind:value={windowForm.end} /></label>
        </div>
        <label class="check"><input type="checkbox" bind:checked={windowForm.offline} /> {t.windowOffline}</label>
      {/if}
      <div class="task-edit"><button class="adm-btn primary" disabled={!windowChanged || (windowForm.on && windowForm.start === windowForm.end)} onclick={saveWindow}>{tx.admin.save}</button></div>
    </section>
  {/if}
  <section class="task-list">
    {#each tasks as task (task.key)}
      {@const f = edit[task.key]}
      <article class="panel task">
        <header class="task-head">
          <div>
            <strong>{t.names[task.key]?.[0] ?? task.key}</strong>
            {#if task.heavy}<span class="tag" title={t.heavyHint}>{t.heavy}</span>{/if}
            <p class="muted small">{t.names[task.key]?.[1] ?? ''}</p>
          </div>
          <label class="task-switch"><input type="checkbox" bind:checked={f.enabled} /><span>{f.enabled ? t.on : t.off}</span></label>
        </header>
        {#if task.running}
          {@const pct = task.progressTotal ? Math.round((task.progressDone / task.progressTotal) * 100) : null}
          <div class="task-progress" role="progressbar" aria-valuemin="0" aria-valuemax="100" aria-valuenow={pct ?? undefined}>
            <div class="task-bar" class:indeterminate={pct === null}><span style={pct === null ? '' : `width: ${pct}%`}></span></div>
            <span class="muted small">{pct === null ? t.runningFor.replace('{t}', duration(seconds(task.lastStart, new Date(now).toISOString()))) : t.progress.replace('{d}', task.progressDone).replace('{n}', task.progressTotal).replace('{p}', pct)}</span>
          </div>
        {/if}
        <dl class="task-facts">
          <div><dt>{t.schedule}</dt><dd>{describe(task.schedule)}</dd></div>
          <div><dt>{t.last}</dt><dd>
            {#if task.running}<span class="tag accent">{t.running}</span>
            {:else if task.lastStart}{when(task.lastStart)}{#if task.lastEnd} · {duration(seconds(task.lastStart, task.lastEnd))}{/if}
              {#if task.lastOk === false}<span class="task-bad"> · {t.failed}{#if task.lastMessage}: {lastText(task)}{/if}</span>{:else if task.lastMessage}<span class="muted"> · {lastText(task)}</span>{/if}
            {:else}<span class="muted">{t.never}</span>{/if}
          </dd></div>
          <div><dt>{t.next}</dt><dd>{#if task.waiting}{t.waiting}{:else}{task.enabled ? when(task.nextRun) : t.off}{/if}</dd></div>
        </dl>
        {#if task.days !== null}
          <label class="task-edit task-days"><span>{t.idleDays}</span><input type="number" min="1" max="365" bind:value={f.days} /><span>{t.days}</span></label>
        {/if}
        <div class="task-edit">
          <select bind:value={f.kind} aria-label={t.schedule}>
            <option value="every">{t.every}</option>
            <option value="daily">{t.daily}</option>
            <option value="cron">{t.cron}</option>
          </select>
          {#if f.kind === 'every'}
            <input type="number" min="1" bind:value={f.amount} aria-label={t.every} />
            <select bind:value={f.unit} aria-label={t.unit}><option value="h">{t.hours}</option><option value="min">{t.minutes}</option></select>
          {:else if f.kind === 'daily'}
            <input type="time" bind:value={f.time} aria-label={t.daily} />
          {:else}
            <input class="task-cron" type="text" spellcheck="false" bind:value={f.cron} placeholder="0 3 * * *" aria-label={t.cron} />
          {/if}
          <button class="adm-btn primary" disabled={!changed(task)} onclick={() => save(task)}><Icon name="check" size={16} />{tx.admin.save ?? t.save}</button>
          <button class="adm-btn ghost" onclick={() => reset(task)} title={describe(task.defaultSchedule)}>{t.default}</button>
          <button class="adm-btn" disabled={task.running} onclick={() => run(task)}><Icon name="play" size={16} />{t.runNow}</button>
          {#if task.history.length}<button class="adm-btn ghost" aria-expanded={open === task.key} onclick={() => (open = open === task.key ? null : task.key)}><Icon name="clock" size={16} />{t.history}</button>{/if}
        </div>
        {#if f.kind === 'cron'}<p class="muted small">{t.cronHelp}</p>{/if}
        {#if open === task.key}
          <table class="task-history">
            <thead><tr><th>{t.started}</th><th>{t.duration}</th><th>{t.result}</th></tr></thead>
            <tbody>
              {#each task.history as r (r.start)}
                <tr><td>{when(r.start)}</td><td>{duration(seconds(r.start, r.end))}</td><td class:task-bad={!r.ok}>{r.ok ? 'OK' : t.failed}{#if r.message} · {eventText(tx, r)}{/if}</td></tr>
              {/each}
            </tbody>
          </table>
        {/if}
      </article>
    {/each}
  </section>
{/if}
