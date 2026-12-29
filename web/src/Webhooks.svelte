<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Admin → Advanced → Webhooks: server events for Home Assistant, n8n and other systems, signed with a secret. -->
<script>
  import { api } from './api.js'
  import Icon from './Icon.svelte'

  let { tx, onnotice, onerror } = $props()
  const t = $derived(tx.admin.webhooks)
  let data = $state(null)
  // The form: null = closed, id null = a new target.
  let form = $state(null)
  let shown = $state({})
  let busy = $state(false)
  const message = (e) => e.message ?? String(e)

  async function load() {
    try {
      data = await api.admin.webhooks()
    } catch (e) {
      onerror(message(e))
      data = data ?? { webhooks: [], events: [] }
    }
  }
  load()

  const add = () => (form = { id: null, name: '', url: '', events: new Set(['playback.started', 'playback.paused', 'playback.resumed', 'playback.stopped']), enabled: true })
  const edit = (h) => (form = { id: h.id, name: h.name, url: h.url, events: new Set(h.events), enabled: h.enabled })
  function toggle(event) {
    const next = new Set(form.events)
    if (next.has(event)) next.delete(event)
    else next.add(event)
    form.events = next
  }
  const valid = $derived(form && form.name.trim() && /^https?:\/\/\S+$/.test(form.url.trim()) && form.events.size > 0)

  async function save() {
    busy = true
    const body = { name: form.name.trim(), url: form.url.trim(), events: [...form.events], enabled: form.enabled }
    try {
      if (form.id == null) await api.admin.createWebhook(body)
      else await api.admin.updateWebhook(form.id, body)
      onnotice(tx.admin.saved)
      form = null
      await load()
    } catch (e) {
      onerror(message(e))
    } finally {
      busy = false
    }
  }
  async function remove(h) {
    if (!confirm(t.deleteConfirm.replace('{name}', h.name))) return
    try {
      await api.admin.deleteWebhook(h.id)
      onnotice(t.deleted)
      await load()
    } catch (e) {
      onerror(message(e))
    }
  }
  async function test(h) {
    try {
      const r = await api.admin.testWebhook(h.id)
      if (r.ok) onnotice(t.testOk.replace('{status}', r.status))
      else onerror(t.testFailed.replace('{error}', r.error ?? ''))
      await load()
    } catch (e) {
      onerror(message(e))
    }
  }
  async function rotate(h) {
    if (!confirm(t.rotateConfirm)) return
    try {
      await api.admin.rotateWebhookSecret(h.id)
      shown[h.id] = true
      onnotice(t.rotated)
      await load()
    } catch (e) {
      onerror(message(e))
    }
  }
  async function copy(text) {
    try {
      await navigator.clipboard.writeText(text)
      onnotice(t.copied)
    } catch {
      onerror(t.copyFailed)
    }
  }
  const when = (iso) => (iso ? new Date(iso).toLocaleString(tx.locale, { day: 'numeric', month: 'numeric', hour: '2-digit', minute: '2-digit' }) : '')
  const eventName = (e) => t.events[e] ?? e
</script>

<p class="muted">{t.help}</p>
<details class="panel webhook-help">
  <summary>{t.howTitle}</summary>
  <p class="small">{t.how}</p>
  <pre class="small">{`POST <URL>
Content-Type: application/json
X-Lumaframe-Event: playback.started
X-Lumaframe-Timestamp: 1767000000
X-Lumaframe-Signature: sha256=HMAC_SHA256(secret, "<timestamp>.<body>")

{"event": "playback.started", "id": "…", "timestamp": "…", "server": "…",
 "data": {"user": "…", "profile": "…", "device": "…", "item": {"id": 1, "kind": "movie", "title": "…"}, "positionMs": 0, "durationMs": 0}}`}</pre>
</details>

{#if data === null}
  <p class="muted">{tx.browse.loading}</p>
{:else}
  {#if !form}<button class="adm-btn primary" onclick={add}><Icon name="plus" size={18} />{t.add}</button>{/if}
  {#if form}
    <section class="panel webhook-form">
      <h3>{form.id == null ? t.add : t.edit}</h3>
      <label class="field"><span>{t.name}</span><input bind:value={form.name} maxlength="80" placeholder="Home Assistant" /></label>
      <label class="field"><span>{t.url}</span><input bind:value={form.url} type="url" placeholder="http://homeassistant.local:8123/api/webhook/lumaframe" /></label>
      <fieldset class="webhook-events">
        <legend>{t.eventsLabel}</legend>
        {#each data.events as e (e)}
          <label class="check"><input type="checkbox" checked={form.events.has(e)} onchange={() => toggle(e)} /> {eventName(e)}</label>
        {/each}
      </fieldset>
      <label class="check"><input type="checkbox" bind:checked={form.enabled} /> {t.enabled}</label>
      <div class="task-edit">
        <button class="adm-btn ghost" onclick={() => (form = null)}>{t.cancel}</button>
        <button class="adm-btn primary" disabled={!valid || busy} onclick={save}><Icon name="check" size={18} />{tx.admin.save}</button>
      </div>
    </section>
  {/if}
  {#if !data.webhooks.length}
    <p class="muted">{t.empty}</p>
  {:else}
    <section class="task-list">
      {#each data.webhooks as h (h.id)}
        <article class="panel task">
          <header class="task-head">
            <div>
              <strong>{h.name}</strong>{#if !h.enabled}<span class="tag">{t.off}</span>{/if}
              <p class="muted small webhook-url">{h.url}</p>
            </div>
          </header>
          <p class="small">{h.events.map(eventName).join(' · ')}</p>
          <dl class="task-facts">
            <div><dt>{t.last}</dt><dd>
              {#if !h.lastAt}<span class="muted">{t.never}</span>
              {:else if h.lastError}<span class="task-bad">{when(h.lastAt)} · {h.lastError}</span>
              {:else}{when(h.lastAt)} · HTTP {h.lastStatus}{/if}
            </dd></div>
            <div><dt>{t.secret}</dt><dd class="webhook-secret">
              {#if shown[h.id]}<code>{h.secret}</code>{:else}<code>••••••••</code>{/if}
              <button class="link-btn small" onclick={() => (shown[h.id] = !shown[h.id])}>{shown[h.id] ? t.hide : t.show}</button>
              <button class="link-btn small" onclick={() => copy(h.secret)}>{t.copy}</button>
            </dd></div>
          </dl>
          <div class="task-edit">
            <button class="adm-btn ghost" onclick={() => test(h)}><Icon name="send" size={16} />{t.test}</button>
            <button class="adm-btn ghost" onclick={() => edit(h)}><Icon name="edit" size={16} />{t.edit}</button>
            <button class="adm-btn ghost" onclick={() => rotate(h)}><Icon name="key" size={16} />{t.rotate}</button>
            <button class="adm-btn ghost danger" onclick={() => remove(h)}><Icon name="trash" size={16} />{t.delete}</button>
          </div>
        </article>
      {/each}
    </section>
  {/if}
{/if}
