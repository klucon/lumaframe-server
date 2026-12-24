<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- The audio player bar at the bottom: cover, title and chapter, a slider over the whole title, ±30 s, chapters, speed, sleep timer. -->
<script>
  import { api } from './api.js'
  import Icon from './Icon.svelte'
  import { clock } from './i18n.js'
  import { audio, attachAudio, audioEvents, toggleAudio, skip, chapterStep, seek, setRate, setSleep, stopAudio, toggleShuffle, cycleRepeat } from './audio.svelte.js'

  let { tx } = $props()
  let element = $state(null)
  $effect(() => attachAudio(element))
  const RATES = [0.75, 1, 1.25, 1.5, 1.75, 2]
  const chapter = $derived(audio.chapters[audio.index])
  const music = $derived(audio.mode === 'music')
  const cover = $derived(music ? audio.current?.image : audio.item?.image)
  const link = $derived(music ? (audio.current?.albumId ? `#/item/${audio.current.albumId}` : null) : `#/item/${audio.item?.id}`)
  const endLabel = $derived(music ? tx.audio.sleepTrack : tx.audio.sleepChapter)
  let now = $state(Date.now())
  $effect(() => {
    if (!audio.sleepUntil) return
    const t = setInterval(() => (now = Date.now()), 1000)
    return () => clearInterval(t)
  })
  const sleepLabel = $derived(audio.sleepChapter ? endLabel : audio.sleepUntil ? clock(Math.max(0, audio.sleepUntil - now)) : '')
  // Dimming the screen: black over the whole screen, only audio plays; a tap or a key brings it back.
  let dark = $state(false)
  let hint = $state(false)
  async function darken() {
    dark = true
    hint = true
    setTimeout(() => (hint = false), 3000)
    try {
      if (!document.fullscreenElement) await document.documentElement.requestFullscreen()
    } catch {
      // full screen is not possible (e.g. iPhone) – the black layer is enough
    }
  }
  function lighten() {
    if (!dark) return
    dark = false
    if (document.fullscreenElement) document.exitFullscreen().catch(() => {})
  }
  // Song lyrics: a panel above the bar; synced lyrics highlight and scroll the current line.
  let lyricsOpen = $state(false)
  let lyrics = $state(null) // { fileId, data | null (none), loading }
  const fileId = $derived(music ? chapter?.fileId : null)
  $effect(() => {
    const id = fileId
    if (!lyricsOpen || !id || lyrics?.fileId === id) return
    lyrics = { fileId: id, data: null, loading: true }
    api.lyrics(id).then(
      (data) => { if (lyrics?.fileId === id) lyrics = { fileId: id, data, loading: false } },
      () => { if (lyrics?.fileId === id) lyrics = { fileId: id, data: null, loading: false } },
    )
  })
  const activeLine = $derived(
    lyrics?.data?.synced ? lyrics.data.lines.findLastIndex((l) => l.t <= audio.positionMs) : -1,
  )
  let lyricsBox = $state(null)
  $effect(() => {
    if (activeLine < 0 || !lyricsBox) return
    lyricsBox.querySelector(`[data-line="${activeLine}"]`)?.scrollIntoView({ block: 'center', behavior: 'smooth' })
  })
  const lyricsSource = (s) => (s === 'lrclib' ? 'LRCLIB' : tx.audio.lyricsLocal)

  function sleepChange(e) {
    const v = e.currentTarget.value
    if (v === '') return
    setSleep(v === 'off' ? null : v === 'chapter' ? 'chapter' : Number(v))
    e.currentTarget.value = ''
  }
</script>

<audio bind:this={element} preload="auto" onloadedmetadata={audioEvents.loadedmetadata} ontimeupdate={audioEvents.timeupdate} onplay={audioEvents.play} onpause={audioEvents.pause} onended={audioEvents.ended} onerror={audioEvents.error}></audio>

{#if audio.item}
  <div class="audio-spacer"></div>
  <section class="audio-bar" aria-label={tx.audio.player}>
    <a class="ab-cover" href={link}>
      {#if cover}<img src="{cover}?width=160" alt="" />{:else}<Icon name={music ? 'music' : 'mic'} size={26} />{/if}
    </a>
    <div class="ab-info">
      {#if music}
        <a class="ab-title" href={link}>{chapter?.title}</a>
        <span class="ab-chapter muted small">{[chapter?.creator, `${audio.index + 1}/${audio.chapters.length}`].filter(Boolean).join(' · ')}</span>
      {:else}
        <a class="ab-title" href={link}>{audio.item.title}</a>
        <span class="ab-chapter muted small">{audio.index + 1}/{audio.chapters.length} · {chapter?.title}</span>
      {/if}
    </div>
    <div class="ab-main">
      <div class="ab-buttons">
        {#if music}
          <button class="ab-btn" class:on={audio.shuffle} onclick={toggleShuffle} aria-pressed={audio.shuffle} aria-label={tx.play.shuffle} title={tx.play.shuffle}><Icon name="shuffle" size={18} /></button>
        {/if}
        <button class="ab-btn" onclick={() => chapterStep(-1)} aria-label={music ? tx.audio.previousTrack : tx.audio.previous} title={music ? tx.audio.previousTrack : tx.audio.previous}>⏮</button>
        {#if !music}<button class="ab-btn" onclick={() => skip(-30)} aria-label={tx.audio.back30} title={tx.audio.back30}>−30</button>{/if}
        <button class="ab-btn ab-play" onclick={toggleAudio} aria-label={audio.playing ? tx.audio.pause : tx.audio.play}>{#if audio.playing}❚❚{:else}<Icon name="play" size={22} />{/if}</button>
        {#if !music}<button class="ab-btn" onclick={() => skip(30)} aria-label={tx.audio.forward30} title={tx.audio.forward30}>+30</button>{/if}
        <button class="ab-btn" onclick={() => chapterStep(1)} aria-label={music ? tx.audio.nextTrack : tx.audio.next} title={music ? tx.audio.nextTrack : tx.audio.next}>⏭</button>
        {#if music}
          <button class="ab-btn" class:on={audio.repeat !== 'off'} onclick={cycleRepeat} aria-label={tx.audio.repeat[audio.repeat]} title={tx.audio.repeat[audio.repeat]}><Icon name="repeat" size={18} />{#if audio.repeat === 'one'}<span class="ab-one">1</span>{/if}</button>
        {/if}
      </div>
      <div class="ab-seek">
        <span class="small">{clock(audio.positionMs)}</span>
        <input type="range" min="0" max={audio.totalMs || 1} step="1000" value={audio.positionMs} oninput={(e) => seek(Number(e.currentTarget.value))} aria-label={tx.audio.position} />
        <span class="small">-{clock(Math.max(0, audio.totalMs - audio.positionMs))}</span>
      </div>
    </div>
    <div class="ab-tools">
      {#if !music}
      <select value={audio.rate} onchange={(e) => setRate(Number(e.currentTarget.value))} aria-label={tx.audio.speed} title={tx.audio.speed}>
        {#each RATES as r}<option value={r}>{r.toLocaleString()}×</option>{/each}
      </select>
      {/if}
      <select onchange={sleepChange} aria-label={tx.audio.sleep} title={tx.audio.sleep}>
        <option value="">{sleepLabel ? '☾ ' + sleepLabel : '☾'}</option>
        <option value="chapter">{endLabel}</option>
        {#each [15, 30, 60] as m}<option value={m}>{tx.audio.minutes.replace('{n}', m)}</option>{/each}
        {#if sleepLabel}<option value="off">{tx.audio.sleepOff}</option>{/if}
      </select>
      {#if music}<button class="ab-btn ab-lyrics" class:on={lyricsOpen} onclick={() => (lyricsOpen = !lyricsOpen)} aria-pressed={lyricsOpen} aria-label={tx.audio.lyrics} title={tx.audio.lyrics}>{tx.audio.lyricsShort}</button>{/if}
      <button class="ab-btn" onclick={darken} aria-label={tx.audio.darken} title={tx.audio.darken}><Icon name="screenoff" size={20} /></button>
      <button class="ab-btn" onclick={stopAudio} aria-label={tx.audio.close} title={tx.audio.close}><Icon name="close" size={18} /></button>
    </div>
    {#if audio.error}<p class="error small ab-error">{tx.audio.error}</p>{/if}
  </section>
  {#if music && lyricsOpen}
    <section class="lyrics-panel" aria-label={tx.audio.lyrics}>
      <header><strong>{chapter?.title}</strong><button class="ab-btn" onclick={() => (lyricsOpen = false)} aria-label={tx.audio.close}><Icon name="close" size={16} /></button></header>
      <div class="lyrics-body" bind:this={lyricsBox}>
        {#if !lyrics || lyrics.loading}
          <p class="muted">{tx.audio.lyricsLoading}</p>
        {:else if !lyrics.data}
          <p class="muted">{tx.audio.lyricsNone}</p>
        {:else if lyrics.data.synced}
          {#each lyrics.data.lines as line, i (i)}
            <button class="lyrics-line" class:active={i === activeLine} class:past={i < activeLine} data-line={i} onclick={() => seek(line.t)}>{line.text || '♪'}</button>
          {/each}
        {:else}
          <p class="lyrics-plain">{lyrics.data.text}</p>
        {/if}
      </div>
      {#if lyrics?.data}<p class="muted small lyrics-source">{tx.audio.lyricsSource.replace('{s}', lyricsSource(lyrics.data.source))}</p>{/if}
    </section>
  {/if}
  {#if dark}
    <!-- svelte-ignore a11y_click_events_have_key_events -->
    <div class="blackout" role="button" tabindex="-1" aria-label={tx.audio.lighten} onclick={lighten} ontouchend={(e) => { e.preventDefault(); lighten() }}>
      <p class="blackout-hint" class:show={hint}>{tx.audio.lightenHint}</p>
    </div>
  {/if}
{/if}

<svelte:window onkeydown={lighten} />
<svelte:document onfullscreenchange={() => { if (!document.fullscreenElement) dark = false }} />
