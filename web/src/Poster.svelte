<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- An item card: a poster (2:3) or a thumbnail (16:9), title and subtitle; without an image initials on a coloured background. -->
<script>
  import { imageSrc } from './vod.js'
  let { menu = true, href, title, subtitle = '', image = null, wide = false, width = 320, dim = false, badge = null, onclick = null, square = false, round = false, contain = false, disabled = false, sources } = $props()
  let failed = $state(false)
  // Big test 27. 12. (like Emby): ⋯ on a title opens the same menu as right click or a long press (ContextMenu).
  const menuItem = $derived(menu && href ? /^#\/(item|play)\/\d+/.test(href) : false)
  function openMenu(e) {
    e.preventDefault()
    e.stopPropagation()
    const card = e.currentTarget.closest('.poster-wrap')?.querySelector('a.poster')
    const box = e.currentTarget.getBoundingClientRect()
    window.dispatchEvent(new CustomEvent('lf-menu', { detail: { el: card, x: box.left, y: box.bottom + 4 } }))
  }
  const initials = $derived(title.split(/\s+/).filter(Boolean).map((p) => p[0]).join('').slice(0, 2).toUpperCase())
  // A stable colour by the title, so cards without an image can be told apart.
  const hue = $derived([...title].reduce((h, ch) => (h * 31 + ch.charCodeAt(0)) % 360, 7))
</script>

{#snippet content()}
  <span class="poster-art" style="--hue: {hue}">
    {#if badge}<span class="q-badge" class:uhd={badge.startsWith('4K') || badge.startsWith('8K')}>{badge}</span>{/if}
    {#if image && !failed}
      {#if contain}
        <!-- a square cover in a wide card: a blurred background and the whole cover in the middle -->
        <img class="poster-blur" src={imageSrc(image, 160)} alt="" loading="lazy" decoding="async" referrerpolicy="no-referrer" />
        <img class="poster-contain" src={imageSrc(image, width)} alt="" loading="lazy" decoding="async" referrerpolicy="no-referrer" onerror={() => (failed = true)} />
      {:else}
        <img src={imageSrc(image, width)} alt="" loading="lazy" decoding="async" referrerpolicy="no-referrer" onerror={() => (failed = true)} />
      {/if}
    {:else}
      <span class="poster-initials" aria-hidden="true">{initials}</span>
    {/if}
  </span>
  <span class="poster-title">{title}</span>
  {#if subtitle}<span class="poster-sub muted small">{subtitle}</span>{/if}
  {@render sources?.()}
{/snippet}

{#if href && menuItem}
  <div class="poster-wrap">
    <a class="poster" class:wide class:square class:round class:dim {href} onclick={onclick ? (e) => { e.preventDefault(); onclick() } : null}>
      {@render content()}
    </a>
    <button class="poster-more" type="button" aria-label={title + ' – ⋯'} title="⋯" onclick={openMenu}><svg viewBox="0 0 24 24" width="18" height="18" aria-hidden="true"><circle cx="5" cy="12" r="2" fill="currentColor" /><circle cx="12" cy="12" r="2" fill="currentColor" /><circle cx="19" cy="12" r="2" fill="currentColor" /></svg></button>
  </div>
{:else if href}
  <a class="poster" class:wide class:square class:round class:dim {href} onclick={onclick ? (e) => { e.preventDefault(); onclick() } : null}>
    {@render content()}
  </a>
{:else}
  <button class="poster" class:wide class:square class:round class:dim type="button" {disabled} {onclick}>
    {@render content()}
  </button>
{/if}
