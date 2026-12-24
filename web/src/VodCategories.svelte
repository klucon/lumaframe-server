<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<script>
  // Choosing the add-on video-on-demand categories: only enabled ones go to the catalog and search.
  import { api } from './api.js'

  let { addon, tx } = $props()
  let list = $state(null)
  let failed = $state(false)
  let search = $state('')
  let saved = $state(false)

  $effect(() => {
    const id = addon.id
    list = null
    failed = false
    api.vod.categories(id).then((r) => (list = r), () => (failed = true))
  })

  const fold = (s) => s.normalize('NFD').replace(/\p{M}+/gu, '').toLowerCase()
  const shown = $derived((list ?? []).filter((c) => !search || fold(c.name).includes(fold(search))))
  const groups = $derived(
    [['movie', tx.extensions.vodCategories.movies], ['show', tx.extensions.vodCategories.shows], [null, tx.extensions.vodCategories.other]]
      .map(([kind, title]) => ({ kind, title, items: shown.filter((c) => (kind ? c.kind === kind : c.kind !== 'movie' && c.kind !== 'show')) }))
      .filter((g) => g.items.length),
  )
  const enabledCount = $derived((list ?? []).filter((c) => c.enabled).length)

  async function save() {
    await api.vod.saveCategories(addon.id, list.filter((c) => c.enabled).map((c) => c.id))
    saved = true
    setTimeout(() => (saved = false), 2500)
  }
  function toggle(c) {
    c.enabled = !c.enabled
    save()
  }
  function setShown(on) {
    for (const c of shown) c.enabled = on
    save()
  }
</script>

<p class="muted small">{tx.extensions.vodCategories.help}</p>
{#if failed}
  <p class="muted">{tx.extensions.vodCategories.none}</p>
{:else if list === null}
  <p class="muted">…</p>
{:else if !list.length}
  <p class="muted">{tx.extensions.vodCategories.none}</p>
{:else}
  <div class="live-admin-row">
    <input type="search" placeholder={tx.extensions.vodCategories.filter} bind:value={search} />
    <button class="adm-btn ghost" onclick={() => setShown(true)}>{tx.extensions.vodCategories.selectShown}</button>
    <button class="adm-btn ghost" onclick={() => setShown(false)}>{tx.extensions.vodCategories.clearShown}</button>
    <span class="muted small live-admin-count">{tx.extensions.vodCategories.count.replace('{on}', enabledCount).replace('{n}', list.length)}{#if saved} · <span class="ok-text">{tx.extensions.vodCategories.saved}</span>{/if}</span>
  </div>
  {#each groups as g (g.kind)}
    <h3 class="ext-subtitle">{g.title} <span class="muted small">({g.items.length})</span></h3>
    <ul class="live-admin-list vod-cats">
      {#each g.items as c (c.id)}
        <li class:off={!c.enabled}>
          <label class="check"><input type="checkbox" checked={c.enabled} onchange={() => toggle(c)} />{c.name}</label>
        </li>
      {/each}
    </ul>
  {/each}
{/if}
