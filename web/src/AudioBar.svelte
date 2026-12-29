<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- The audio player bar at the bottom: cover, title and chapter, a slider over the whole title, ±30 s, chapters, speed, sleep timer. -->
<script>
  import { api } from './api.js'
  import Icon from './Icon.svelte'
  import { clock } from './i18n.js'
  import { audio, attachAudio, audioEvents, toggleAudio, skip, chapterStep, seek, setRate, setSleep, stopAudio, toggleShuffle, cycleRepeat, radioQuality, setRadioQuality, setRadioSource } from './audio.svelte.js'

  let { tx } = $props()
  let element = $state(null)
  $effect(() => attachAudio(element))
  const RATES = [0.75, 1, 1.25, 1.5, 1.75, 2]
  const chapter = $derived(audio.chapters[audio.index])
  const music = $derived(audio.mode === 'music')
  // Internet radio (big test 28. 12.): the station logo, no seeking, previous / next station.
  const radio = $derived(audio.mode === 'radio')
  const cover = $derived(music || radio ? audio.current?.image : audio.item?.image)
  const coverSrc = $derived(radio ? cover : `${cover}?width=160`)
  const link = $derived(
    radio ? `#/library/${audio.item?.libraryId}` : music ? (audio.current?.albumId ? `#/item/${audio.current.albumId}` : null) : `#/item/${audio.item?.id}`,
  )
  const endLabel = $derived(music ? tx.audio.sleepTrack : tx.audio.sleepChapter)
  let now = $state(Date.now())
  $effect(() => {
    if (!audio.sleepUntil) return
    const t = setInterval(() => (now = Date.now()), 1000)
    return () => clearInterval(t)
  })
  // Radio: the song from the stream, the stream format (FLAC · 44,1 kHz, MP3 · 128 kb/s), quality, the last songs.
  const song = $derived(radio ? audio.radio.now?.title : null)
  const format = (codec, bitrate, sampleRate) =>
    [codec?.toUpperCase(), codec === 'flac' && sampleRate ? `${(sampleRate / 1000).toLocaleString()} kHz` : bitrate ? `${bitrate} kb/s` : null]
      .filter(Boolean)
      .join(' · ')
  const streamFormat = $derived(
    radio ? format(audio.radio.now?.codec ?? audio.radio.codec, audio.radio.now?.bitrate ?? audio.radio.bitrate, audio.radio.now?.sampleRate) : '',
  )
  const sources = $derived(radio ? (chapter?.sources ?? []) : [])
  let historyOpen = $state(false)
  let coverFailed = $state(false)
  $effect(() => {
    cover
    coverFailed = false
  })
  const initials = (name) => (name ?? '').split(/\s+/).filter(Boolean).slice(0, 2).map((w) => w[0]).join('').toUpperCase()
  const time = (iso) => new Date(iso).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })
  function copySong(title) {
    navigator.clipboard?.writeText(title).catch(() => {})
  }
  function qualityChange(e) {
    const v = e.currentTarget.value
    if (v === 'best' || v === 'saver') {
      setRadioQuality(v)
      setRadioSource(null)
    } else setRadioSource(Number(v))
  }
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
      {#if cover && !coverFailed}<img src={coverSrc} alt="" onerror={() => (coverFailed = true)} />{:else if radio}<span class="ab-initials">{initials(chapter?.title)}</span>{:else}<Icon name={music || radio ? 'music' : 'mic'} size={26} />{/if}
    </a>
    <div class="ab-info">
      {#if radio}
        <a class="ab-title" href={link} title={song ?? chapter?.title}>{song ?? chapter?.title}</a>
        <span class="ab-chapter muted small">{[song ? chapter?.title : tx.radio.live, streamFormat].filter(Boolean).join(' · ')}</span>
      {:else if music}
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
        <button class="ab-btn" onclick={() => chapterStep(-1)} aria-label={radio ? tx.radio.previous : music ? tx.audio.previousTrack : tx.audio.previous} title={radio ? tx.radio.previous : music ? tx.audio.previousTrack : tx.audio.previous}>⏮</button>
        {#if !music && !radio}<button class="ab-btn" onclick={() => skip(-30)} aria-label={tx.audio.back30} title={tx.audio.back30}>−30</button>{/if}
        <button class="ab-btn ab-play" onclick={toggleAudio} aria-label={audio.playing ? tx.audio.pause : tx.audio.play}>{#if audio.playing}❚❚{:else}<Icon name="play" size={22} />{/if}</button>
        {#if !music && !radio}<button class="ab-btn" onclick={() => skip(30)} aria-label={tx.audio.forward30} title={tx.audio.forward30}>+30</button>{/if}
        <button class="ab-btn" onclick={() => chapterStep(1)} aria-label={radio ? tx.radio.next : music ? tx.audio.nextTrack : tx.audio.next} title={radio ? tx.radio.next : music ? tx.audio.nextTrack : tx.audio.next}>⏭</button>
        {#if music}
          <button class="ab-btn" class:on={audio.repeat !== 'off'} onclick={cycleRepeat} aria-label={tx.audio.repeat[audio.repeat]} title={tx.audio.repeat[audio.repeat]}><Icon name="repeat" size={18} />{#if audio.repeat === 'one'}<span class="ab-one">1</span>{/if}</button>
        {/if}
      </div>
      {#if radio}
        <div class="ab-seek ab-live small"><span class="ab-live-dot" class:on={audio.playing}></span>{audio.playing ? tx.radio.onAir : tx.radio.paused}</div>
      {:else}
        <div class="ab-seek">
          <span class="small">{clock(audio.positionMs)}</span>
          <input type="range" min="0" max={audio.totalMs || 1} step="1000" value={audio.positionMs} oninput={(e) => seek(Number(e.currentTarget.value))} aria-label={tx.audio.position} />
          <span class="small">-{clock(Math.max(0, audio.totalMs - audio.positionMs))}</span>
        </div>
      {/if}
    </div>
    <div class="ab-tools">
      {#if radio}
        <select class="ab-quality" onchange={qualityChange} aria-label={tx.radio.quality} title={tx.radio.quality}>
          <option value="">{tx.radio.qualityShort}</option>
          <option value="best">{radioQuality.value === 'best' ? '✓ ' : ''}{tx.radio.best}</option>
          <option value="saver">{radioQuality.value === 'saver' ? '✓ ' : ''}{tx.radio.saver}</option>
          {#if sources.length > 1}
            {#each sources as s, i}<option value={i}>{audio.radio.source === i ? '▶ ' : ''}{format(s.codec, s.bitrate) || tx.radio.sourceN.replace('{n}', i + 1)}</option>{/each}
          {/if}
        </select>
        <button class="ab-btn ab-lyrics" class:on={historyOpen} onclick={() => (historyOpen = !historyOpen)} aria-pressed={historyOpen} aria-label={tx.radio.history} title={tx.radio.history}><Icon name="list" size={18} /></button>
      {/if}
      {#if !music && !radio}
      <select value={audio.rate} onchange={(e) => setRate(Number(e.currentTarget.value))} aria-label={tx.audio.speed} title={tx.audio.speed}>
        {#each RATES as r}<option value={r}>{r.toLocaleString()}×</option>{/each}
      </select>
      {/if}
      <select onchange={sleepChange} aria-label={tx.audio.sleep} title={tx.audio.sleep}>
        <option value="">{sleepLabel ? '☾ ' + sleepLabel : '☾'}</option>
        {#if !radio}<option value="chapter">{endLabel}</option>{/if}
        {#each [15, 30, 60] as m}<option value={m}>{tx.audio.minutes.replace('{n}', m)}</option>{/each}
        {#if sleepLabel}<option value="off">{tx.audio.sleepOff}</option>{/if}
      </select>
      {#if music}<button class="ab-btn ab-lyrics" class:on={lyricsOpen} onclick={() => (lyricsOpen = !lyricsOpen)} aria-pressed={lyricsOpen} aria-label={tx.audio.lyrics} title={tx.audio.lyrics}>{tx.audio.lyricsShort}</button>{/if}
      <button class="ab-btn" onclick={darken} aria-label={tx.audio.darken} title={tx.audio.darken}><Icon name="screenoff" size={20} /></button>
      <button class="ab-btn" onclick={stopAudio} aria-label={tx.audio.close} title={tx.audio.close}><Icon name="close" size={18} /></button>
    </div>
    {#if audio.error}<p class="error small ab-error">{radio ? tx.radio.error : tx.audio.error}</p>{/if}
  </section>
  {#if radio && historyOpen}
    <section class="lyrics-panel" aria-label={tx.radio.history}>
      <header><strong>{tx.radio.history} · {chapter?.title}</strong><button class="ab-btn" onclick={() => (historyOpen = false)} aria-label={tx.audio.close}><Icon name="close" size={16} /></button></header>
      <div class="lyrics-body">
        {#if !audio.radio.now?.history?.length}
          <p class="muted">{tx.radio.historyNone}</p>
        {:else}
          {#each audio.radio.now.history as h, i (h.at + i)}
            <div class="radio-song" class:active={i === 0}>
              <span class="muted small">{time(h.at)}</span>
              <span class="radio-song-title">{h.title}</span>
              <button class="ab-btn" onclick={() => copySong(h.title)} aria-label={tx.radio.copy} title={tx.radio.copy}><Icon name="copy" size={14} /></button>
            </div>
          {/each}
        {/if}
      </div>
      {#if !audio.radio.direct}<p class="muted small lyrics-source">{tx.radio.noSongs}</p>{/if}
    </section>
  {/if}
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
