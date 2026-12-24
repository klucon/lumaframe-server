<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- A full-screen photo viewer: arrows / swiping, Esc closes, space starts a slideshow.
     The browser rotates the original by EXIF itself; a video from the album plays in the player. -->
<script>
  import Icon from './Icon.svelte'
  import { api } from './api.js'

  let { tx, items, index = 0, onclose } = $props()
  // svelte-ignore state_referenced_locally
  let at = $state(index)
  let playing = $state(false)
  let info = $state(null)
  let timer = null
  let touchX = null
  const SLIDE_MS = 5000

  const current = $derived(items[at])
  const go = (step) => (at = (at + step + items.length) % items.length)

  function toggleShow() {
    playing = !playing
  }

  $effect(() => {
    clearInterval(timer)
    if (playing) timer = setInterval(() => go(1), SLIDE_MS)
    return () => clearInterval(timer)
  })

  // Photo data (capture date, camera) from the item detail
  $effect(() => {
    const id = current?.id
    info = null
    if (id && current.kind === 'photo') api.item(id).then((d) => id === current?.id && (info = d.metadata)).catch(() => {})
  })

  function key(e) {
    if (e.key === 'ArrowRight') go(1)
    else if (e.key === 'ArrowLeft') go(-1)
    else if (e.key === 'Escape') onclose()
    else if (e.key === ' ') {
      e.preventDefault()
      toggleShow()
    } else return
    e.stopPropagation()
  }

  const taken = $derived(info?.taken ? new Date(info.taken).toLocaleString(undefined, { dateStyle: 'long', timeStyle: 'short' }) : '')
</script>

<svelte:window onkeydown={key} />

<div
  class="photo-viewer"
  role="dialog"
  aria-modal="true"
  aria-label={current?.title}
  tabindex="-1"
  ontouchstart={(e) => (touchX = e.touches[0].clientX)}
  ontouchend={(e) => {
    const dx = e.changedTouches[0].clientX - (touchX ?? 0)
    if (Math.abs(dx) > 50) go(dx < 0 ? 1 : -1)
    touchX = null
  }}
>
  {#if current}
    {#if current.kind === 'photo'}
      {#key current.id}<img src="/api/v1/items/{current.id}/images/poster" alt={current.title} />{/key}
    {:else}
      <a class="button primary big" href="#/play/{current.id}"><Icon name="play" size={20} />{tx.play.play} · {current.title}</a>
    {/if}
    <div class="photo-bar">
      <span><strong>{current.title}</strong>{#if taken} · {taken}{/if}{#if info?.camera} · {info.camera}{/if}{#if info?.dimensions} · {info.dimensions.replace('x', ' × ')}{/if}</span>
      <span class="muted">{at + 1} / {items.length}</span>
    </div>
  {/if}
  <button class="photo-nav prev glass" aria-label={tx.browse.photoPrev} onclick={() => go(-1)}><Icon name="back" size={24} /></button>
  <button class="photo-nav next glass" aria-label={tx.browse.photoNext} onclick={() => go(1)}><Icon name="back" size={24} /></button>
  <div class="photo-tools">
    <button class="glass" aria-pressed={playing} onclick={toggleShow}><Icon name={playing ? 'screenoff' : 'play'} size={18} />{playing ? tx.browse.stopSlideshow : tx.browse.slideshow}</button>
    <button class="glass" aria-label={tx.browse.closeViewer} onclick={onclose}><Icon name="close" size={20} /></button>
  </div>
</div>

<style>
  .photo-viewer { position: fixed; inset: 0; z-index: 60; background: #05060c; display: grid; place-items: center; }
  .photo-viewer img { max-width: 100vw; max-height: 100vh; object-fit: contain; }
  .photo-bar { position: absolute; left: 0; right: 0; bottom: 0; display: flex; justify-content: space-between; gap: 1rem; padding: 0.8rem 1rem; color: #fff; background: linear-gradient(transparent, rgba(0, 0, 0, 0.7)); font-size: 0.9rem; }
  .photo-nav { position: absolute; top: 50%; transform: translateY(-50%); border-radius: 50%; width: 3rem; height: 3rem; display: grid; place-items: center; padding: 0; }
  .photo-nav.prev { left: 1rem; }
  .photo-nav.next { right: 1rem; }
  .photo-nav.next :global(svg) { transform: rotate(180deg); }
  .photo-tools { position: absolute; top: 1rem; right: 1rem; display: flex; gap: 0.5rem; }
  @media (max-width: 640px) {
    .photo-nav { display: none; }
  }
</style>
