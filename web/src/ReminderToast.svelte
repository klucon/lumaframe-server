<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- A notification of a reminded programme: 5 minutes before the start – in the Lumaframe window and as a browser notification.
     My evening: while live TV is open, the start switches to the channel by itself; closing the notification stays. -->
<script>
  import { api } from './api.js'
  import Icon from './Icon.svelte'
  import { reminderKey } from './reminders.js'

  let { tx } = $props()
  const AHEAD_MS = 5 * 60000
  const STORE = 'lf-reminded'
  let reminders = []
  let shown = $state([])
  let channels = {}
  const seen = () => {
    try {
      return new Set(JSON.parse(localStorage.getItem(STORE) ?? '[]'))
    } catch {
      return new Set()
    }
  }
  // Memory even without storage: otherwise with blocked localStorage the same reminder would be added over and over.
  const remembered = new Set()
  const remember = (key) => {
    remembered.add(key)
    try {
      localStorage.setItem(STORE, JSON.stringify([...seen(), key].slice(-200)))
    } catch {}
  }
  async function load() {
    try {
      reminders = await api.live.reminders()
      if (reminders.length && !Object.keys(channels).length) channels = Object.fromEntries((await api.live.channels()).map((c) => [c.id, c]))
    } catch {
      reminders = []
    }
    check()
  }
  function check() {
    const now = Date.now()
    const done = seen()
    for (const s of shown) {
      if (!s.r.autoSwitch || Date.parse(s.r.start) > now) continue
      close(s.key)
      if (location.hash.startsWith('#/live/') && location.hash !== '#/live/' + s.r.channelId) location.hash = '#/live/' + s.r.channelId
    }
    for (const r of reminders) {
      const key = reminderKey(r.channelId, r.start)
      const start = Date.parse(r.start)
      if (done.has(key) || remembered.has(key) || start - now > AHEAD_MS || Date.parse(r.stop) < now) continue
      remember(key)
      const channel = channels[r.channelId]
      shown = [...shown, { key, r, channel }]
      if ('Notification' in window && Notification.permission === 'granted') {
        const n = new Notification(r.title, { body: (channel?.name ?? '') + ' · ' + when(r), tag: key })
        n.onclick = () => {
          window.focus()
          location.hash = '#/live/' + r.channelId
        }
      }
    }
  }
  const when = (r) => {
    const min = Math.round((Date.parse(r.start) - Date.now()) / 60000)
    return min > 0 ? tx.live.startsIn.replace('{n}', min) : tx.live.startsNow
  }
  const close = (key) => (shown = shown.filter((s) => s.key !== key))
  load()
  $effect(() => {
    const t = setInterval(check, 5000)
    const reload = setInterval(load, 10 * 60000)
    const changed = () => load()
    window.addEventListener('lf-reminders', changed)
    return () => {
      clearInterval(t)
      clearInterval(reload)
      window.removeEventListener('lf-reminders', changed)
    }
  })
</script>

{#if shown.length}
  <div class="reminder-toasts" role="status" aria-live="polite">
    {#each shown as s (s.key)}
      <div class="reminder-toast panel">
        <Icon name="bell" size={20} />
        <div>
          <small class="muted">{s.r.autoSwitch ? tx.live.eveningTitle : tx.live.reminderTitle} · {s.channel?.name ?? ''} · {when(s.r)}</small>
          <strong>{s.r.title}</strong>
        </div>
        <a class="button primary" href="#/live/{s.r.channelId}" onclick={() => close(s.key)}>{tx.live.watchLive}</a>
        <button class="icon-btn" aria-label={tx.live.close} onclick={() => close(s.key)}><Icon name="close" size={16} /></button>
      </div>
    {/each}
  </div>
{/if}
