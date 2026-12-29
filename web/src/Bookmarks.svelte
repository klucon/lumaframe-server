<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Scene bookmarks of a title: own places with a picture and a note; added in the player (More → Bookmark).
     A book (readFile): bookmarks of the reader, the link opens the reader at the place. -->
<script>
  import { api } from './api.js'
  import { clock } from './i18n.js'
  import Icon from './Icon.svelte'

  let { tx, itemId, readFile = null } = $props()
  const href = (b) => (readFile ? `#/read/${itemId}?file=${b.fileId ?? readFile}&t=${b.positionMs}` : `#/play/${itemId}?t=${b.positionMs}${b.fileId ? `&file=${b.fileId}` : ''}`)
  const t = $derived(tx.bookmarks)
  let list = $state([])
  let editing = $state(null)
  let error = $state('')

  // svelte-ignore state_referenced_locally
  api.itemBookmarks(itemId).then((b) => (list = b)).catch(() => (list = []))

  async function saveNote(b) {
    try {
      await api.setBookmarkNote(b.id, editing.note)
      b.note = editing.note.trim()
      editing = null
    } catch (e) {
      error = e.message ?? String(e)
    }
  }
  async function remove(b) {
    try {
      await api.deleteBookmark(b.id)
      list = list.filter((x) => x.id !== b.id)
    } catch (e) {
      error = e.message ?? String(e)
    }
  }
</script>

{#if list.length}
  <section class="chapters">
    <h2 class="section-title">{t.title}</h2>
    {#if error}<p class="error">{error}</p>{/if}
    <ul class="bookmark-list">
      {#each list as b (b.id)}
        <li class="panel">
          <a class="bookmark-shot" href={href(b)} aria-label={readFile ? tx.reader.readHere : `${tx.play.play}: ${clock(b.positionMs)}`}>
            {#if b.preview}<img src={b.preview} alt="" loading="lazy" />{:else}<Icon name="bookmark" size={28} />{/if}
            <span class="bookmark-time">{readFile ? tx.reader.readHere : clock(b.positionMs)}</span>
          </a>
          {#if editing?.id === b.id}
            <form class="bookmark-note" onsubmit={(e) => { e.preventDefault(); saveNote(b) }}>
              <input bind:value={editing.note} maxlength="200" placeholder={t.note} aria-label={t.note} />
              <button class="small-btn primary">{tx.admin.save}</button>
            </form>
          {:else}
            <p class="small">{b.note || ''}</p>
            <div class="bookmark-tools">
              <button class="link-btn small" onclick={() => (editing = { id: b.id, note: b.note })}>{t.edit}</button>
              <button class="link-btn small" onclick={() => remove(b)}>{t.remove}</button>
            </div>
          {/if}
        </li>
      {/each}
    </ul>
  </section>
{/if}
