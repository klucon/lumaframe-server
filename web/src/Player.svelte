<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- The web player: direct play, resuming at the position, continuous saving; a multi-part movie plays the parts
     one after another and the position is counted over the whole title. -->
<script>
  import Icon from './Icon.svelte'
  import { api, ApiError } from './api.js'
  import { onDestroy, untrack } from 'svelte'
  import { versionGroups, partTimeline, locate, browserCapabilities } from './media.js'
  import { queue, syncQueue, nextItem, previousItem, goTo, queueEpisodes, setQueue } from './queue.svelte.js'
  import EpisodePanel from './EpisodePanel.svelte'
  import PlayerControls from './PlayerControls.svelte'
  import ReportProblem from './ReportProblem.svelte'
  import CastPicker from './CastPicker.svelte'
  import { localPlayer } from './remote.svelte.js'
  import TogetherDialog from './TogetherDialog.svelte'
  import { together, reportLocal, togetherReady, inRoom } from './together.svelte.js'
  import { PlaybackHealth } from './playbackHealth.js'
  import { pauseAudio } from './audio.svelte.js'
  pauseAudio() // video and spoken word do not play over each other
  import { mediaSummary, clock } from './i18n.js'

  /** [host] = the element that stays when moving to the next episode (full screen does not end); [admin] may change marks. */
  let { tx, id, fileId = null, start = null, host = null, admin = false } = $props()
  let detail = $state(null)
  let error = $state('')
  let unsupported = $state(false)
  let decision = $state(null)
  let hlsInfo = $state(null)
  let hlsError = $state('')
  let hlsPlayer = null
  let forced = $state(false)
  let video = $state(null)
  let lastSaved = 0

  // Playback quality for the history: start, buffering (without seeking), dropped frames,
  // the connection speed estimate, errors. Sent with each position report (totals since the start of watching).
  const smooth = { startupMs: null, stalls: 0, stallMs: 0, error: null }
  let streamAt = performance.now()
  let started = false
  let seeking = false
  let waitingAt = null
  function onPlaying() {
    const now = performance.now()
    if (!started) {
      started = true
      smooth.startupMs = smooth.startupMs ?? Math.round(now - streamAt)
      watchFrames()
    }
    if (waitingAt !== null) {
      const ms = now - waitingAt
      if (ms > 250) {
        smooth.stalls += 1
        smooth.stallMs += Math.round(ms)
      }
      waitingAt = null
    }
  }
  function onWaiting() {
    if (started && !seeking && waitingAt === null) waitingAt = performance.now()
  }
  function playbackStats() {
    const dropped = video?.getVideoPlaybackQuality?.().droppedVideoFrames ?? 0
    const bandwidth = hlsPlayer?.bandwidthEstimate ? Math.round(hlsPlayer.bandwidthEstimate / 1000) : null
    return { ...smooth, droppedFrames: dropped, bandwidthKbps: bandwidth, error: smooth.error ?? (hlsError || null) }
  }

  async function load() {
    try {
      detail = await api.item(id)
      if (detail.seriesId) queueEpisodes(detail.seriesId, id).catch(() => {})
    } catch (e) {
      error = e instanceof ApiError ? e.message : String(e)
    }
  }

  // The version by the chosen file (?file=), the parts of this version in order.
  const group = $derived.by(() => {
    if (!detail) return null
    const groups = versionGroups(detail.files)
    return groups.find((g) => g.files.some((f) => f.id === fileId)) ?? groups[0] ?? null
  })
  const timeline = $derived(group ? partTimeline(group.files) : null)
  // The start: from the address (t=…), otherwise the stored position, otherwise from the beginning.
  const resumeMs = $derived(start ?? detail?.userData?.positionMs ?? 0)
  let part = $state(null)
  let pendingOffset = 0
  $effect(() => {
    if (group && part === null) {
      const at = locate(timeline, resumeMs)
      part = group.files.length > 1 && !timeline ? 0 : at.part
      pendingOffset = group.files.length > 1 && !timeline ? 0 : at.offsetMs
    }
  })
  const file = $derived(group && part !== null ? group.files[part] : null)

  // Before playing the server decides by the browser capabilities; "unknown" (not analysed) is tried directly.
  $effect(() => {
    const f = file
    step = 0
    if (!f || forced) return
    decision = null
    api.decide(f.id, browserCapabilities()).then(
      (d) => (decision = d),
      () => (decision = { mode: 'unknown', reasons: [] }),
    )
  })
  // Choosing an audio track or quality switches even a directly playable file to HLS (remux / transcode).
  const QUALITY_KEY = 'lumaframe.quality'
  let audioChoice = $state(null)
  let quality = $state(readQuality())
  function readQuality() {
    try {
      return Number(localStorage.getItem(QUALITY_KEY)) || 0
    } catch {
      return 0
    }
  }
  const wantsHls = $derived(audioChoice !== null || quality > 0)
  // Always direct first when nothing clearly prevents it: even a file that only lacks a "reported" container (browsers
  // usually play MKV even though canPlayType does not report it). Failure → step 1 (HLS, the video is copied when possible)
  // → step 2 (video transcoding) → only then a message that it does not work.
  let step = $state(0)
  const containerOnly = $derived(decision?.mode === 'remux' && decision.reasons.every((r) => r === 'container'))
  const playDirect = $derived(
    !wantsHls && step === 0 && (forced || decision?.mode === 'direct' || decision?.mode === 'unknown' || containerOnly),
  )
  /** Switching the stream: remember the position, stop the transcoding, the server starts a new one with the new choice. */
  let restarts = $state(0)
  function restartStream(apply) {
    if (video && Number.isFinite(video.currentTime)) pendingOffset = Math.round(video.currentTime * 1000 + (hlsInfo?.mode === 'remux' ? hlsInfo.startMs : 0))
    stopHls()
    hlsInfo = null
    hlsError = ''
    streamAt = performance.now()
    started = false
    apply()
  }
  const chooseAudio = (index) => restartStream(() => (audioChoice = index))
  function chooseQuality(width) {
    try {
      localStorage.setItem(QUALITY_KEY, String(width))
    } catch {
      /* the choice applies at least until the page closes */
    }
    restartStream(() => (quality = width))
  }
  const audioTracks = $derived(
    (file?.mediaInfo?.audio ?? []).map((a, index) => ({
      index,
      label: [languageName(a.language), a.codec?.toUpperCase(), a.channels ? `${a.channels} ch` : null, a.title].filter(Boolean).join(' · '),
    })),
  )
  const audioIndex = $derived(audioChoice ?? decision?.audioTrack ?? 0)

  // When direct play does not work: the server starts a transcoding. For a remux the stream starts at the viewer position (startMs),
  // for a transcode the segment playlist has the whole duration and it seeks to the position.
  $effect(() => {
    const f = file
    const d = decision
    const audioTrack = audioChoice
    const maxWidth = quality || undefined
    const transcode = step >= 2
    void restarts // seeking outside the prepared part = a new stream from the chosen place
    if (!f || !d || playDirect) return
    hlsError = ''
    const startMs = pendingOffset
    // A response after leaving the player or after another change is dropped and its transcoding on the server ended.
    let current = true
    api.startHls(f.id, { ...browserCapabilities(), startMs, audioTrack, maxWidth, transcode }).then(
      (info) => {
        if (!current) {
          api.stopHls(info.session).catch(() => {})
          return
        }
        if (info.mode === 'remux') pendingOffset = 0
        hlsInfo = { ...info, fileId: f.id }
      },
      (e) => {
        if (current) hlsError = e instanceof ApiError ? e.message : String(e)
      },
    )
    return () => (current = false)
  })

  // Attaching the HLS stream to the player: hls.js (Chrome, Firefox), natively Safari.
  $effect(() => {
    const v = video
    const info = hlsInfo
    if (!v || !info) return
    // hls.js is loaded only for transcoding (direct play does not need it)
    let current = true
    import('hls.js/light').then(({ default: Hls }) => {
      if (!current) return // the player closed meanwhile or another stream – no orphaned hls.js instance
      if (Hls.isSupported()) {
        hlsPlayer?.destroy()
        hlsPlayer = new Hls({ maxBufferLength: 30 })
        hlsPlayer.loadSource(info.playlistUrl)
        hlsPlayer.attachMedia(v)
        // Segment download time and connection errors: stall diagnostics tell the network from transcoding
        hlsPlayer.on(Hls.Events.FRAG_LOADED, (_, data) => {
          const { loading, total } = data.frag.stats
          health.received(total, Math.max(1, loading.end - loading.first))
        })
        hlsPlayer.on(Hls.Events.ERROR, (_, data) => {
          if (data.type === Hls.ErrorTypes.NETWORK_ERROR && (data.details.endsWith('TimeOut') || data.response?.code === 0)) health.linkTrouble()
          if (data.fatal && data.type === Hls.ErrorTypes.MEDIA_ERROR && fallback()) return
          if (data.fatal) {
            hlsError = tx.play.transcodeFailed
            startCountdown()
          }
        })
      } else {
        v.src = info.playlistUrl
      }
    })
    return () => (current = false)
  })

  function stopHls() {
    hlsPlayer?.destroy()
    hlsPlayer = null
    if (hlsInfo) api.stopHls(hlsInfo.session).catch(() => {})
  }
  const reasonText = (r) => tx.play.reasons[r]?.replace('{codec}', file?.mediaInfo?.video?.codec?.toUpperCase() ?? '').replace('{audio}', [...new Set(file?.mediaInfo?.audio.map((a) => a.codec?.toUpperCase()) ?? [])].join(', ')).replace('{container}', file?.mediaInfo?.container ?? '') ?? r

  function seekToResume() {
    if (video && pendingOffset > 0 && pendingOffset < video.duration * 1000 * 0.95) video.currentTime = pendingOffset / 1000
    pendingOffset = 0
    startPlayback()
  }

  // Autoplay: the browser allows audio only shortly after a click; before the player is ready (decision,
  // transcoding) that moment passes. When it blocks playback with audio, it starts muted and offers "Unmute".
  let mutedAutoplay = $state(false)
  async function startPlayback() {
    if (!video || !video.paused) return
    // Watching together: the room decides whether it plays (a paused room stays paused for a newcomer).
    if (inRoom(id)) return togetherReady()
    try {
      await video.play()
    } catch (e) {
      if (e?.name !== 'NotAllowedError') return
      video.muted = true
      mutedAutoplay = true
      video.play().catch(() => {
        /* not even muted – the big play button stays */
      })
    }
  }
  function unmute() {
    if (!video) return
    video.muted = false
    mutedAutoplay = false
  }

  // The end with nothing next in the queue: close the player and return to where the movie was started (detail, library).
  function leavePlayer() {
    if (history.length > 1) history.back()
    else location.hash = '#/'
  }

  // The position over the whole title: the part start + the time in the part; the duration = the sum of parts (otherwise the single file duration).
  // Scene bookmark: the place in the whole title; the preview only for a title in one file.
  let bookmarked = $state('')
  async function addBookmark() {
    const [positionMs] = position()
    try {
      await api.addBookmark(id, { positionMs, fileId: timeline ? null : file.id })
      bookmarked = tx.bookmarks.added.replace('{t}', clock(positionMs))
    } catch (e) {
      bookmarked = e.message ?? String(e)
    }
    setTimeout(() => (bookmarked = ''), 3000)
  }

  function position() {
    const offset = (timeline && part ? timeline.offsets[part] : 0) + (hlsInfo?.mode === 'remux' ? hlsInfo.startMs : 0)
    const total = timeline?.total ?? (group.files.length === 1 ? video.duration * 1000 : null)
    return [Math.round(offset + video.currentTime * 1000), total ? Math.round(total) : null]
  }

  // state = playing | paused | stopped for webhook events on the server.
  async function save(force = false, state = undefined) {
    if (!video || !Number.isFinite(video.duration) || video.currentTime < 1) return
    const now = Date.now()
    if (!force && now - lastSaved < 10000) return
    lastSaved = now
    try {
      await api.progress(id, ...position(), playbackStats(), state ?? (video.paused ? 'paused' : 'playing'))
    } catch {
      // saving the position is not critical; it is tried at the next step
    }
  }

  async function ended() {
    if (!video) return
    if (part + 1 < group.files.length) {
      await save(true)
      part = part + 1 // next episode: the player loads a new file and continues
      return
    }
    const total = timeline?.total ?? video.duration * 1000
    try {
      await api.progress(id, Math.round(total), Math.round(total), playbackStats())
    } catch {
      // the same as above
    }
    if (!sleepAfterVideo && nextItem()) (nextOffered && !offerDismissed ? playNext() : startCountdown())
    else leavePlayer() // nothing more in the queue or the "after this video" timer
  }

  // A custom bar: file chapters, playback information, sleep timer.
  let stage = $state(null)
  let sleepAfterVideo = $state(false)
  let chapters = $state([])
  $effect(() => {
    const f = file
    chapters = []
    if (f) api.chapters(f.id).then((c) => (chapters = c), () => (chapters = []))
  })
  const health = new PlaybackHealth()
  // The required bitrate and transcoding: without them the cause of a stall always stays generic
  health.bitrate = () => (hlsInfo?.mode === 'transcode' ? 0 : (file?.mediaInfo?.bitrate ?? 0))
  health.converting = () => !forced && hlsInfo?.mode === 'transcode'
  $effect(() => (video ? health.attach(video) : undefined))
  const problemTitle = $derived([detail?.seriesTitle, detail?.item.title].filter(Boolean).join(' – '))
  /** Details for the Info menu; the bar itself adds the buffer and dropped frames. */
  function details() {
    const s = tx.player.stats
    const how = forced || !hlsInfo ? tx.player.modeDirect : hlsInfo.mode === 'remux' ? tx.player.modeRemux : tx.player.modeTranscode
    const m = file?.mediaInfo
    return [
      [s.playback, how],
      [s.file, m ? mediaSummary(m) : ''],
      [s.original, m?.video?.width ? `${m.video.width}×${m.video.height}` : ''],
      [s.rate, m?.bitrate ? `${(m.bitrate / 1e6).toLocaleString(tx.code, { maximumFractionDigits: 1 })} Mb/s` : ''],
    ]
  }

  // Queue: after the end a countdown and the next item; Cancel stops the countdown.
  const upNext = $derived(queue.index >= 0 ? nextItem() : null)
  const previous = $derived(queue.index >= 0 ? previousItem() : null)
  let countdown = $state(null)
  let timer = null
  function startCountdown() {
    const n = nextItem()
    if (!n || countdown !== null) return
    countdown = COUNTDOWN
    timer = setInterval(() => {
      if (video?.paused && !video.ended && !unsupported && !hlsError) return // paused credits do not count down
      countdown -= 1
      if (countdown <= 0) playNext()
    }, 1000)
  }
  function cancelCountdown() {
    clearInterval(timer)
    countdown = null
  }
  function playNext() {
    cancelCountdown()
    goTo(nextItem())
  }
  const COUNTDOWN = 8

  // Intro and end credits: the Skip button and the next episode offer already during the credits.
  let segments = $state([])
  let playTime = $state(0) // ms v souboru
  let offerDismissed = $state(false)
  let listOpen = $state(false)
  const loadSegments = (fileId) => api.segments(fileId).then((s) => file?.id === fileId && (segments = s), () => {})
  $effect(() => {
    const f = file
    segments = []
    offerDismissed = false
    if (f) loadSegments(f.id)
  })
  const fileOffset = $derived(hlsInfo?.mode === 'remux' ? hlsInfo.startMs : 0)
  const fileLength = $derived(file?.mediaInfo?.durationMs ?? 0)
  const lastPart = $derived(!!group && part === group.files.length - 1)
  const intro = $derived(segments.find((s) => s.kind === 'intro'))
  const credits = $derived(segments.find((s) => s.kind === 'credits'))
  // The credits reach (almost) to the end: there is nothing to miss and the next episode can be offered.
  const creditsToEnd = $derived(!!credits && credits.endMs > fileLength - 60000)
  /** Seeking to a time in the file. A remuxed stream has only a part prepared: further (or before the start) a new one is started. */
  let seekTimer = null
  function seekFile(ms) {
    clearTimeout(seekTimer)
    const local = (ms - fileOffset) / 1000
    const ready = video.seekable.length ? video.seekable.end(video.seekable.length - 1) : 0
    if (hlsInfo?.mode !== 'remux' || (local >= 0 && local < ready - 1)) video.currentTime = Math.max(0, local)
    else {
      // While dragging along the axis only after it settles
      seekTimer = setTimeout(() => restartStream(() => {
        pendingOffset = Math.round(Math.max(0, Math.min(ms, fileLength - 3000)))
        restarts += 1
      }), 350)
    }
  }
  const skipOffer = $derived.by(() => {
    if (intro && playTime >= intro.startMs && playTime < intro.endMs - 1500) return { label: tx.player.skipIntro, skip: () => seekFile(intro.endMs) }
    if (credits && playTime >= credits.startMs && playTime < credits.endMs - 1500 && !creditsToEnd) return { label: tx.player.skipCredits, skip: () => seekFile(credits.endMs) }
    return null
  })
  // Next episode: from the start of the credits, without a mark in the last 15 s. It switches only after the countdown, or at the end of the file.
  const LAST_MS = 15000
  const nextOffered = $derived(!!upNext && lastPart && !sleepAfterVideo && fileLength > 60000 && playTime >= (creditsToEnd ? credits.startMs : fileLength - LAST_MS))
  const nextIn = $derived(Math.max(0, Math.ceil((fileLength - playTime) / 1000)))
  $effect(() => {
    // During the credits it counts down from when the offer appeared (even after seeking into the credits); going back before them cancels the countdown.
    if (!creditsToEnd || offerDismissed) return
    if (nextOffered) untrack(startCountdown)
    else untrack(() => !video?.ended && cancelCountdown())
  })
  function dismissNext() {
    offerDismissed = true
    cancelCountdown()
  }
  function timeUpdate() {
    playTime = video.currentTime * 1000 + fileOffset
    save()
  }
  async function setSegment(kind, range) {
    try {
      await api.setSegment(file.id, kind, range)
      await loadSegments(file.id)
    } catch (e) {
      error = e instanceof ApiError ? e.message : String(e)
    }
  }
  const previewUrl = (ms) => `/api/v1/files/${file.id}/preview?at=${Math.round(ms)}`
  function selectEpisode(episode, all) {
    listOpen = false
    if (episode.id === id) return
    setQueue(all, all.indexOf(episode))
    goTo(episode)
  }
  // Play on another device: the TV continues from where the browser is; the browser stops.
  let casting = $state(false)
  let togetherOpen = $state(false)
  function openCast() {
    video?.pause()
    casting = true
  }
  // Control from another device and state reports: what is playing here and where.
  localPlayer.state = () => {
    if (!video || !group || !Number.isFinite(video.duration)) return null
    const [positionMs, durationMs] = position()
    return { itemId: id, positionMs, durationMs, paused: video.paused }
  }
  localPlayer.pause = () => video?.pause()
  localPlayer.resume = () => video?.play().catch(() => {})
  localPlayer.seek = (ms) => {
    if (video && group?.files.length === 1) seekFile(ms)
  }
  localPlayer.next = () => {
    if (upNext) playNext()
  }
  const castPosition = () => (video && Number.isFinite(video.duration) ? position()[0] : resumeMs)
  const itemLabel = (i) => (i.episode !== null && i.episode !== undefined ? `${i.episode}. ${i.title}` : i.title)

  // The browser cannot play the file (container or codec, typically MKV with HEVC/DTS): a clear message instead of a black area.
  function failed() {
    smooth.error = video?.error ? `media ${video.error.code}: ${video.error.message || ''}`.trim() : 'unsupported'
    if (fallback()) return
    unsupported = true
    startCountdown() // skip an unplayable item in the queue (kids do not get stuck on an error message)
  }

  /** The next step after a failure: direct → HLS (the video is copied when possible) → video transcoding. false = nowhere to go. */
  function fallback(videoUnsupported = false) {
    if (forced || hlsInfo?.mode === 'transcode' || step >= 2) return false
    // Video the browser cannot decode is not helped by remuxing either – transcode right away.
    const next = hlsInfo || videoUnsupported ? 2 : 1
    restartStream(() => (step = next))
    return true
  }

  // A safeguard: the browser reports a codec (e.g. HEVC 10-bit in Chrome on Linux), playback formally runs,
  // time passes, but not a single frame arrives – a black picture. After a few seconds without frames it moves to transcoding.
  const FRAME_CHECK_MS = 4000
  let frameTimer = null
  function watchFrames() {
    clearTimeout(frameTimer)
    const v = video
    if (!v || !file?.mediaInfo?.video) return
    const at = v.currentTime
    frameTimer = setTimeout(() => {
      if (video !== v || v.paused || v.currentTime - at < 2) return
      const frames = v.getVideoPlaybackQuality?.().totalVideoFrames
      if (v.videoWidth === 0 || frames === 0) fallback(true)
    }, FRAME_CHECK_MS)
  }

  const title = $derived(detail ? detail.item.title : '')
  // Subtitles converted to WebVTT; forced ones (translation of foreign-language passages) turn on by themselves.
  // External subtitles (files next to the video) + text subtitles embedded in the video (the server converts them to WebVTT).
  const TEXT_SUBS = ['subrip', 'srt', 'ass', 'ssa', 'mov_text', 'webvtt', 'text']
  const tracks = $derived([
    ...(detail?.subtitles.filter((s) => s.vtt) ?? []),
    ...(file?.mediaInfo?.subtitles ?? [])
      .map((s, i) => ({ id: `e${i}`, vtt: `/api/v1/files/${file.id}/subtitles/${i}`, language: s.language, forced: s.forced, sdh: false, embedded: true, codec: s.codec }))
      .filter((s) => TEXT_SUBS.includes(s.codec)),
  ])
  const defaultTrack = $derived(tracks.find((s) => s.forced)?.id ?? null)
  const languageName = (code) => {
    if (code === 'mul') return tx.player.multipleLanguages
    try {
      return code ? new Intl.DisplayNames([navigator.language || 'cs'], { type: 'language' }).of(code) : '?'
    } catch {
      return code
    }
  }
  const trackLabel = (s) => [languageName(s.language), s.forced && tx.browse.forced, s.sdh && tx.browse.sdh, s.embedded && tx.player.embedded].filter(Boolean).join(' · ')

  // Subtitle appearance: stored in the browser, applied through ::cue.
  const CUE_KEY = 'lumaframe.subtitleStyle'
  let cue = $state(readCue())
  function readCue() {
    try {
      return { size: 'm', colour: 'white', background: 'shadow', ...JSON.parse(localStorage.getItem(CUE_KEY) ?? '{}') }
    } catch {
      return { size: 'm', colour: 'white', background: 'shadow' }
    }
  }
  function setCue(change) {
    cue = { ...cue, ...change }
    try {
      localStorage.setItem(CUE_KEY, JSON.stringify(cue))
    } catch {
      /* applies until the page closes */
    }
  }
  const cueCss = $derived(
    `video::cue { font-size: ${{ s: '1.4vw', m: '2vw', l: '2.7vw', xl: '3.5vw' }[cue.size]}; color: ${cue.colour === 'yellow' ? '#ffe14d' : '#fff'}; ` +
      `background: ${{ none: 'transparent', shadow: 'transparent', box: 'rgba(0,0,0,0.75)' }[cue.background]}; ` +
      `text-shadow: ${cue.background === 'shadow' ? '0 0 4px #000, 0 0 4px #000, 1px 1px 2px #000' : 'none'}; }`,
  )
  onDestroy(() => {
    localPlayer.state = localPlayer.pause = localPlayer.resume = localPlayer.seek = localPlayer.next = null
    clearTimeout(frameTimer)
    clearTimeout(seekTimer)
    clearInterval(timer)
    save(true, 'stopped')
    stopHls()
  })
  syncQueue(id)
  load()
</script>

<svelte:head>{@html `<style>${cueCss}</style>`}</svelte:head>
<svelte:window onbeforeunload={() => save(true)} onkeydown={(e) => e.key === 'Escape' && !video && history.back()} />

<section class="player">
  <header class="player-head">
    <button class="link" onclick={() => history.back()}>← {tx.play.back}</button>
    <strong>{#if detail?.seriesTitle}{detail.seriesTitle} · {/if}{title}</strong>
    {#if group?.label}<span class="badge">{group.label}</span>{/if}
    {#if together.code}
      <button class="badge together-badge" onclick={() => (togetherOpen = true)} title={tx.together.title}>
        <Icon name="users" size={14} /> {together.code} · {together.room?.members.length ?? 1}
      </button>
      {#if together.room?.by && ['play', 'pause', 'seek', 'join', 'leave'].includes(together.room.action)}
        <span class="muted small" role="status">{tx.together.actions[together.room.action].replace('{name}', together.room.by)}</span>
      {/if}
    {/if}
    {#if group && group.files.length > 1 && part !== null}<span class="muted small">{tx.play.partOf.replace('{n}', part + 1).replace('{total}', group.files.length)}</span>{/if}
    {#if queue.index >= 0}
      <span class="queue-nav">
        {#if queue.shuffle}<span class="muted small" title={tx.play.shuffle}>⤨</span>{/if}
        <span class="muted small">{tx.play.queuePos.replace('{i}', queue.index + 1).replace('{n}', queue.items.length)}</span>
        <button class="small-btn glass" disabled={!previous} onclick={() => goTo(previous)} aria-label={tx.play.previous}>⏮ {tx.play.previous}</button>
        <button class="small-btn glass" disabled={!upNext} onclick={playNext} aria-label={tx.play.next}>{tx.play.next} ⏭</button>
      </span>
    {/if}
  </header>
  {#if upNext && (countdown !== null || (nextOffered && !offerDismissed))}
    <div class="upnext" role="status">
      {#if upNext.image}<img src="{upNext.image}?width=320" alt="" />{/if}
      <div>
        <span class="muted small">{tx.play.upNext.replace('{n}', countdown ?? nextIn)}</span>
        <strong>{itemLabel(upNext)}</strong>
        <span class="row">
          <button class="primary small-btn" onclick={playNext}>▶ {tx.play.playNow}</button>
          <button class="small-btn glass" onclick={dismissNext}>{tx.play.cancel}</button>
        </span>
      </div>
    </div>
  {/if}
  {#if error}
    <p class="error banner" role="alert">{error}</p>
  {:else if unsupported}
    <div class="player-message">
      <h2>{tx.play.unsupported}</h2>
      <p class="muted">{tx.play.unsupportedHint}</p>
      {#if file}<p><code class="small">{file.name}</code></p>{/if}
      <ReportProblem {tx} title={problemTitle} read={() => [[tx.player.reportError, tx.play.unsupported], ...details()]} />
    </div>
  {:else if file && !playDirect && decision && (hlsError || !hlsInfo)}
    <div class="player-message">
      {#if hlsError}
        <h2>{decision.mode === 'remux' ? tx.play.needsRemux : tx.play.needsTranscode}</h2>
        <ul class="plain reasons">{#each decision.reasons as r}<li>{reasonText(r)}</li>{/each}</ul>
        <p class="error">{hlsError}</p>
        <button onclick={() => (forced = true)}>{tx.play.tryDirect}</button>
        <ReportProblem {tx} title={problemTitle} read={() => [[tx.player.reportError, hlsError], ...details()]} />
      {:else}
        <p class="muted">{decision.mode === 'remux' ? tx.play.preparingRemux : tx.play.preparingTranscode}</p>
      {/if}
    </div>
  {:else if file && (playDirect || hlsInfo)}
    <div class="pv" bind:this={stage}>
    <!-- svelte-ignore a11y_media_has_caption (subtitles are <track> tracks when the item has them) -->
    <video
      bind:this={video}
      src={hlsInfo ? undefined : `/api/v1/files/${file.id}/stream`}
      playsinline
      preload="metadata"
      onloadedmetadata={seekToResume}
      onplaying={onPlaying}
      onwaiting={onWaiting}
      onseeking={() => (seeking = true)}
      onseeked={() => { seeking = false; reportLocal('seek') }}
      ontimeupdate={timeUpdate}
      onplay={() => { save(true, 'playing'); reportLocal('play') }}
      onpause={() => { save(true, 'paused'); reportLocal('pause') }}
      onended={ended}
      onerror={failed}
      crossorigin="use-credentials"
    >
      {#each tracks as s (s.id)}
        <track kind="subtitles" src={s.vtt} srclang={s.language ?? undefined} label={trackLabel(s)} default={s.id === defaultTrack} />
      {/each}
    </video>
    {#if mutedAutoplay}<button class="unmute" onclick={unmute}><Icon name="mute" size={18} /> {tx.player.unmute}</button>{/if}
    {#if video && stage}
      <PlayerControls {tx} {video} container={host ?? stage} {chapters} {details} {health} reportTitle={problemTitle} hasNext={!!upNext} onNext={playNext} bind:sleepAfterVideo
        {audioTracks} {audioIndex} onAudio={chooseAudio} {quality} onQuality={chooseQuality} {cue} onCue={setCue}
        preview={previewUrl} {skipOffer} offset={fileOffset / 1000} total={hlsInfo?.mode === 'remux' ? fileLength / 1000 : 0} onSeek={hlsInfo?.mode === 'remux' ? (s) => seekFile(s * 1000) : null} {segments} onSegment={admin && detail?.item.kind === 'episode' ? setSegment : null}
        onList={detail?.seriesId ? () => (listOpen = !listOpen) : null} listLabel={tx.player.episodeList} {listOpen} onCast={openCast} onTogether={() => (togetherOpen = true)} onBookmark={addBookmark} />
      {#if bookmarked}<p class="player-toast" role="status">{bookmarked}</p>{/if}
      {#if detail?.seriesId}<EpisodePanel {tx} {detail} bind:open={listOpen} onSelect={selectEpisode} />{/if}
    {/if}
    </div>
  {:else if detail}
    <p class="muted">{tx.play.noFile}</p>
  {/if}
  {#if togetherOpen}<TogetherDialog {tx} itemId={id} position={castPosition} onclose={() => (togetherOpen = false)} />{/if}
  {#if casting}<CastPicker {tx} itemId={id} position={castPosition} onsent={() => save(true)} onclose={() => (casting = false)} />{/if}
</section>
