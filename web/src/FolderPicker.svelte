<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Choosing folders from the server's mounted folders (Docker volumes, disks); shared by the wizard and the admin. -->
<script>
  // single: only one folder is chosen (e.g. the inbox), label: a custom heading instead of "Library folders".
  let { tx, load, selected = $bindable([]), onerror = () => {}, single = false, label = null, help = '' } = $props()
  let browse = $state(null)
  let search = $state('')
  let timer = null

  async function open(path, q = '') {
    try {
      const result = await load(path, q)
      if (q === search.trim() || !q) browse = result
    } catch (e) {
      onerror(e)
    }
  }

  function enter(path) {
    search = ''
    open(path)
  }

  // Searching in a large folder (e.g. 100,000 movies) is sent to the server with a short delay.
  function searchChanged() {
    clearTimeout(timer)
    timer = setTimeout(() => open(browse?.path, search.trim()), 250)
  }

  const fmt = (n) => n.toLocaleString(tx.locale)

  function choose(path) {
    if (single) selected = [path]
    else if (!selected.includes(path)) selected = [...selected, path]
  }

  open(null)
</script>

<div class="field">
  <span class="label">{label ?? tx.libraryFolders}</span>
  {#if help}<p class="muted small">{help}</p>{/if}
  {#if selected.length === 0}<p class="muted small">{tx.noFolderSelected}</p>{/if}
  <ul class="chosen">
    {#each selected as f}
      <li><code>{f}</code><button type="button" class="link" onclick={() => (selected = selected.filter((x) => x !== f))}>{tx.remove}</button></li>
    {/each}
  </ul>
  <div class="browser">
    <div class="browser-head">
      {#if browse?.path}
        <button type="button" class="link" onclick={() => enter(browse.parent)}>↑ {tx.up}</button>
        <code>{browse.path}</code>
        <button type="button" class="small-btn" onclick={() => choose(browse.path)}>{tx.chooseThis}</button>
      {:else}
        <strong>{tx.mountedFolders}</strong><span class="muted small">{tx.mountedHint}</span>
      {/if}
    </div>
    {#if browse?.path && (browse.total > 30 || search)}
      <input class="folder-search" type="search" placeholder={tx.searchFolders} bind:value={search} oninput={searchChanged} aria-label={tx.searchFolders} />
    {/if}
    {#if !browse?.path && browse?.folders.length === 0}<p class="muted small">{tx.noMounts}</p>{/if}
    {#if browse?.path && browse?.folders.length === 0}<p class="muted small">{search ? tx.noMatch : tx.emptyFolder}</p>{/if}
    {#if browse && browse.total > browse.folders.length}
      <p class="muted small">{tx.shownOf.replace('{shown}', fmt(browse.folders.length)).replace('{total}', fmt(browse.total))}</p>
    {/if}
    <ul class="folders">
      {#each browse?.folders ?? [] as f}
        <li>
          <button type="button" class="folder" disabled={!f.readable} onclick={() => enter(f.path)}>📁 {browse?.path ? f.name : f.path}</button>
          {#if f.readable}<button type="button" class="small-btn" onclick={() => choose(f.path)}>{tx.choose}</button>{:else}<span class="muted small">{tx.notReadable}</span>{/if}
        </li>
      {/each}
    </ul>
  </div>
</div>
