<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Live TV → Recordings and Admin → Live TV → Recording: what is recording, what is scheduled, finished recordings and series recordings. -->
<script>
  import { api, ApiError } from './api.js'
  import Icon from './Icon.svelte'
  import { fileSize, groupRecordings, recordingsChanged } from './recordings.js'

  /** [who] = also show who scheduled the recording (admin). */
  let { tx, channels, who = false } = $props()
  const t = $derived(tx.recordings)
  const KEEP = [1, 3, 5, 10, 20]
  const AGES = [1, 3, 7, 14, 30, 60, 90, 180, 365]
  const rule = (r, change) => api.live.setRecordingRule(r.id, { keep: r.keep ?? null, maxAgeDays: r.maxAgeDays ?? null, watchedAgeDays: r.watchedAgeDays ?? null, ...change })
  // Value of an age select: '' = server default (null), 0 = never, N days.
  const age = (v) => (v === '' ? null : Number(v))
  let data = $state(null)
  let error = $state('')
  const byId = $derived(Object.fromEntries((channels ?? []).map((c) => [c.id, c])))
  const groups = $derived(groupRecordings(data?.recordings ?? []))
  const locale = $derived(tx.locale)
  const day = (iso) => new Date(iso).toLocaleDateString(locale, { weekday: 'short', day: 'numeric', month: 'numeric' })
  const hm = (iso) => new Date(iso).toLocaleTimeString(locale, { hour: '2-digit', minute: '2-digit' })
  const detail = (r) => [r.episode, r.subtitle].filter(Boolean).join(' · ')

  const load = () =>
    api.live
      .recordings()
      .then((d) => (data = d))
      .catch((e) => (error = e instanceof ApiError ? e.message : String(e)))
  load()
  $effect(() => {
    const timer = setInterval(() => document.visibilityState === 'visible' && load(), 30000)
    return () => clearInterval(timer)
  })
  async function run(action) {
    error = ''
    try {
      await action()
      recordingsChanged()
    } catch (e) {
      error = e instanceof ApiError ? e.message : String(e)
    }
    await load()
  }
  const remove = (r) => {
    const question = r.status === 'recording' ? t.confirmStop : r.sizeBytes ? t.confirmDelete : null
    if (!question || confirm(question.replace('{title}', () => r.title))) run(() => api.live.deleteRecording(r.id))
  }
  const dropRule = (r) => confirm(t.confirmRule.replace('{title}', () => r.title)) && run(() => api.live.deleteRecordingRule(r.id))
</script>

<svelte:window onlf-recordings={load} />

{#snippet logo(id, name)}
  <span class="live-logo">{#if byId[id]?.logo}<img src={byId[id].logo} alt="" loading="lazy" />{:else}<span>{(name ?? '?').slice(0, 2)}</span>{/if}</span>
{/snippet}
{#snippet by(r)}{#if who && r.userName}{' · ' + t.by.replace('{name}', () => r.userName)}{/if}{/snippet}
{#snippet row(r)}
  <li>
    {@render logo(r.channelId, r.channelName)}
    <div class="live-reminder-text">
      <strong>{r.title}</strong>
      {#if detail(r)}<span class="small">{detail(r)}</span>{/if}
      <span class="muted small">{r.channelName} · {day(r.start)} {hm(r.start)}–{hm(r.stop)}{r.sizeBytes ? ' · ' + fileSize(r.sizeBytes, locale) : ''}{@render by(r)}</span>
      {#if r.status === 'incomplete' || r.status === 'failed'}<span class="rec-warn small">{t.errors[r.error ?? r.status] ?? t.errors.failed}</span>{/if}
      {#if r.conflict}<span class="rec-warn small">{t.conflict}</span>{/if}
    </div>
    {#if r.itemId}<a class="button primary" href="#/play/{r.itemId}"><Icon name="play" size={16} />{t.play}</a>{/if}
    <button class="button" onclick={() => remove(r)}><Icon name={r.status === 'recording' ? 'stop' : r.status === 'scheduled' ? 'close' : 'trash'} size={16} />{r.status === 'recording' ? t.stop : r.status === 'scheduled' ? t.cancel : t.delete}</button>
  </li>
{/snippet}

{#if error}<p class="error banner">{error}</p>{/if}
{#if data && !data.recordings.length && !data.rules.length}
  <div class="empty"><strong>{t.emptyTitle}</strong><p class="muted">{t.emptyText}</p></div>
{:else if data}
  {#each [['running', t.running], ['planned', t.planned], ['finished', t.finished]] as [key, title] (key)}
    {#if groups[key].length}
      <h2 class="rec-head">{#if key === 'running'}<i class="rec-dot"></i>{/if}{title}</h2>
      <ul class="live-reminders">{#each groups[key] as r (r.id)}{@render row(r)}{/each}</ul>
    {/if}
  {/each}
  {#if data.rules.length}
    <h2 class="rec-head">{t.repeated}</h2>
    <ul class="live-reminders">
      {#each data.rules as r (r.id)}
        <li>
          {@render logo(r.channelId, byId[r.channelId]?.name)}
          <div class="live-reminder-text"><strong>{r.title}</strong><span class="muted small">{byId[r.channelId]?.name ?? tx.live.unknownChannel}{@render by(r)}</span></div>
          <label class="small rec-keep">{t.keep}
            <select value={r.keep ?? 0} onchange={(e) => run(() => rule(r, { keep: Number(e.currentTarget.value) || null }))}>
              <option value={0}>{t.keepAll}</option>
              {#each [...new Set([...KEEP, ...(r.keep ? [r.keep] : [])])].sort((a, b) => a - b) as n (n)}<option value={n}>{t.keepLast.replace('{n}', n)}</option>{/each}
            </select>
          </label>
          {#each [['maxAgeDays', t.maxAge], ['watchedAgeDays', t.watchedAge]] as [key, label] (key)}
            <label class="small rec-keep">{label}
              <select value={r[key] ?? ''} onchange={(e) => run(() => rule(r, { [key]: age(e.currentTarget.value) }))}>
                <option value="">{t.ageDefault}</option>
                <option value={0}>{t.ageNever}</option>
                {#each [...new Set([...AGES, ...(r[key] ? [r[key]] : [])])].sort((a, b) => a - b) as n (n)}<option value={n}>{t.ageDays.replace('{n}', n)}</option>{/each}
              </select>
            </label>
          {/each}
          <button class="button" onclick={() => dropRule(r)}><Icon name="close" size={16} />{t.cancel}</button>
        </li>
      {/each}
    </ul>
  {/if}
{/if}
