<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Saving a library listing as a smart collection: the library, kind, genre and sorting from the listing + further filters. -->
<script>
  import { api, ApiError } from './api.js'

  let { tx, library, kind = '', genre = '', sort = 'title', onclose } = $props()
  const t = $derived(tx.collections)
  // svelte-ignore state_referenced_locally
  let form = $state({ name: '', unwatched: false, yearFrom: '', yearTo: '', maxMinutes: '', addedDays: '', pinned: true })
  let error = $state('')
  let saved = $state(null)
  const num = (v) => (v === '' || v === null || Number.isNaN(Number(v)) ? null : Number(v))

  async function save(e) {
    e.preventDefault()
    error = ''
    try {
      const filter = {
        libraryId: library.id,
        kinds: kind ? [kind] : null,
        genres: genre ? [genre] : null,
        yearFrom: num(form.yearFrom),
        yearTo: num(form.yearTo),
        unwatched: form.unwatched,
        maxMinutes: num(form.maxMinutes),
        addedDays: num(form.addedDays),
        sort,
      }
      saved = await api.collections.create({ name: form.name.trim(), filter, pinned: form.pinned })
    } catch (err) {
      error = err instanceof ApiError ? err.message : String(err)
    }
  }
</script>

<div class="modal-backdrop" role="presentation" onclick={(e) => e.target === e.currentTarget && onclose()}>
  <form class="modal panel collection-form" onsubmit={save}>
    <h2>{t.saveTitle}</h2>
    {#if saved}
      <p>{t.saved} <a href="#/collection/{saved.id}">{saved.name}</a></p>
      <div class="actions"><button type="button" class="glass" onclick={onclose}>{t.close}</button></div>
    {:else}
      <p class="muted small">{t.basedOn.replace('{library}', library.name)}{genre ? ' · ' + genre : ''}</p>
      <label>{t.name}<input bind:value={form.name} required maxlength="100" /></label>
      <label class="check"><input type="checkbox" bind:checked={form.unwatched} />{t.unwatched}</label>
      <div class="collection-row">
        <label>{t.yearFrom}<input type="number" min="1800" max="2100" bind:value={form.yearFrom} /></label>
        <label>{t.yearTo}<input type="number" min="1800" max="2100" bind:value={form.yearTo} /></label>
      </div>
      <div class="collection-row">
        <label>{t.maxMinutes}<input type="number" min="1" max="1000" bind:value={form.maxMinutes} /></label>
        <label>{t.addedDays}<input type="number" min="1" max="3650" bind:value={form.addedDays} /></label>
      </div>
      <label class="check"><input type="checkbox" bind:checked={form.pinned} />{t.pinHome}</label>
      {#if error}<p class="error" role="alert">{error}</p>{/if}
      <div class="actions">
        <button type="button" class="glass" onclick={onclose}>{t.cancel}</button>
        <button class="primary">{t.save}</button>
      </div>
    {/if}
  </form>
</div>
