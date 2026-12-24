<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<script>
  import Icon from './Icon.svelte'
  // The add-on supplies the provider logo in its package; without a logo a generic icon.

  let { local = [], providers = [] } = $props()
</script>

<span class="source-marks">
  {#each [...new Set(local)] as name (name)}
    <span class="source-mark"><Icon name="libraries" size={14} />{name}</span>
  {/each}
  {#each providers as provider (provider.id)}
    <span class="source-mark" class:locked={provider.locked} title={provider.locked && provider.plan ? `${provider.name} ${provider.plan}` : null}>
      {#if provider.logo}<img src={provider.logo} alt="" />
      {:else}<Icon name={provider.icon ?? 'film'} size={14} />{/if}
      {provider.name}{#if provider.locked}<Icon name="lock" size={12} />{/if}
    </span>
  {/each}
</span>

<style>
  .source-marks { display: flex; flex-wrap: wrap; gap: 4px; }
  .source-mark { display: inline-flex; min-width: 0; align-items: center; gap: 4px; border: 1px solid var(--line); border-radius: 6px; padding: 2px 5px; font-size: 11px; }
  .source-mark.locked { opacity: 0.75; border-style: dashed; }
  img { width: 18px; height: 18px; object-fit: contain; border-radius: 3px; }
</style>
