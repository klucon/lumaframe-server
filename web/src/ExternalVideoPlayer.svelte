<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<script>
  import { onMount } from 'svelte'
  import { api } from './api.js'
  import PlayerControls from './PlayerControls.svelte'
  import ReportProblem from './ReportProblem.svelte'
  import { PlaybackHealth } from './playbackHealth.js'
  import { sourceRequest, vodDetail } from './vod.js'
  import { scheduleVodAds } from './vodAds.js'
  import { audioOptions, textOptions, activeText, selectAudio, selectText, langName as languageName } from './shakaTracks.js'

  let { tx, source } = $props()
  let video = $state(null)
  let stage = $state(null)
  let error = $state('')
  let loading = $state(true)
  let adPlaying = $state(false)
  let adContainer = $state(null)
  // Audio and subtitles from the stream: shaka knows languages and roles (audio description) from the HLS/DASH manifest.
  let shakaPlayer = $state.raw(null)
  // The title and the real duration of the title; after a page reload they are loaded again.
  let facts = $state.raw(null)
  let protocol = $state('')
  let container = $state('')
  let fileDuration = $state(0)
  const title = $derived(facts?.title ?? source.title)
  // The duration read from the provider file is often nonsense (a movie "6:05:11"): then the title duration applies.
  const known = $derived((facts?.runtimeMinutes ?? 0) * 60)
  let beyond = $state(false)
  const total = $derived(protocol === 'file' && known && !beyond && !(fileDuration <= known * 1.5) ? known : 0)
  const megabits = (bps) => (bps > 0 ? `${(bps / 1e6).toLocaleString(tx.code, { maximumFractionDigits: 1 })} Mb/s` : '')
  /** Details for the Info menu. */
  function details() {
    const s = tx.player.stats
    const v = shakaPlayer?.getVariantTracks().find((t) => t.active)
    return [
      [s.source, source.addon.name],
      [s.transport, protocol === 'file' ? s.viaServer.replace('{p}', container.toUpperCase()).trim() : protocol.toUpperCase()],
      [s.original, v?.width ? [v.videoCodec?.split('.')[0], `${v.width}×${v.height}`].filter(Boolean).join(' · ') : ''],
      [s.sound, v ? [languageName(v.language, tx.code), v.audioCodec?.split('.')[0]].filter(Boolean).join(' · ') : ''],
      [s.rate, megabits(v?.bandwidth)],
    ]
  }
  const health = new PlaybackHealth()
  $effect(() => (video ? health.attach(video, { total: () => shakaPlayer?.getStats().bytesDownloaded ?? 0 }) : undefined))
  let audioTracks = $state([])
  let audioIndex = $state(0)
  let subtitleTracks = $state([])
  let subtitleIndex = $state(-1)
  function readTracks() {
    if (!shakaPlayer) return
    audioTracks = audioOptions(shakaPlayer, tx)
    audioIndex = Math.max(0, audioTracks.findIndex((a) => a.active))
    subtitleTracks = textOptions(shakaPlayer, tx)
    subtitleIndex = activeText(shakaPlayer, subtitleTracks)
  }
  // The audio and subtitle choice is remembered by language for further add-on videos.
  const PREF_KEY = 'lumaframe.vod.tracks'
  const prefs = () => {
    try {
      return JSON.parse(localStorage.getItem(PREF_KEY) ?? '{}')
    } catch {
      return {}
    }
  }
  const remember = (change) => {
    try {
      localStorage.setItem(PREF_KEY, JSON.stringify({ ...prefs(), ...change }))
    } catch {
      /* storage unavailable */
    }
  }
  function applyPrefs() {
    const p = prefs()
    if (p.audio) {
      const i = audioTracks.findIndex((a) => a.language === p.audio.language && a.role === p.audio.role)
      if (i >= 0 && i !== audioIndex) chooseAudio(i, false)
    }
    if (p.text === null) chooseSubtitle(-1, false)
    else if (p.text) {
      const i = shakaPlayer.getTextTracks().findIndex((t) => t.language === p.text)
      if (i >= 0) chooseSubtitle(i, false)
    }
  }
  function chooseAudio(index, save = true) {
    const a = audioTracks[index]
    if (!a || !shakaPlayer) return
    selectAudio(shakaPlayer, a)
    audioIndex = index
    if (save) remember({ audio: { language: a.language, role: a.role } })
  }
  function chooseSubtitle(index, save = true) {
    if (!shakaPlayer) return
    const t = shakaPlayer.getTextTracks()[index]
    selectText(shakaPlayer, index)
    subtitleIndex = index
    if (save) remember({ text: t ? t.language : null })
  }

  onMount(() => {
    let cancelled = false
    let player = null
    const requests = new AbortController()

    async function load() {
      try {
        const { default: shaka } = await import('shaka-player/dist/shaka-player.compiled.js')
        if (cancelled) return
        shaka.polyfill.installAll()
        if (!shaka.Player.isBrowserSupported()) throw new Error(tx.externalVideo.playbackFailed)
        const support = await shaka.Player.probeSupport()
        if (cancelled) return
        const widevine = !!support.drm['com.widevine.alpha']
        const stream = await api.vod.action(source.addon.id, 'playback', { ...sourceRequest(source), widevine, vastAds: true })
        if (cancelled) return
        protocol = stream.protocol
        container = stream.container ?? ''
        if (stream.protocol === 'file') {
          // A file through the server (Xtream Codes): a plain video with seeking over HTTP Range.
          video.addEventListener('error', () => { if (!cancelled) error = tx.externalVideo.playbackFailed })
          video.src = stream.url
          video.play().catch(() => {})
          return
        }
        player = new shaka.Player()
        shakaPlayer = player
        player.addEventListener('trackschanged', readTracks)
        player.addEventListener('error', () => { if (!cancelled) error = tx.externalVideo.playbackFailed })
        await player.attach(video)
        if (cancelled) return
        if (stream.licenseUrl && stream.licenseToken) {
          player.configure({ drm: { servers: { 'com.widevine.alpha': stream.licenseUrl } } })
          player.getNetworkingEngine().registerRequestFilter((type, request) => {
            if (type === shaka.net.NetworkingEngine.RequestType.LICENSE && request.uris[0] === stream.licenseUrl) {
              request.headers['x-axdrm-message'] = stream.licenseToken
            }
          })
        }
        await player.load(stream.url, null, stream.protocol === 'dash' ? 'application/dash+xml' : 'application/vnd.apple.mpegurl')
        if (cancelled) return
        readTracks()
        applyPrefs()
        if (stream.adBreaks?.length) {
          const ads = player.getAdManager()
          ads.addEventListener('ad-started', () => { adPlaying = true })
          ads.addEventListener('ad-stopped', () => { adPlaying = false })
          // An error of one ad (an unavailable ad video …): the ad is skipped and the movie continues.
          ads.addEventListener('ad-error', () => {
            adPlaying = false
            if (!cancelled && video.paused) video.play().catch(() => {})
          })
          const timeout = setTimeout(() => requests.abort(), 12000)
          try {
            await scheduleVodAds(ads, adContainer, stream.adBreaks, requests.signal)
          } catch (e) {
            // The ads could not be scheduled at all: the movie plays without them.
            console.warn('Ads could not be scheduled:', e?.message)
          } finally {
            clearTimeout(timeout)
          }
        }
        if (!cancelled) video.play().catch(() => {})
      } catch (e) {
        if (!cancelled) error = e.status ? e.message : tx.externalVideo.playbackFailed
      } finally {
        if (!cancelled) loading = false
      }
    }
    load()
    if (source.title && source.runtimeMinutes) facts = source
    else vodDetail(source).then((d) => { if (!cancelled) facts = d }, () => {})
    return () => {
      cancelled = true
      requests.abort()
      player?.destroy().catch(() => {})
    }
  })
</script>

<main class="player vod-player" aria-label={title ?? source.addon.name}>
  <header class="player-head">
    <button class="link" onclick={() => history.back()}>← {tx.play.back}</button>
    <strong>{title ?? source.addon.name}</strong>
    {#if title}<span class="badge">{source.addon.name}</span>{/if}
  </header>
  {#if loading}<p class="muted" role="status">{tx.externalVideo.loading}</p>{/if}
  {#if error}<div class="player-message"><p class="error" role="alert">{error}</p><ReportProblem {tx} title={title ?? source.addon.name} read={() => [[tx.player.reportError, error], ...details()]} /></div>{/if}
  <div class="pv" bind:this={stage} style:display={error ? 'none' : undefined}>
    <!-- svelte-ignore a11y_media_has_caption (the player loads subtitles from the manifest) -->
    <video playsinline bind:this={video} ondurationchange={() => (fileDuration = video.duration)} ontimeupdate={() => { if (known && video.currentTime > known + 60) beyond = true }}></video>
    <div class="ad-container" bind:this={adContainer} aria-hidden="true"></div>
    {#if adPlaying}<span class="badge ad-label" role="status">{tx.externalVideo.adPlaying}</span>{/if}
    {#if !adPlaying && video && stage && !loading && !error}
      <PlayerControls {tx} {video} container={stage} {audioTracks} {audioIndex} onAudio={chooseAudio} {details} {health} reportTitle={title ?? source.addon.name}
        {total}
        subtitleTracks={shakaPlayer ? subtitleTracks : null} {subtitleIndex} onSubtitle={chooseSubtitle} />
    {/if}
  </div>
</main>

<style>
  .ad-container { position: absolute; inset: 0; pointer-events: none; }
  .ad-label { position: absolute; inset-block-start: 12px; inset-inline-start: 12px; pointer-events: none; }
</style>
