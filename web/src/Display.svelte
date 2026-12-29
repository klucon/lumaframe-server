<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Display mode: a board on a TV or a browser on the wall – slides play round in full screen; the list of boards without an id. -->
<script>
  import { onDestroy } from 'svelte'
  import { api, ApiError } from './api.js'
  import Icon from './Icon.svelte'

  let { tx, id = null } = $props()
  const t = $derived(tx.display)
  let boards = $state(null)
  let board = $state(null)
  let index = $state(0)
  let photo = $state(0)
  let now = $state(new Date())
  let video = $state(null)
  let error = $state('')
  let paused = $state(false)
  let root = $state()
  const message = (e) => (e instanceof ApiError ? e.message : String(e))
  const slide = $derived(board?.slides.length ? board.slides[index % board.slides.length] : null)
  // photos and memories: several photos per slide, each for a part of the slide time (at least 5 s)
  const perPhoto = $derived(slide ? Math.max(5, Math.floor(slide.seconds / Math.max(1, slide.items.length))) : 15)

  async function load() {
    try {
      // reloads every round: new photos, changed announcements
      board = await api.displayBoard(id)
      error = ''
    } catch (e) {
      error = message(e)
    }
  }
  function next() {
    if (!board?.slides.length || paused) return
    if ((slide?.type === 'photos' || slide?.type === 'memories') && photo + 1 < slide.items.length) {
      photo++
      return
    }
    photo = 0
    index = (index + 1) % board.slides.length
    if (index === 0) load()
  }
  let timer = null
  $effect(() => {
    // restarts the time of the current slide or photo
    void index, void photo, void slide, void paused
    clearTimeout(timer)
    if (!slide || paused) return
    const seconds = slide.type === 'photos' || slide.type === 'memories' ? perPhoto : slide.seconds
    timer = setTimeout(next, seconds * 1000)
  })
  $effect(() => {
    video = null
    const item = slide?.type === 'video' ? slide.items[0] : null
    if (!item) return
    api
      .item(item.id)
      .then((d) => (video = d.files[0] ? { file: d.files[0].id, image: item.backdrop ?? item.image } : null))
      .catch(() => (video = null))
  })
  const clock = setInterval(() => (now = new Date()), 1000)
  onDestroy(() => {
    clearInterval(clock)
    clearTimeout(timer)
  })
  // keeps the screen on while the board plays (where the browser allows it)
  let lock = null
  async function wake() {
    try {
      lock = await navigator.wakeLock?.request('screen')
    } catch {
      lock = null
    }
  }
  onDestroy(() => lock?.release?.())
  // Leaving the board: Esc / Back on the remote (in full screen the first Esc only ends full screen) or the button
  const close = () => {
    if (document.fullscreenElement) document.exitFullscreen()
    location.hash = '#/display'
  }
  let controls = $state(false)
  let hide = null
  function moved() {
    controls = true
    clearTimeout(hide)
    hide = setTimeout(() => (controls = false), 3000)
  }
  onDestroy(() => clearTimeout(hide))
  const fullscreen = () => (document.fullscreenElement ? document.exitFullscreen() : root?.requestFullscreen?.())
  function key(e) {
    if (e.key === 'ArrowRight') {
      photo = 0
      index = (index + 1) % (board?.slides.length || 1)
    } else if (e.key === 'ArrowLeft') {
      photo = 0
      index = (index - 1 + (board?.slides.length || 1)) % (board?.slides.length || 1)
    } else if (e.key === 'Escape' || e.key === 'Backspace' || e.key === 'GoBack' || e.key === 'BrowserBack') {
      e.preventDefault()
      close()
    } else if (e.key === ' ') {
      e.preventDefault()
      paused = !paused
    }
  }

  // svelte-ignore state_referenced_locally
  if (id) {
    load()
    wake()
  } else
    api
      .displayBoards()
      .then((b) => (boards = b))
      .catch((e) => (error = message(e)))
</script>

<svelte:window onkeydown={id ? key : undefined} />

{#if !id}
  <main class="page2">
    <h1>{t.title}</h1>
    <p class="muted">{t.help}</p>
    {#if error}<p class="error banner" role="alert">{error}</p>{/if}
    {#if boards && !boards.length}<p class="muted">{t.none}</p>{/if}
    <ul class="display-list">
      {#each boards ?? [] as b (b.id)}
        <li><a class="panel" href="#/display/{b.id}"><Icon name="image" size={20} /> <strong>{b.name}</strong> <span class="muted small">{t.slides.replace('{n}', b.slides.length)}</span></a></li>
      {/each}
    </ul>
  </main>
{:else}
  <div class="display" class:controls bind:this={root} role="presentation" ondblclick={fullscreen} onmousemove={moved}>
    {#if error && !board}
      <p class="display-empty">{error}</p>
    {:else if board && !board.slides.length}
      <p class="display-empty">{t.empty}</p>
    {:else if slide}
      {#key index + ':' + photo}
        <section class="display-slide {slide.type}">
          {#if slide.type === 'text'}
            <div class="display-text">
              {#if slide.title}<h1>{slide.title}</h1>{/if}
              {#if slide.text}<p>{slide.text}</p>{/if}
            </div>
          {:else if slide.type === 'clock'}
            <div class="display-text display-clock">
              <h1>{now.toLocaleTimeString(tx.locale, { hour: '2-digit', minute: '2-digit' })}</h1>
              <p>{now.toLocaleDateString(tx.locale, { weekday: 'long', day: 'numeric', month: 'long', year: 'numeric' })}</p>
            </div>
          {:else if slide.type === 'video'}
            {#if video}
              <!-- svelte-ignore a11y_media_has_caption -->
              <video src="/api/v1/files/{video.file}/stream" poster={video.image} autoplay muted playsinline onended={next}></video>
            {/if}
            {#if slide.title || slide.items[0]}<p class="display-caption">{slide.title || slide.items[0].title}</p>{/if}
          {:else if slide.items[photo]}
            <img src={slide.items[photo].image} alt={slide.items[photo].title} />
            {#if slide.title || slide.type === 'memories'}<p class="display-caption">{slide.title || t.memories}</p>{/if}
          {/if}
        </section>
      {/key}
    {/if}
    {#if controls}<button class="display-close" type="button" title={t.close} aria-label={t.close} onclick={close}><Icon name="close" size={28} /></button>{/if}
    {#if paused}<span class="display-paused"><Icon name="pause" size={28} /></span>{/if}
  </div>
{/if}
