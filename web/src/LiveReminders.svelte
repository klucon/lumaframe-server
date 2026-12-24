<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Live TV → Reminders: upcoming reminders of the profile with cancelling. -->
<script>
  import { api, ApiError } from './api.js'
  import Icon from './Icon.svelte'
  import { reminderKey, remindersChanged } from './reminders.js'

  let { tx, channels } = $props()
  let list = $state(null)
  let error = $state('')
  const byId = $derived(Object.fromEntries((channels ?? []).map((c) => [c.id, c])))
  const locale = () => (tx.locale)
  const day = (iso) => new Date(iso).toLocaleDateString(locale(), { weekday: 'short', day: 'numeric', month: 'numeric' })
  const hm = (iso) => new Date(iso).toLocaleTimeString(locale(), { hour: '2-digit', minute: '2-digit' })

  const load = () =>
    api.live
      .reminders()
      .then((r) => (list = [...r].sort((a, b) => Date.parse(a.start) - Date.parse(b.start))))
      .catch((e) => (error = e instanceof ApiError ? e.message : String(e)))
  load()

  async function cancel(r) {
    error = ''
    try {
      await api.live.forget(r.channelId, r.start)
      list = list.filter((x) => reminderKey(x.channelId, x.start) !== reminderKey(r.channelId, r.start))
      remindersChanged()
    } catch (e) {
      error = e instanceof ApiError ? e.message : String(e)
    }
  }
</script>

{#if error}<p class="error banner">{error}</p>{/if}
{#if list && !list.length}
  <div class="empty"><strong>{tx.live.remindersEmptyTitle}</strong><p class="muted">{tx.live.remindersEmptyText}</p></div>
{:else if list}
  <ul class="live-reminders">
    {#each list as r (reminderKey(r.channelId, r.start))}
      {@const c = byId[r.channelId]}
      {@const airing = Date.parse(r.start) <= Date.now()}
      <li>
        <a class="live-logo" href="#/live/{r.channelId}" title={tx.live.watch}>{#if c?.logo}<img src={c.logo} alt="" loading="lazy" />{:else}<span>{(c?.name ?? '?').slice(0, 2)}</span>{/if}</a>
        <div class="live-reminder-text">
          <strong>{r.title}</strong>
          <span class="muted small">{c?.name ?? tx.live.unknownChannel} · {day(r.start)} {hm(r.start)}–{hm(r.stop)}{#if airing} · {tx.live.nowAiring}{/if}</span>
        </div>
        <button class="button" onclick={() => cancel(r)}><Icon name="bell" size={16} />{tx.live.forget}</button>
      </li>
    {/each}
  </ul>
{/if}
