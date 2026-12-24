<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- The Media manager: first Titles (by library, matching and identification),
     then Proposals with all actions – renaming from the nightly Media check, check findings and writing NFO files and images. -->
<script>
  import Icon from './Icon.svelte'
  import MediaProposals from './MediaProposals.svelte'
  import MediaManager from './MediaManager.svelte'

  let { tx, libraries = [], section = $bindable('titles'), selection = $bindable({ library: null, filter: 'all' }), onnotice, onerror } = $props()
  const t = $derived(tx.mediaHub)
  // From a check finding to Titles (identifying a specific title).
  const go = () => (section = 'titles')
</script>

<div class="tabs mh-sections" role="tablist" aria-label={t.sections}>
  <button role="tab" aria-selected={section === 'titles'} class:active={section === 'titles'} onclick={() => (section = 'titles')}><Icon name="film" size={16} />{t.tabs.titles}</button>
  <button role="tab" aria-selected={section === 'proposals'} class:active={section === 'proposals'} onclick={() => (section = 'proposals')}><Icon name="check" size={16} />{t.tabs.proposals}</button>
</div>

{#if section === 'titles'}
  <MediaManager {tx} {libraries} view="identify" bind:selection ongo={go} {onnotice} {onerror} />
{:else}
  <MediaProposals {tx} {libraries} {onnotice} {onerror} />
{/if}
