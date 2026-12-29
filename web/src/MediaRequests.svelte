<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Requests for films and series: a member asks (My account), the administrator answers (Admin → Requests). -->
<script>
  import { api } from './api.js'
  import Icon from './Icon.svelte'

  let { tx, admin = false, onerror, onnotice } = $props()
  const t = $derived(tx.requests)
  let list = $state([])
  let form = $state({ kind: 'movie', title: '', year: '', tmdbId: '', note: '' })
  let answers = $state({})

  async function load() {
    try {
      list = await api.requests.list(admin)
    } catch (e) {
      onerror(e.message ?? String(e))
    }
  }
  $effect(() => {
    load()
  })

  async function add(event) {
    event.preventDefault()
    try {
      await api.requests.add({
        kind: form.kind,
        title: form.title,
        year: form.year ? Number(form.year) : null,
        tmdbId: form.tmdbId.trim() || null,
        note: form.note.trim() || null,
      })
      form = { kind: form.kind, title: '', year: '', tmdbId: '', note: '' }
      onnotice?.(t.sent)
      await load()
    } catch (e) {
      onerror(e.message ?? String(e))
    }
  }
  async function withdraw(r) {
    try {
      await api.requests.withdraw(r.id)
      await load()
    } catch (e) {
      onerror(e.message ?? String(e))
    }
  }
  async function answer(r, status) {
    try {
      await api.requests.answer(r.id, status, answers[r.id] ?? r.answer)
      await load()
    } catch (e) {
      onerror(e.message ?? String(e))
    }
  }
  const when = (iso) => new Date(iso).toLocaleDateString(tx.locale, { day: 'numeric', month: 'numeric', year: 'numeric' })
  const statusIcon = { open: 'clock', approved: 'check', rejected: 'close', done: 'play' }
</script>

{#if !admin}
  <article class="panel narrow-panel">
    <h3 class="panel-title"><Icon name="plus" size={18} />{t.ask}</h3>
    <p class="muted small">{t.askHint}</p>
    <form class="stack" onsubmit={add}>
      <label>{t.kind}
        <select bind:value={form.kind}>
          <option value="movie">{t.kinds.movie}</option>
          <option value="series">{t.kinds.series}</option>
        </select>
      </label>
      <label>{t.title}<input bind:value={form.title} maxlength="200" required /></label>
      <label>{t.year}<input type="number" bind:value={form.year} min="1870" max="2100" /></label>
      <label>{t.tmdb}<input bind:value={form.tmdbId} inputmode="numeric" pattern="[0-9]*" maxlength="12" /></label>
      <label>{t.note}<textarea bind:value={form.note} maxlength="1000" rows="2"></textarea></label>
      <button class="adm-btn primary">{t.send}</button>
    </form>
  </article>
{/if}

<article class="panel">
  <h3 class="panel-title"><Icon name="request" size={18} />{admin ? t.all : t.mine}</h3>
  {#if list.length === 0}
    <p class="muted">{t.none}</p>
  {:else}
    <div class="rows">
      {#each list as r (r.id)}
        <div class="row request" data-status={r.status}>
          <Icon name={statusIcon[r.status]} size={18} />
          <div class="grow">
            <strong>{r.title}</strong>{#if r.year} ({r.year}){/if}
            <span class="muted small">· {t.kinds[r.kind]} · {t.statuses[r.status]} · {when(r.createdAt)}{#if admin} · {r.user}{/if}</span>
            {#if r.note}<div class="small">{r.note}</div>{/if}
            {#if r.answer && !admin}<div class="small muted">{t.answer}: {r.answer}</div>{/if}
            {#if admin}
              <div class="request-actions">
                <input class="small" placeholder={t.answerHint} value={answers[r.id] ?? r.answer ?? ''} oninput={(e) => (answers[r.id] = e.currentTarget.value)} maxlength="200" />
                {#each ['approved', 'rejected', 'done'] as s}
                  <button class="adm-btn" class:primary={r.status === s} onclick={() => answer(r, s)}>{t.actions[s]}</button>
                {/each}
              </div>
            {/if}
          </div>
          {#if !admin && r.status === 'open'}<button class="adm-btn" onclick={() => withdraw(r)}>{t.withdraw}</button>{/if}
        </div>
      {/each}
    </div>
  {/if}
</article>

<style>
  .request { align-items: flex-start; gap: 0.75rem; }
  .request[data-status='rejected'] { opacity: 0.6; }
  .grow { flex: 1; min-width: 0; }
  .request-actions { display: flex; flex-wrap: wrap; gap: 0.5rem; margin-top: 0.5rem; }
  .request-actions input { flex: 1; min-width: 12rem; }
</style>
