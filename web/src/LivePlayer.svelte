<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- The live TV player: HLS from the server (the server remuxes the provider stream), switching channels with arrows.
     First without video transcoding; when the browser cannot play it (e.g. HEVC), the server transcodes it to H.264. -->
<script>
  import { readStored, writeStored } from './storage.js'
  import { onDestroy, untrack } from 'svelte'
  import Icon from './Icon.svelte'
  import LiveOverlay from './LiveOverlay.svelte'
  import { recordingIndex, recordingsChanged } from './recordings.js'
  import { PlaybackHealth } from './playbackHealth.js'
  import PlayerControls from './PlayerControls.svelte'
  import ReportProblem from './ReportProblem.svelte'
  import { audioOptions, textOptions, activeText, selectAudio, selectText } from './shakaTracks.js'
  import { audioMenu, savedLanguage, saveLanguage } from './liveLanguages.js'
  import { langName as languageName, unknownTrack } from './shakaTracks.js'
  import { codecName } from './i18n.js'
  import { api, ApiError } from './api.js'

  /** [back] = the Live TV library: the Back button always leads to it, not to the previous channel. */
  let { tx, id, back = null } = $props()
  let video = $state(null)
  let stage = $state(null)
  let channels = $state([])
  let session = $state(null)
  let error = $state('')
  let starting = $state(true)
  let hls = null
  const channel = $derived(channels.find((c) => c.id === id))

  api.live.channels().then((c) => (channels = c)).catch(() => {})
  // The channel guide: on now and next.
  let guide = $state([])
  let clock = $state(Date.now())
  $effect(() => {
    const target = id
    guide = []
    api.live
      .channelGuide(target)
      .then((g) => target === id && (guide = g))
      .catch(() => {})
      .finally(() => target === id && untrack(() => banner && hideBanner(BANNER_MS)))
  })
  $effect(() => {
    const t = setInterval(() => (clock = Date.now()), 30000)
    return () => clearInterval(t)
  })
  // Time shift: when the viewer watches behind live, the programme they currently see is shown.
  let behind = $state(0)
  const watched = $derived(clock - Math.floor(behind / 10) * 10000)
  const at = (time) => guide.find((p) => Date.parse(p.start) <= time && Date.parse(p.stop) > time)
  const current = $derived(at(watched))
  const airing = $derived(at(clock))
  const upcoming = $derived(guide.filter((p) => Date.parse(p.start) > watched).slice(0, 3))
  /** Where seeking is possible; the end is the place where the player plays "live". */
  function liveRange() {
    if (dash) {
      const r = shaka?.seekRange()
      return r && r.end > r.start ? r : null
    }
    const s = video?.seekable
    if (!s?.length) return null
    const end = s.end(s.length - 1)
    return { start: s.start(0), end: hls?.liveSyncPosition ?? end - 10 }
  }
  const hm = (iso) => new Date(iso).toLocaleTimeString(tx.locale, { hour: '2-digit', minute: '2-digit' })

  // A channel has sources in order: for a source first without transcoding, then transcoding, then the next source.
  let transcoded = $state(false)
  let notice = $state('')
  let noticeTimer = null
  let source = $state(0)
  let sources = $state(1)
  let watchdog = null
  // Audio and subtitle choice: another track = a new channel stream on the server; on a channel switch the default.
  let choice = { audio: 0, subtitle: null }
  let liveTracks = $state(null)
  // DASH through the server: shaka shows subtitles (image ones too) and audio description straight from the provider manifest.
  // When DASH fails on a channel, further attempts go through HLS from the server.
  const dashSupported = typeof MediaSource !== 'undefined'
  let dashFailed = false
  // Quality: 0 = the original video without transcoding, otherwise transcoding to at most this width; applies to all channels.
  const QUALITY_KEY = 'lumaframe.live.quality'
  let quality = $state(Number(readStored(QUALITY_KEY)) || 0)
  let manualSource = false
  let shaka = null
  let closing = Promise.resolve()
  // Playback progress for the Info menu; shaka knows the total downloaded data, for HLS the segments are summed.
  const health = new PlaybackHealth()
  health.bitrate = () => (dash ? 0 : streamRate())
  health.converting = () => transcoded
  $effect(() => (video ? health.attach(video, { total: () => shaka?.getStats().bytesDownloaded ?? 0 }) : undefined))
  let dashAudio = $state([])
  let dashText = $state([])
  let dashAudioIndex = $state(0)
  let dashTextIndex = $state(-1)
  let dashTextLanguage = null // enabled subtitles apply even after switching the channel
  // Request generation: a response to an older switch (or after the player is closed) is dropped and its server stream ended.
  let generation = 0
  async function start(channelId, from = 0, forceTranscode = false) {
    const transcode = forceTranscode || quality > 0
    stop()
    const gen = generation
    liveTracks = null
    transcoded = transcode
    error = ''
    starting = true
    try {
      const started = await api.live.play(channelId, transcode, from, { ...choice, language: savedLanguage(channelId), width: quality || undefined, dash: dashSupported && !transcode && !dashFailed })
      if (gen !== generation) {
        ;(started.protocol === 'dash' ? api.live.stopDash(started.session) : api.live.stop(started.session)).catch(() => {})
        return
      }
      session = started
      source = session.source
      // A fallback source in another language: the first in `languages` is the language that should have played.
      const wanted = session.languages?.[0]
      clearTimeout(noticeTimer)
      notice = !manualSource && session.language && session.language !== wanted ? tx.player.otherLanguage.replace('{wanted}', languageName(wanted, tx.code)).replace('{now}', languageName(session.language, tx.code)) : ''
      if (notice) noticeTimer = setTimeout(() => (notice = ''), 10000)
      sources = session.sources
      // For a codec the browser cannot play, hls.js sometimes only downloads segments over and over without an error: when the video
      // does not start within 12 s, try transcoding (and then the next source).
      watchdog = setTimeout(() => {
        if (starting) fallback()
      }, 12000)
    } catch (e) {
      if (gen !== generation) return
      error = e instanceof ApiError ? e.message : String(e)
      starting = false
    }
  }
  /** The browser cannot play the source video (codec): transcoding, and when even that does not help, the next source. */
  function fallback() {
    if (!starting) health.interrupted()
    if (session?.protocol === 'dash') {
      dashFailed = true
      start(untrack(() => id), source)
    } else if (transcoded) nextSource()
    else start(untrack(() => id), source, true)
  }
  /** The source does not broadcast or failed: the next channel source, after the last one an error. */
  function nextSource() {
    if (!starting) health.interrupted()
    if (source + 1 < sources) start(untrack(() => id), source + 1)
    else {
      error = tx.live.failed
      starting = false
    }
  }
  // The browser sometimes accepts a codec but does not decode the video (only audio plays): check the video after start.
  function playing() {
    starting = false
    clearTimeout(watchdog)
    watchdog = setTimeout(() => {
      if (video && !video.paused && video.videoWidth === 0) fallback()
    }, 4000)
    watchStall()
    if (session?.protocol !== 'dash') loadTracks(session)
  }
  const sourceOptions = $derived(
    (session?.sourceList ?? []).map((s, index) => ({
      index,
      label: [s.name, s.height ? `${s.height}p` : '', s.language ? languageName(s.language, tx.code) : '', s.status === 'dead' && (index !== source || starting) ? tx.live.status.dead : ''].filter(Boolean).join(' · '),
    })),
  )
  function chooseSource(index) {
    manualSource = true
    dashFailed = false
    choice = { audio: 0, subtitle: null }
    start(untrack(() => id), index)
  }
  function chooseQuality(width) {
    quality = width
    writeStored(QUALITY_KEY, String(width))
    start(untrack(() => id), source)
  }
  async function loadTracks(s) {
    for (let i = 0; i < 8 && s && session === s; i++) {
      const t = await api.live.tracks(s.session).catch(() => null)
      if (session !== s) return
      if (t?.ready) {
        liveTracks = t
        return
      }
      await new Promise((r) => setTimeout(r, 1000))
    }
  }
  // Muting is allowed only when the browser really blocks audio (NotAllowedError). A cancelled start (AbortError) is common:
  // moving to transcoding or the next source ends the first attempt and the channel would otherwise stay muted.
  let mutedAutoplay = $state(false)
  async function playWithSound(v, s) {
    if (mutedAutoplay) v.muted = false // muted by the browser, not the viewer: try audio again on the next channel
    try {
      await v.play()
      if (!v.muted) mutedAutoplay = false
    } catch (e) {
      if (session !== s) return
      if (e?.name === 'NotAllowedError') {
        v.muted = true
        mutedAutoplay = true
      }
      v.play().catch(() => {})
    }
  }
  function unmute() {
    if (video) video.muted = false
    mutedAutoplay = false
  }
  // The language by the source; `qaa` = the original version in DVB. An unspecified language is said directly.
  const languageOf = (t) => (t.language === 'qaa' ? tx.player.originalAudio : languageName(t.language, tx.code))
  const formatOf = (t) => [codecName(t.codec), t.channels].filter(Boolean).join(' ')
  const trackLabel = (t, extra, count) => [t.title || languageOf(t) || unknownTrack(tx, t.index, count), t.accessibility ? extra : ''].filter(Boolean).join(' · ')
  const audioTracks = $derived((liveTracks?.audio ?? []).map((t) => ({ index: t.index, unknown: !t.title && !t.language, label: trackLabel(t, tx.player.audioDescription, liveTracks.audio.length), detail: formatOf(t) })))
  const subtitleTracks = $derived((liveTracks?.subtitles ?? []).map((t) => ({ index: t.index, label: trackLabel(t, tx.player.hearingImpaired, liveTracks.subtitles.length) })))
  async function attachDash(v, s) {
    try {
      const { default: lib } = await import('shaka-player/dist/shaka-player.compiled.js')
      await closing
      if (session !== s) return
      lib.polyfill.installAll()
      const p = new lib.Player()
      shaka = p
      p.setVideoContainer(stage)
      p.addEventListener('error', (e) => {
        if (session === s && e.detail?.severity === lib.util.Error.Severity.CRITICAL) fallback()
      })
      p.addEventListener('trackschanged', () => readDashTracks(p))
      p.addEventListener('textchanged', () => readDashTracks(p))
      await p.attach(v)
      await p.load(s.playlist, null, 'application/dash+xml')
      if (session !== s) return
      readDashTracks(p)
      const keep = dashTextLanguage ? dashText.findIndex((t) => t.language === dashTextLanguage) : -1
      if (keep >= 0) chooseDashText(keep)
      playWithSound(v, s)
    } catch (e) {
      console.warn('DASH did not play, falling back to HLS:', e?.code ?? e?.message ?? e)
      if (session === s) fallback()
    }
  }
  function readDashTracks(p) {
    if (p !== shaka) return
    dashAudio = audioOptions(p, tx)
    dashAudioIndex = Math.max(0, dashAudio.findIndex((a) => a.active))
    dashText = textOptions(p, tx)
    dashTextIndex = activeText(p, dashText)
  }
  function chooseDashAudio(index) {
    if (!shaka) return
    selectAudio(shaka, dashAudio[index])
    dashAudioIndex = index
  }
  function chooseDashText(index) {
    if (!shaka) return
    selectText(shaka, index)
    dashTextIndex = index
    dashTextLanguage = index >= 0 ? dashText[index]?.language ?? null : null
  }
  const dash = $derived(session?.protocol === 'dash')
  // The bitrate by the last downloaded HLS segments (the playlist does not state it for a live stream).
  let pieces = []
  function streamRate() {
    const time = pieces.reduce((sum, p) => sum + p.time, 0)
    return time ? (pieces.reduce((sum, p) => sum + p.bytes, 0) * 8) / time : 0
  }
  const megabits = (bps) => (bps > 0 ? `${(bps / 1e6).toLocaleString(tx.code, { maximumFractionDigits: 1 })} Mb/s` : '')
  /** Details for the Info menu: what the channel sends, what the server does with it and how far behind live we are. */
  function details() {
    const s = tx.player.stats
    const variant = dash ? shaka?.getVariantTracks().find((t) => t.active) : null
    const picture = variant
      ? { codec: variant.videoCodec?.split('.')[0], width: variant.width, height: variant.height, fps: variant.frameRate }
      : liveTracks?.video
    const sound = liveTracks?.audio[liveTracks.audioIndex]
    const delay = dash ? (shaka ? shaka.seekRange().end - video.currentTime : 0) : hls?.latency ?? 0
    const codecs = { avc1: 'H.264', avc3: 'H.264', hvc1: 'HEVC', hev1: 'HEVC', av01: 'AV1', mp4a: 'AAC', 'ec-3': 'E-AC-3', 'ac-3': 'AC-3' }
    const name = (c) => codecs[c] ?? codecName(c)
    return [
      [s.source, [sourceOptions[source]?.label, sources > 1 ? s.of.replace('{n}', source + 1).replace('{total}', sources) : ''].filter(Boolean).join(' · ')],
      [s.transport, s.viaServer.replace('{p}', dash ? 'DASH' : 'HLS')],
      [s.original, picture ? [name(picture.codec), picture.width ? `${picture.width}×${picture.height}` : '', picture.fps ? `${Math.round(picture.fps * 100) / 100} fps` : ''].filter(Boolean).join(' · ') : ''],
      [s.processing, transcoded ? s.toCodec + (quality ? ` (${tx.player.qualities[quality]})` : '') : s.untouched],
      [s.sound, sound ? [languageOf(sound) || tx.player.unknownLanguage, formatOf(sound)].join(' · ') : variant ? [languageName(variant.language, tx.code) || tx.player.unknownLanguage, name(variant.audioCodec?.split('.')[0])].filter(Boolean).join(' · ') : ''],
      [s.rate, megabits(variant ? variant.bandwidth : streamRate())],
      [s.delay, delay > 0 ? `${delay.toLocaleString(tx.code, { maximumFractionDigits: 1 })} s` : ''],
    ]
  }
  const ownTrack = $derived(dash ? dashAudioIndex : liveTracks?.audioIndex ?? 0)
  const audioChoices = $derived(audioMenu(session, dash ? dashAudio : audioTracks, tx.code ?? 'cs'))
  function chooseAudio(index) {
    const option = audioChoices[index]
    if (!option) return
    const station = untrack(() => id)
    if (option.language) {
      saveLanguage(station, option.language)
      choice = { audio: 0, subtitle: null }
      start(station, 0)
    } else if (dash) chooseDashAudio(option.track)
    else chooseTracks({ audio: option.track })
  }
  function chooseTracks(change) {
    choice = { ...choice, ...change }
    start(untrack(() => id), source, transcoded)
  }
  // Watching during playback: the channel stopped broadcasting (e.g. at 10 pm) or the source froze – when the video
  // stands still for 10 s (and the viewer did not pause), it switches to the next source; after the last one a message and "Try again".
  let stallTimer = null
  function watchStall() {
    clearInterval(stallTimer)
    let last = video?.currentTime ?? 0
    let since = Date.now()
    stallTimer = setInterval(() => {
      const v = video
      if (!v || v.paused || v.seeking || v.currentTime !== last) {
        last = v?.currentTime ?? 0
        since = Date.now()
      } else if (Date.now() - since > STALL_MS) {
        clearInterval(stallTimer)
        nextSource()
      }
    }, 1000)
  }
  const STALL_MS = 10000
  function retry() {
    start(untrack(() => id), 0)
  }
  function stop() {
    generation++
    clearTimeout(watchdog)
    clearInterval(stallTimer)
    hls?.destroy()
    hls = null
    // Detaching shaka from the video is asynchronous: the next channel may attach only after it.
    if (shaka) closing = shaka.destroy().catch(() => {})
    shaka = null
    dashAudio = []
    dashText = []
    if (session) (session.protocol === 'dash' ? api.live.stopDash(session.session) : api.live.stop(session.session)).catch(() => {})
    session = null
  }
  // The panel after switching the channel, the channel list over the picture and returning to the previous channel.
  let shownId = null
  let lastId = $state(null)
  let listOpen = $state(false)
  let banner = $state(false)
  let barShown = $state(false)
  let bannerTimer = null
  // The guide panel: 3 s after the guide loads (at most 6 s), the viewer can turn it off.
  const BANNER_MS = 3000
  const PANEL_KEY = 'lumaframe.live.programmePanel'
  let panelOn = $state(readStored(PANEL_KEY) !== 'off')
  function hideBanner(after) {
    clearTimeout(bannerTimer)
    bannerTimer = setTimeout(() => (banner = false), after)
  }
  function showBanner(after = BANNER_MS * 2) {
    banner = panelOn
    hideBanner(after)
  }
  function togglePanel() {
    panelOn = !panelOn
    writeStored(PANEL_KEY, panelOn ? 'on' : 'off')
    showBanner(BANNER_MS)
  }
  // Only on a channel change; start itself changes the session state (without untrack the effect would run over and over).
  $effect(() => {
    const target = id
    choice = { audio: 0, subtitle: null }
    dashFailed = false
    manualSource = false
    untrack(() => {
      if (shownId !== null && shownId !== target) lastId = shownId
      shownId = target
      showBanner()
      health.reset()
      start(target)
    })
  })
  onDestroy(() => {
    clearTimeout(noticeTimer)
    clearTimeout(bannerTimer)
    stop()
  })

  $effect(() => {
    const v = video
    const s = session
    if (!v || !s) return
    if (s.protocol === 'dash') {
      attachDash(v, s)
      return
    }
    Promise.all([import('hls.js'), closing]).then(([{ default: Hls }]) => {
      if (session !== s) return
      if (Hls.isSupported()) {
        hls?.destroy()
        // A distance of 5 segments (about 10 s) = a buffer for short outages; it starts right after the first two segments.
        hls = new Hls({ liveSyncDurationCount: 5, maxBufferLength: 20, backBufferLength: 90 })
        hls.loadSource(s.playlist)
        hls.attachMedia(v)
        pieces = []
        hls.on(Hls.Events.FRAG_LOADED, (_, data) => {
          const { loading, total } = data.frag.stats
          health.received(total, Math.max(1, loading.end - loading.first))
          if (data.frag.type === 'main') pieces = [...pieces.slice(-9), { bytes: data.frag.stats.total, time: data.frag.duration }]
        })
        hls.on(Hls.Events.ERROR, (_, data) => {
          if (data.type === Hls.ErrorTypes.NETWORK_ERROR && (data.details.endsWith('TimeOut') || data.response?.code === 0)) health.linkTrouble()
          if (data.fatal && data.type === Hls.ErrorTypes.MEDIA_ERROR) fallback()
          else if (data.fatal) nextSource()
        })
        // The video codec from the stream: when the browser cannot play it (typically HEVC), transcode right away.
        hls.on(Hls.Events.BUFFER_CODECS, (_, data) => {
          const codec = data.video?.codec
          if (codec && !MediaSource.isTypeSupported(`video/mp4; codecs="${codec}"`)) fallback()
        })
      } else {
        v.src = s.playlist
        v.onerror = fallback
      }
      playWithSound(v, s)
    })
  })

  // The selected channel is always in the middle of the list (neighbouring channels above and below it) – even after switching and when the header
  // with the guide above the list grows or shrinks. Only the list scrolls, not the whole page.
  let list = $state(null)
  function center() {
    const item = list?.querySelector(`[data-id="${id}"]`)
    if (!list || !item) return
    list.scrollTop = item.offsetTop - list.clientHeight / 2 + item.offsetHeight / 2
  }
  $effect(() => {
    void id
    void channels.length
    requestAnimationFrame(center)
  })
  $effect(() => {
    if (!list) return
    const observer = new ResizeObserver(() => center())
    observer.observe(list)
    return () => observer.disconnect()
  })

  function neighbour(step) {
    const i = channels.findIndex((c) => c.id === id)
    const next = channels[(i + step + channels.length) % channels.length]
    if (next) switchTo(next.id)
  }
  // Switching the channel replaces the history entry: Back in the browser and in the player leads from the channel back to the library.
  function switchTo(target) {
    location.replace('#/live/' + target)
  }
  function key(e) {
    if (e.target instanceof HTMLInputElement) return
    if (e.key === 'ArrowUp' || e.key === 'PageUp' || e.key === 'ChannelUp') neighbour(-1)
    else if (e.key === 'ArrowDown' || e.key === 'PageDown' || e.key === 'ChannelDown') neighbour(1)
    else return
    e.preventDefault()
  }
  // Recording the running programme
  let recordings = $state(recordingIndex(null))
  const loadRecordings = () => api.live.recordings().then((d) => (recordings = recordingIndex(d))).catch(() => {})
  loadRecordings()
  const recorded = $derived(!!current && recordings.recorded(id, current))
  async function toggleRecording() {
    try {
      await (recorded ? api.live.cancelRecording : api.live.record)(id, current.start)
      recordingsChanged()
    } catch (e) {
      notice = e.message
      setTimeout(() => (notice = ''), 5000)
    }
  }
  // Favourite channel
  let favorites = $state(new Set())
  const loadFavorites = () => api.favorites.list().then((f) => (favorites = new Set(f.stations))).catch(() => {})
  loadFavorites()
  const favorite = $derived(favorites.has(id))
  async function toggleFavorite() {
    const on = !favorite
    const next = new Set(favorites)
    if (on) next.add(id)
    else next.delete(id)
    favorites = next
    await api.favorites.station(id, on).catch(() => {})
  }
</script>

<svelte:window onkeydown={key} onlf-changed={loadFavorites} onlf-recordings={loadRecordings} />
<div class="live-player">
  <div class="live-stage" bind:this={stage}>
    <!-- svelte-ignore a11y_media_has_caption -->
    <video bind:this={video} playsinline onplaying={playing} onvolumechange={() => { if (!video?.muted) mutedAutoplay = false }}></video>
    {#if mutedAutoplay && !starting && !error}<button class="unmute" onclick={unmute}><Icon name="mute" size={18} /> {tx.player.unmute}</button>{/if}
    {#if video && stage && !error}<PlayerControls {tx} {video} container={stage} live {liveRange} bind:behind {details} {health} reportTitle={channel?.name} programmePanel={panelOn} bind:barShown {favorite} onFavorite={toggleFavorite} backLabel={tx.live.back} onProgrammePanel={togglePanel} tracksReady={dash ? dashAudio.length > 0 : !!liveTracks}
      onChannel={channels.length > 1 ? neighbour : null} onLast={lastId !== null && channels.some((c) => c.id === lastId) ? () => switchTo(lastId) : null}
      onList={channels.length > 1 ? () => (listOpen = !listOpen) : null} listLabel={tx.player.channelList} {listOpen}
      sources={sourceOptions} sourceIndex={source} onSource={chooseSource} {quality} onQuality={chooseQuality}
      audioTracks={audioChoices} audioIndex={Math.max(0, audioChoices.findIndex((a) => a.track === ownTrack))} onAudio={chooseAudio}
      subtitleTracks={dash ? dashText : subtitleTracks.length ? subtitleTracks : null} subtitleIndex={dash ? dashTextIndex : liveTracks?.subtitleIndex ?? -1}
      onSubtitle={(i) => (dash ? chooseDashText(i) : chooseTracks({ subtitle: i < 0 ? null : i }))} onBack={() => (location.hash = back ? '#/library/' + back.id : '#/')} />{/if}
    <LiveOverlay {tx} {channels} {id} {current} {upcoming} bind:open={listOpen} banner={banner || (panelOn && barShown && !starting)} withBar={!banner} {favorites} onSelect={switchTo} {recorded} onRecord={recordings.can(id) && current === airing ? toggleRecording : null} />
    {#if starting && !error}<div class="live-overlay">{tx.live.connecting}</div>{/if}
    {#if notice && !error}<div class="live-notice" role="status">{notice}</div>{/if}
    {#if error}<div class="live-overlay error-text">{error}<button class="adm-btn primary" onclick={retry}>{tx.live.retry}</button><ReportProblem {tx} title={channel?.name} read={() => [[tx.player.reportError, error], ...details()]} /></div>{/if}
  </div>
  <!-- Only on a narrow screen below the video; on a wide one the channel list is offered over the picture. -->
  <aside class="live-side">
    <header>
      <a href={back ? '#/library/' + back.id : '#/'} class="muted small">← {tx.live.back}</a>
      {#if channel}<h1>{#if channel.number != null}<span class="live-num">{channel.number}</span>{/if}{channel.name}<button class="live-fav inline" class:on={favorite} aria-pressed={favorite} aria-label={tx.favorites.station} onclick={toggleFavorite}><Icon name="heart" size={18} /></button></h1>{/if}
      {#if sources > 1}<p class="muted small">{tx.live.sourceOf.replace('{n}', source + 1).replace('{total}', sources)}</p>{/if}
      {#if current}
        <div class="live-epg">
          <span class="live-epg-time">{hm(current.start)}–{hm(current.stop)}</span>
          <strong>{current.title}</strong>
          {#if current.description}<p class="muted small">{current.description}</p>{/if}
          {#each upcoming as p (p.start)}<span class="live-epg-next"><span class="live-epg-time">{hm(p.start)}</span>{p.title}</span>{/each}
        </div>
      {:else if guide.length === 0}
        <p class="muted small">{tx.live.noGuide}</p>
      {/if}
    </header>
    <ul class="live-list" bind:this={list}>
      {#each channels as c (c.id)}
        <li><a href="#/live/{c.id}" class:active={c.id === id} data-id={c.id} onclick={(e) => { e.preventDefault(); switchTo(c.id) }}>
          <span class="live-logo small">{#if c.logo}<img src={c.logo} alt="" loading="lazy" />{/if}</span>
          {#if c.number != null}<span class="live-num">{c.number}</span>{/if}<span>{c.name}</span>
        </a></li>
      {/each}
    </ul>
  </aside>
</div>
