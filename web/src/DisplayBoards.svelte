<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Admin → Advanced → Display boards: slides for a TV or a browser on the wall at home, in an office or a club room. -->
<script>
  import { api } from './api.js'
  import Icon from './Icon.svelte'

  let { tx, libraries = [], onnotice, onerror } = $props()
  const t = $derived(tx.admin.display)
  const types = ['text', 'photos', 'memories', 'clock', 'video']
  const photoLibraries = $derived(libraries.filter((l) => l.type === 'photos'))
  let boards = $state(null)
  let form = $state(null)
  let busy = $state(false)
  const message = (e) => e.message ?? String(e)

  async function load() {
    try {
      boards = await api.displayBoards()
    } catch (e) {
      onerror(message(e))
      boards = boards ?? []
    }
  }
  load()

  const blank = (type) => ({ type, title: '', text: '', libraryId: photoLibraries[0]?.id ?? null, itemId: null, count: 20, seconds: null })
  const add = () => (form = { id: null, name: '', seconds: 15, slides: [blank('clock'), blank('photos')] })
  const edit = (b) => (form = { id: b.id, name: b.name, seconds: b.seconds, slides: b.slides.map((s) => ({ ...blank(s.type), ...s, title: s.title ?? '', text: s.text ?? '' })) })
  function move(i, by) {
    const slides = [...form.slides]
    const [s] = slides.splice(i, 1)
    slides.splice(i + by, 0, s)
    form.slides = slides
  }
  const sourceOk = (s) => (s.type === 'photos' || s.type === 'memories' ? s.libraryId != null : s.type === 'video' ? Number(s.itemId) > 0 : true)
  const valid = $derived(form && form.name.trim() && form.seconds >= 5 && form.seconds <= 3600 && form.slides.every(sourceOk))

  async function save() {
    busy = true
    const slides = form.slides.map((s) => ({
      type: s.type,
      title: s.title.trim() || null,
      text: s.type === 'text' ? s.text.trim() || null : null,
      libraryId: s.type === 'photos' || s.type === 'memories' ? Number(s.libraryId) : null,
      itemId: s.type === 'video' ? Number(s.itemId) : null,
      count: s.type === 'photos' || s.type === 'memories' ? Number(s.count) || 20 : null,
      seconds: s.seconds ? Number(s.seconds) : null,
    }))
    const body = { name: form.name.trim(), seconds: Number(form.seconds), slides }
    try {
      if (form.id == null) await api.admin.createDisplayBoard(body)
      else await api.admin.updateDisplayBoard(form.id, body)
      onnotice(tx.admin.saved)
      form = null
      await load()
    } catch (e) {
      onerror(message(e))
    } finally {
      busy = false
    }
  }
  async function remove(b) {
    if (!confirm(t.deleteConfirm.replace('{name}', b.name))) return
    try {
      await api.admin.deleteDisplayBoard(b.id)
      onnotice(t.deleted)
      await load()
    } catch (e) {
      onerror(message(e))
    }
  }
  const link = (b) => `${location.origin}${location.pathname}#/display/${b.id}`
</script>

<p class="muted">{t.help}</p>
{#if boards === null}
  <p class="muted">{tx.browse.loading}</p>
{:else}
  {#if !form}<button class="adm-btn primary" onclick={add}><Icon name="plus" size={18} />{t.add}</button>{/if}
  {#if form}
    <section class="panel webhook-form">
      <h3>{form.id == null ? t.add : t.edit}</h3>
      <label class="field"><span>{t.name}</span><input bind:value={form.name} maxlength="80" placeholder={t.namePlaceholder} /></label>
      <label class="field"><span>{t.seconds}</span><input type="number" min="5" max="3600" bind:value={form.seconds} /></label>
      <ol class="display-slides">
        {#each form.slides as s, i (i)}
          <li class="panel">
            <div class="display-slide-head">
              <select bind:value={s.type} aria-label={t.type}>
                {#each types as type (type)}<option value={type}>{t.types[type]}</option>{/each}
              </select>
              <button class="icon-btn" disabled={i === 0} onclick={() => move(i, -1)} aria-label={t.up}><Icon name="chevron-up" size={18} /></button>
              <button class="icon-btn" disabled={i === form.slides.length - 1} onclick={() => move(i, 1)} aria-label={t.down}><Icon name="chevron-down" size={18} /></button>
              <button class="icon-btn" onclick={() => (form.slides = form.slides.filter((_, n) => n !== i))} aria-label={t.remove}><Icon name="trash" size={18} /></button>
            </div>
            {#if s.type !== 'clock'}<label class="field"><span>{t.slideTitle}</span><input bind:value={s.title} maxlength="200" /></label>{/if}
            {#if s.type === 'text'}
              <label class="field"><span>{t.text}</span><textarea bind:value={s.text} maxlength="2000" rows="3"></textarea></label>
            {:else if s.type === 'photos' || s.type === 'memories'}
              {#if photoLibraries.length}
                <label class="field"><span>{t.library}</span><select bind:value={s.libraryId}>{#each photoLibraries as l (l.id)}<option value={l.id}>{l.name}</option>{/each}</select></label>
                <label class="field"><span>{t.count}</span><input type="number" min="1" max="100" bind:value={s.count} /></label>
              {:else}<p class="muted small">{t.noPhotoLibrary}</p>{/if}
            {:else if s.type === 'video'}
              <label class="field"><span>{t.itemId}</span><input type="number" min="1" bind:value={s.itemId} /></label>
              <p class="muted small">{t.itemHelp}</p>
            {/if}
            <label class="field"><span>{t.slideSeconds}</span><input type="number" min="5" max="3600" bind:value={s.seconds} placeholder={String(form.seconds)} /></label>
          </li>
        {/each}
      </ol>
      {#if form.slides.length < 50}<button class="adm-btn ghost" onclick={() => (form.slides = [...form.slides, blank('text')])}><Icon name="plus" size={16} />{t.addSlide}</button>{/if}
      <div class="task-edit">
        <button class="adm-btn ghost" onclick={() => (form = null)}>{t.cancel}</button>
        <button class="adm-btn primary" disabled={!valid || busy} onclick={save}><Icon name="check" size={18} />{tx.admin.save}</button>
      </div>
    </section>
  {/if}
  {#if !boards.length}
    <p class="muted">{t.empty}</p>
  {:else}
    <section class="task-list">
      {#each boards as b (b.id)}
        <article class="panel task">
          <header class="task-head">
            <div>
              <strong>{b.name}</strong>
              <p class="muted small">{b.slides.map((s) => t.types[s.type] ?? s.type).join(' · ') || t.noSlides}</p>
              <p class="muted small webhook-url">{link(b)}</p>
            </div>
          </header>
          <div class="task-edit">
            <a class="adm-btn ghost" href="#/display/{b.id}"><Icon name="play" size={16} />{t.open}</a>
            <button class="adm-btn ghost" onclick={() => edit(b)}><Icon name="edit" size={16} />{t.edit}</button>
            <button class="adm-btn ghost danger" onclick={() => remove(b)}><Icon name="trash" size={16} />{t.delete}</button>
          </div>
        </article>
      {/each}
    </section>
  {/if}
{/if}
