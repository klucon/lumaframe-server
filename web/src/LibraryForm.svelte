<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- The library form: adding (wizard, admin) and editing (admin). -->
<script>
  import FolderPicker from './FolderPicker.svelte'
  import { TYPES, SUPPORTED, ADDON_TYPES, METADATA_LANGUAGES } from './types.js'

  let { tx, loadFolders, initial = null, submitLabel, onsubmit, oncancel = null, onerror = () => {}, serverLanguage = null } = $props()
  // The form starts from the values of the edited library and then lives on its own (intentionally only the initial value).
  // svelte-ignore state_referenced_locally
  let name = $state(initial?.name ?? '')
  // svelte-ignore state_referenced_locally
  let type = $state(initial?.type ?? 'movies')
  // svelte-ignore state_referenced_locally
  let folders = $state(initial ? [...initial.folders] : [])
  // The library metadata language: empty = by the server; only when editing in the admin.
  // svelte-ignore state_referenced_locally
  let metadataLanguage = $state(initial?.metadataLanguage ?? '')
  // The "inbox" folder: only movies, series and mixed libraries; sent only on change.
  // svelte-ignore state_referenced_locally
  let inbox = $state(initial?.inbox ? [initial.inbox] : [])
  const inboxAllowed = $derived(['movies', 'shows', 'mixed'].includes(type))
  // Vault: sent only on change.
  // svelte-ignore state_referenced_locally
  let vault = $state(initial?.vault ?? false)

  // VOD: a library without folders, content from add-ons; the type cannot be swapped with a library with folders.
  const addonBacked = $derived(ADDON_TYPES.includes(type))
  const types = $derived(initial ? TYPES.filter((t) => ADDON_TYPES.includes(t) === ADDON_TYPES.includes(initial.type)) : TYPES)
  async function submit(e) {
    e.preventDefault()
    const sent = addonBacked ? [] : folders
    const inboxNow = inboxAllowed ? (inbox[0] ?? '') : ''
    const inboxChange = initial && inboxNow !== (initial.inbox ?? '') ? { inbox: inboxNow } : {}
    const vaultChange = initial && vault !== (initial.vault ?? false) ? { vault } : {}
    const ok = await onsubmit(initial ? { name, type, folders: sent, metadataLanguage, ...inboxChange, ...vaultChange } : { name, type, folders: sent })
    if (ok && !initial) {
      name = ''
      folders = []
    }
  }
</script>

<form onsubmit={submit}>
  <label>{tx.libraryName}<input bind:value={name} required /></label>
  <label>{tx.libraryType}
    <select bind:value={type}>{#each types as code}<option value={code}>{SUPPORTED.includes(code) || ADDON_TYPES.includes(code) ? tx.types[code] : tx.browse.unsupportedOption.replace('{type}', tx.types[code])}</option>{/each}</select>
  </label>
  {#if initial && !addonBacked}
    <label>{tx.admin.metadataLanguage}
      <select bind:value={metadataLanguage}>
        <option value="">{tx.admin.byServer}{serverLanguage ? ` (${tx.languages[serverLanguage] ?? serverLanguage})` : ''}</option>
        {#each METADATA_LANGUAGES as code}<option value={code}>{tx.languages[code] ?? code}</option>{/each}
      </select>
    </label>
  {/if}
  {#if addonBacked}
    <p class="muted small">{type === 'livetv' ? tx.admin.liveLibraryHelp : type === 'radio' ? tx.admin.radioLibraryHelp : tx.admin.vodLibraryHelp}</p>
  {:else}
    <FolderPicker {tx} load={loadFolders} bind:selected={folders} {onerror} />
    {#if initial && inboxAllowed}
      <FolderPicker {tx} load={loadFolders} bind:selected={inbox} {onerror} single label={tx.admin.inbox} help={tx.admin.inboxHelp} />
    {/if}
  {/if}
  {#if initial}
    <label class="check"><input type="checkbox" bind:checked={vault} /> {tx.vault.library}</label>
    <p class="muted small">{tx.vault.libraryHelp}</p>
  {/if}
  <div class="row">
    {#if oncancel}<button type="button" onclick={oncancel}>{tx.admin.cancel}</button>{/if}
    <button class="primary" disabled={folders.length === 0 && !addonBacked}>{submitLabel}</button>
  </div>
</form>
