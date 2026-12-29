<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- The player's custom control bar: the same in all browsers. The browser still decodes the video (<video>, hls.js). -->
<script>
  import Icon from './Icon.svelte'
  import PlaybackInfo from './PlaybackInfo.svelte'
  import { clock } from './i18n.js'
  import { onDestroy, untrack } from 'svelte'

  let {
    tx,
    video,
    container,
    chapters = [],
    info = '',
    /** Playback details: () => [[label, value]]; read every second while the menu is open. */
    details = null,
    /** Playback progress (PlaybackHealth) kept by the player. */
    health,
    /** What is playing – the title for a problem report. */
    reportTitle = '',
    /** Live TV: the guide panel after switching the channel – whether it is enabled and toggling. */
    programmePanel = false,
    onProgrammePanel = null,
    /** Out: the bar is visible and no menu is open (the guide panel shows with it). */
    barShown = $bindable(false),
    hasNext = false,
    onNext = () => {},
    sleepAfterVideo = $bindable(false),
    onBack = () => history.back(),
    /** The label of the Back arrow at the top left (live TV); empty = no arrow. */
    backLabel = '',
    /** Favourite channel: true / false and toggling; null = no heart. */
    favorite = null,
    onFavorite = () => {},
    /** Scene bookmark at the current place; null = not offered (live TV). */
    onBookmark = null,
    audioTracks = [],
    audioIndex = 0,
    onAudio = () => {},
    quality = 0,
    onQuality = null,
    cue = { size: 'm', colour: 'white', background: 'shadow' },
    /** Live TV: no slider, skipping or speed; the ↑↓ arrows switch channels in the live TV player. */
    live = false,
    /** Live TV: the range where seeking is possible ({start, end} in s, end = the "live" place); null = none now. */
    liveRange = null,
    /** Live TV: how many seconds the viewer is behind live (0 = live). */
    behind = $bindable(0),
    /** Subtitles outside <track> (shaka for add-on VOD): [{index, label}]; null = tracks from the video element. */
    subtitleTracks = null,
    subtitleIndex = -1,
    onSubtitle = () => {},
    /** Subtitle appearance; null = the player cannot change it (live TV, add-ons). */
    onCue = null,
    /** The stream tracks are already detected; until then the audio and subtitle menu shows "detecting". */
    tracksReady = true,
    /** Live TV: switching to the neighbouring channel (-1 / 1). */
    onChannel = null,
    /** Live TV: back to the previously watched channel; null = none. */
    onLast = null,
    /** A list over the picture (channels, episodes): opening / closing, the label and whether it is open. */
    onList = null,
    listLabel = '',
    listOpen = false,
    /** Channel sources for manual choice: [{index, label}]. */
    sources = [],
    sourceIndex = 0,
    onSource = () => {},
    /** A stream that does not start at the beginning of the file and is still being created (remux): the start and the real duration in s, seeking. */
    offset = 0,
    total = 0,
    onSeek = null,
    /** A picture preview for a time on the axis: ms → the image address; null = no previews. */
    preview = null,
    /** A segment that can be skipped: {label, skip}; null = none now. */
    skipOffer = null,
    /** Administrator: saving an intro / credits mark (kind, {startMs, endMs} or null); null = no permission. */
    segments = null,
    onSegment = null,
    /** Play on another device; null = do not offer. */
    onCast = null,
    onTogether = null,
  } = $props()
  const QUALITIES = [0, 1920, 1280, 854]

  let playing = $state(false)
  let time = $state(0)
  let duration = $state(0)
  let buffered = $state(0)
  let volume = $state(1)
  let muted = $state(false)
  let rate = $state(1)
  let visible = $state(true)
  let menu = $state(null) // 'subtitles' | 'chapters' | 'speed' | 'sleep' | 'info'
  let fullscreen = $state(!!document.fullscreenElement)
  // A timeline preview: the frame is requested only after the pointer briefly stops, not for every pixel.
  const PREVIEW_STEP = 10
  let hover = $state(null) // {left, time}
  // Time shift: the live TV axis goes from the oldest stored segment to "live". A short range is not shown.
  const SHIFT_MIN = 30
  const LIVE_SLACK = 15
  let range = $state(null)
  const shiftable = $derived(live && !!range && range.end - range.start > SHIFT_MIN)
  const delayed = $derived(shiftable && range.end - time > LIVE_SLACK)
  const shiftSpan = $derived(range ? range.end - range.start : 0)
  $effect(() => {
    behind = delayed ? Math.round(range.end - time) : 0
  })
  $effect(() => {
    if (!live || !liveRange) return
    const t = setInterval(() => (range = liveRange()), 1000)
    return () => clearInterval(t)
  })
  const goLive = () => {
    if (!shiftable) return
    video.currentTime = range.end
    video.play()
  }
  let frame = $state('')
  let frameTimer = null
  function seekHover(e) {
    const length = live ? shiftSpan : duration
    if (!length) return
    const box = e.currentTarget.getBoundingClientRect()
    const x = Math.min(box.width, Math.max(0, e.clientX - box.left))
    const at = (x / box.width) * length
    hover = { left: Math.min(box.width - 125, Math.max(125, x)), time: at }
    if (!preview) return
    const url = preview(Math.floor(at / PREVIEW_STEP) * PREVIEW_STEP * 1000)
    if (url === frame) return
    clearTimeout(frameTimer)
    frameTimer = setTimeout(() => (frame = url), 120)
  }
  function seekLeave() {
    hover = null
    clearTimeout(frameTimer)
  }
  // Intro and credits marks: the start is remembered, the end saves the segment.
  let markStart = $state(null)
  function mark(kind, end) {
    const now = Math.round(time * 1000)
    if (!end) markStart = { kind, at: now }
    else if (markStart?.kind === kind && now > markStart.at) {
      onSegment(kind, { startMs: markStart.at, endMs: now })
      markStart = null
    }
  }
  let tracks = $state([])
  let activeTrack = $state(-1)
  let subtitleShift = $state(0)
  // Picture: fit / zoom (crop the edges) / stretch
  const FITS = ['contain', 'cover', 'fill']
  let fit = $state('contain')
  const cycleFit = () => {
    fit = FITS[(FITS.indexOf(fit) + 1) % FITS.length]
    video.style.objectFit = fit
  }
  let sleepAt = $state(null) // time (ms) when playback stops
  let sleepLeft = $state(0)
  let hideTimer = null
  let sleepTimer = null

  const SPEEDS = [0.75, 1, 1.25, 1.5, 2]
  // Subtitles from a custom source (shaka) take priority over the video element tracks.
  const shownTracks = $derived(subtitleTracks ?? tracks)
  const shownTrack = $derived(subtitleTracks ? subtitleIndex : activeTrack)
  const SKIP = 10

  // Player state → bar (<video> events).
  $effect(() => {
    const v = video
    if (!v) return
    const sync = () => {
      playing = !v.paused && !v.ended
      time = v.currentTime + offset
      if (seekTarget !== null && Math.abs(time - seekTarget) < 2) seekTarget = null
      duration = total || (Number.isFinite(v.duration) ? v.duration : 0)
      buffered = v.buffered.length ? v.buffered.end(v.buffered.length - 1) + offset : 0
      volume = v.volume
      muted = v.muted
      rate = v.playbackRate
    }
    const events = ['play', 'pause', 'timeupdate', 'durationchange', 'progress', 'volumechange', 'ratechange', 'ended', 'loadedmetadata']
    events.forEach((e) => v.addEventListener(e, sync))
    const readTracks = () => {
      tracks = [...v.textTracks].map((t, i) => ({ index: i, label: t.label || t.language || `#${i + 1}` }))
      activeTrack = [...v.textTracks].findIndex((t) => t.mode === 'showing')
    }
    v.textTracks.addEventListener('addtrack', readTracks)
    // A new video = new subtitles without an offset
    const resetShift = () => (subtitleShift = 0)
    v.addEventListener('emptied', resetShift)
    v.textTracks.addEventListener('change', readTracks)
    readTracks()
    sync()
    return () => {
      events.forEach((e) => v.removeEventListener(e, sync))
      v.textTracks.removeEventListener('addtrack', readTracks)
      v.removeEventListener('emptied', resetShift)
      v.textTracks.removeEventListener('change', readTracks)
    }
  })

  const toggle = () => (video.paused || video.ended ? video.play() : video.pause())
  let seekTarget = $state(null) // where it seeks to, before the stream gets there
  const shownTime = $derived(seekTarget ?? time)
  function seekTo(seconds) {
    if (live) {
      if (!shiftable) return
      time = Math.max(range.start, Math.min(range.end, seconds)) // right away, so quick arrow presses add up
      video.currentTime = time
      return
    }
    const to = Math.max(0, Math.min(duration || Infinity, seconds))
    if (!onSeek) {
      video.currentTime = to
      return
    }
    seekTarget = to
    onSeek(to)
  }
  const skip = (s) => seekTo(shownTime + s)
  const seek = (e) => seekTo(Number(e.currentTarget.value))
  function setVolume(e) {
    video.volume = Number(e.currentTarget.value)
    video.muted = video.volume === 0
  }
  const toggleMute = () => (video.muted = !video.muted)
  function setRate(r) {
    video.playbackRate = r
    menu = null
  }
  function setTrack(index) {
    if (subtitleTracks) {
      onSubtitle(index)
      menu = null
      return
    }
    ;[...video.textTracks].forEach((t, i) => (t.mode = i === index ? 'showing' : 'disabled'))
    activeTrack = index
    menu = null
  }
  // Subtitle offset: shifts the times of all loaded subtitles (<track>), positive = subtitles later.
  function shiftSubtitles(delta) {
    for (const t of video.textTracks) {
      const mode = t.mode
      if (mode === 'disabled') t.mode = 'hidden'
      for (const c of t.cues ?? []) {
        c.startTime = Math.max(0, c.startTime + delta)
        c.endTime = Math.max(c.startTime, c.endTime + delta)
      }
      t.mode = mode
    }
    subtitleShift = Math.round((subtitleShift + delta) * 10) / 10
  }
  function toggleSubtitles() {
    setTrack(shownTrack >= 0 ? -1 : shownTracks.length ? shownTracks[0].index : -1)
  }
  function jump(ms) {
    seekTo(ms / 1000)
    menu = null
  }
  async function toggleFullscreen() {
    try {
      if (document.fullscreenElement) await document.exitFullscreen()
      else await container.requestFullscreen()
    } catch {
      /* the browser did not allow full screen */
    }
  }
  async function pip() {
    try {
      if (document.pictureInPictureElement) await document.exitPictureInPicture()
      else await video.requestPictureInPicture()
    } catch {
      /* picture in picture is not available */
    }
  }
  const pipAvailable = typeof document !== 'undefined' && document.pictureInPictureEnabled

  // Sleep timer: a pause after N minutes; "after this video" = do not continue with the next one after the end.
  function setSleep(minutes) {
    clearInterval(sleepTimer)
    sleepAfterVideo = minutes === 'video'
    sleepAt = typeof minutes === 'number' ? Date.now() + minutes * 60000 : null
    if (sleepAt) {
      sleepTimer = setInterval(() => {
        sleepLeft = Math.max(0, sleepAt - Date.now())
        if (sleepLeft === 0) {
          video.pause()
          clearInterval(sleepTimer)
          sleepAt = null
        }
      }, 1000)
      sleepLeft = minutes * 60000
    }
    menu = null
  }
  const sleepLabel = $derived(sleepAfterVideo ? tx.player.sleepVideo : sleepAt ? tx.player.sleepIn.replace('{t}', clock(sleepLeft)) : '')

  // The bar hides after 3 s of inactivity (only while playing and no menu is open).
  function wake() {
    visible = true
    clearTimeout(hideTimer)
    hideTimer = setTimeout(() => {
      if (playing && !menu && !listOpen) visible = false
    }, 3000)
  }
  $effect(() => {
    if (!playing || menu || listOpen) visible = true
    else wake()
  })

  function key(e) {
    // Esc: first close the menu, then full screen (the browser ends it itself), only then leave the player
    if (e.key === 'Escape') {
      e.preventDefault()
      if (menu) menu = null
      else if (listOpen) onList()
      else if (!document.fullscreenElement) onBack()
      return
    }
    if (e.target instanceof HTMLInputElement && e.target.type !== 'range') return
    // Ctrl/Alt/Cmd + a letter belongs to the browser (Ctrl+F search, Ctrl+P print)
    if (e.ctrlKey || e.metaKey || e.altKey) return
    // space / Enter on a bar button "clicks" it itself – do not toggle a second time
    if ((e.key === ' ' || e.key === 'Enter') && e.target instanceof HTMLButtonElement) return
    const actions = {
      ' ': toggle,
      k: toggle,
      ArrowLeft: () => skip(-SKIP),
      ArrowRight: () => skip(SKIP),
      ArrowUp: () => (video.volume = Math.min(1, video.volume + 0.1)),
      ArrowDown: () => (video.volume = Math.max(0, video.volume - 0.1)),
      f: toggleFullscreen,
      m: toggleMute,
      c: toggleSubtitles,
      n: () => hasNext && onNext(),
      p: () => pipAvailable && pip(),
      z: cycleFit,
      '<': () => stepRate(-1),
      '>': () => stepRate(1),
      a: () => open('audio'),
      t: () => open('subtitles'),
      i: () => open('info'),
      e: () => onProgrammePanel?.(),
      h: () => favorite !== null && onFavorite(),
      l: () => onList && toggleList(),
      b: () => onLast?.(),
      s: () => sources.length > 1 && open('source'),
      '?': () => open('keys'),
    }
    if (live) {
      ['ArrowUp', 'ArrowDown', '<', '>', 'n', ...(shiftable ? [] : ['ArrowLeft', 'ArrowRight'])].forEach((k) => delete actions[k])
      if (shiftable) actions.End = goLive
    }
    const action = actions[e.key]
    if (action) {
      e.preventDefault()
      action()
      wake()
    }
  }

  function stepRate(dir) {
    const i = SPEEDS.indexOf(rate)
    const next = SPEEDS[Math.min(SPEEDS.length - 1, Math.max(0, (i < 0 ? SPEEDS.indexOf(1) : i) + dir))]
    if (next !== undefined) setRate(next)
  }
  function toggleList() {
    menu = null
    onList()
  }
  $effect(() => {
    barShown = visible && !menu
  })
  // A narrow player: when the bar wraps, one row stays and the rest is in the More menu. The width at which it did not fit
  // is remembered; on a larger one (full screen in landscape) the full bar is tried again.
  let root = $state(null)
  let row = $state(null)
  let width = $state(0)
  let wrapsAt = $state(0)
  const compact = $derived(width > 0 && width <= wrapsAt)
  $effect(() => {
    if (!root || !row) return
    const measure = () => {
      width = root.clientWidth
      const first = row.firstElementChild
      if (!compact && first && row.offsetHeight > first.offsetHeight * 1.5) wrapsAt = Math.max(wrapsAt, width)
    }
    const observer = new ResizeObserver(() => untrack(measure))
    observer.observe(root)
    observer.observe(row)
    return () => observer.disconnect()
  })
  /** The More menu: [icon, label, action, enabled]; actions that open another menu stay in it. */
  const more = $derived(
    [
      onList && ['episodes', listLabel, toggleList, false],
      hasNext && !live && ['skip-next', tx.play.next, onNext, false],
      onLast && ['last', tx.player.channelLast, onLast, false],
      ['language', value(tx.player.audio, audioTracks.find((a) => a.index === audioIndex)?.label), () => (menu = 'audio'), false],
      ['subtitles', value(tx.player.subtitles, shownTracks.find((t) => t.index === shownTrack)?.label ?? tx.player.off), () => (menu = 'subtitles'), false],
      sources.length > 1 && ['layers', value(tx.player.source, sources[sourceIndex]?.label), () => (menu = 'source'), false],
      onQuality && ['general', value(tx.player.auto, quality ? tx.player.qualities[quality] : tx.player.original), () => (menu = 'quality'), false],
      chapters.length && ['book', tx.player.chapters, () => (menu = 'chapters'), false],
      !live && ['speed', value(tx.player.speed, `${rate}×`), () => (menu = 'speed'), false],
      ['moon', value(tx.player.sleep, sleepLabel), () => (menu = 'sleep'), !!sleepLabel],
      favorite !== null && ['heart', tx.favorites.station, onFavorite, favorite],
      onBookmark && ['bookmark', tx.bookmarks.add, onBookmark, false],
      onProgrammePanel && ['guide', value(tx.player.programmePanel, programmePanel ? tx.player.on : tx.player.off), onProgrammePanel, programmePanel],
      onSegment && ['edit', tx.player.marks, () => (menu = 'segments'), false],
      ['info', tx.player.info, () => (menu = 'info'), false],
      ['fit', value(tx.player.fit, tx.player.fits[fit]), cycleFit, false],
      pipAvailable && ['pip', tx.player.pip, pip, false],
      onCast && ['cast', tx.cast.button, onCast, false],
      onTogether && ['users', tx.together.title, onTogether, false],
    ].filter(Boolean),
  )
  function value(label, now) {
    return now ? `${label}: ${now}` : label
  }
  function choose(action) {
    menu = null
    action()
  }
  const open = (name) => (menu = menu === name ? null : name)
  // The button label including the shortcut – shown on mouse hover.
  const hint = (label, key) => (key ? `${label} (${key})` : label)

  const chapterAt = $derived(chapters.findLast((c) => c.startMs / 1000 <= time) ?? null)
  onDestroy(() => {
    clearTimeout(hideTimer)
    clearInterval(sleepTimer)
    clearTimeout(frameTimer)
  })
</script>

<svelte:window onkeydown={key} />
<svelte:document onfullscreenchange={() => (fullscreen = !!document.fullscreenElement)} />

<!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions (the window handles keyboard control) -->
<div class="pc" class:compact bind:this={root} class:hidden={!visible} onmousemove={wake} ontouchstart={wake}>
  <div class="pc-surface" onclick={() => (menu ? (menu = null) : toggle())} ondblclick={toggleFullscreen}></div>
  {#if !playing}<button class="pc-big" onclick={toggle} aria-label={tx.player.play} title={hint(tx.player.play, 'K')}><Icon name="play" size={40} /></button>{/if}

  {#if backLabel}<button class="pc-back" onclick={onBack} aria-label={backLabel} title={hint(backLabel, 'Esc')}><Icon name="back" size={26} /></button>{/if}

  {#if menu}
    {#if compact}<div class="pc-shade" onclick={() => (menu = null)}></div>{/if}
    <div class="pc-menu" class:pc-menu-info={menu === 'info'} role="menu">
      {#if compact && menu !== 'more'}<button class="pc-menu-back" onclick={() => (menu = 'more')}><Icon name="back" size={20} /> {tx.player.more}</button>{/if}
      {#if menu === 'more'}
        {#each more as [icon, label, action, on] (icon)}<button role="menuitem" class="pc-menu-item" class:on onclick={() => choose(action)}><Icon name={icon} size={22} /><span>{label}</span></button>{/each}
      {/if}
      {#if menu === 'subtitles' && !shownTracks.length}
        <span class="pc-menu-head">{tx.player.subtitles}</span>
        <p class="pc-info">{tracksReady ? tx.player.noSubtitles : tx.player.tracksLoading}</p>
      {:else if menu === 'subtitles'}
        <span class="pc-menu-head">{tx.player.subtitles}</span>
        <button role="menuitemradio" aria-checked={shownTrack < 0} class:on={shownTrack < 0} onclick={() => setTrack(-1)}>{tx.player.off}</button>
        {#each shownTracks as t (t.index)}<button role="menuitemradio" aria-checked={shownTrack === t.index} class:on={shownTrack === t.index} onclick={() => setTrack(t.index)}>{t.label}</button>{/each}
        {#if !subtitleTracks}
          <span class="pc-menu-head">{tx.player.subtitleShift}</span>
          <span class="pc-choice"><button onclick={() => shiftSubtitles(-0.5)} aria-label={tx.player.subtitleEarlier} title={tx.player.subtitleEarlier}>−{(0.5).toLocaleString(tx.code)} s</button><span class="pc-shift">{subtitleShift > 0 ? '+' : ''}{subtitleShift.toLocaleString(tx.code)} s</span><button onclick={() => shiftSubtitles(0.5)} aria-label={tx.player.subtitleLater} title={tx.player.subtitleLater}>+{(0.5).toLocaleString(tx.code)} s</button></span>
        {/if}
        {#if onCue}
        <span class="pc-menu-head">{tx.player.subtitleLook}</span>
        <span class="pc-choice">{#each ['s', 'm', 'l', 'xl'] as v (v)}<button class:on={cue.size === v} onclick={() => onCue({ size: v })}>{tx.player.sizes[v]}</button>{/each}</span>
        <span class="pc-choice">{#each ['white', 'yellow'] as v (v)}<button class:on={cue.colour === v} onclick={() => onCue({ colour: v })}>{tx.player.colours[v]}</button>{/each}</span>
        <span class="pc-choice">{#each ['shadow', 'box'] as v (v)}<button class:on={cue.background === v} onclick={() => onCue({ background: v })}>{tx.player.backgrounds[v]}</button>{/each}</span>
        {/if}
      {:else if menu === 'audio'}
        <span class="pc-menu-head">{tx.player.audio}</span>
        {#if !audioTracks.length}<p class="pc-info">{tracksReady ? tx.player.oneAudio : tx.player.tracksLoading}</p>{/if}
        {#each audioTracks as a (a.index)}<button role="menuitemradio" aria-checked={audioIndex === a.index} class:on={audioIndex === a.index} onclick={() => { menu = null; onAudio(a.index) }}>{a.label}</button>{/each}
      {:else if menu === 'source'}
        <span class="pc-menu-head">{tx.player.source}</span>
        {#each sources as s (s.index)}<button role="menuitemradio" aria-checked={sourceIndex === s.index} class:on={sourceIndex === s.index} onclick={() => { menu = null; onSource(s.index) }}>{s.label}</button>{/each}
      {:else if menu === 'quality'}
        <span class="pc-menu-head">{tx.player.auto}</span>
        {#each QUALITIES as q (q)}<button role="menuitemradio" aria-checked={quality === q} class:on={quality === q} onclick={() => { menu = null; onQuality(q) }}>{q ? tx.player.qualities[q] : tx.player.original}</button>{/each}
      {:else if menu === 'chapters'}
        {#each chapters as c, i (i)}<button role="menuitem" class:on={chapterAt === c} onclick={() => jump(c.startMs)}><span class="muted">{clock(c.startMs)}</span> {c.title ?? tx.player.chapter.replace('{n}', i + 1)}</button>{/each}
      {:else if menu === 'speed'}
        {#each SPEEDS as s (s)}<button role="menuitemradio" aria-checked={rate === s} class:on={rate === s} onclick={() => setRate(s)}>{s === 1 ? tx.player.normal : `${s}×`}</button>{/each}
      {:else if menu === 'sleep'}
        <button role="menuitemradio" aria-checked={!sleepAt && !sleepAfterVideo} class:on={!sleepAt && !sleepAfterVideo} onclick={() => setSleep(null)}>{tx.player.off}</button>
        <button role="menuitemradio" aria-checked={sleepAfterVideo} class:on={sleepAfterVideo} onclick={() => setSleep('video')}>{tx.player.sleepVideo}</button>
        {#each [15, 30, 60] as m (m)}<button role="menuitem" onclick={() => setSleep(m)}>{tx.player.sleepMinutes.replace('{n}', m)}</button>{/each}
      {:else if menu === 'keys'}
        <span class="pc-menu-head">{tx.player.keys}</span>
        <dl class="pc-keys">{#each live ? tx.player.keyListLive : tx.player.keyList as [k, what] (k)}<dt><kbd>{k}</kbd></dt><dd>{what}</dd>{/each}</dl>
      {:else if menu === 'segments'}
        <span class="pc-menu-head">{tx.player.marks}</span>
        {#each ['intro', 'credits'] as kind (kind)}
          {@const s = segments?.find((x) => x.kind === kind)}
          <p class="pc-info"><strong>{tx.player.segmentNames[kind]}</strong>: {s ? `${clock(s.startMs)} – ${clock(s.endMs)}${s.manual ? ` (${tx.player.markManual})` : ''}` : tx.player.markNone}</p>
          <span class="pc-choice">
            <button class:on={markStart?.kind === kind} onclick={() => mark(kind, false)}>{tx.player.markStart}</button>
            <button disabled={markStart?.kind !== kind} onclick={() => mark(kind, true)}>{tx.player.markEnd}</button>
            <button disabled={!s} onclick={() => onSegment(kind, null)}>{tx.player.markRemove}</button>
          </span>
        {/each}
        {#if markStart}<p class="pc-info">{tx.player.markHint.replace('{t}', clock(markStart.at))}</p>{/if}
      {:else if menu === 'info'}
        <span class="pc-menu-head">{tx.player.info}</span>
        {#if info}<p class="pc-info">{info}</p>{/if}
        <PlaybackInfo {tx} {video} {health} {details} title={reportTitle} {audioTracks} {audioIndex} subtitles={shownTracks} subtitleIndex={shownTrack} {tracksReady} />
      {/if}
    </div>
  {/if}

  {#if skipOffer}<button class="pc-skip" onclick={skipOffer.skip}>{skipOffer.label}<Icon name="skip-next" size={22} /></button>{/if}
  <div class="pc-bar">
    {#if shiftable}
    <!-- svelte-ignore a11y_no_static_element_interactions (the preview is only for the pointer, the slider controls the axis) -->
    <div class="pc-seek" onpointermove={seekHover} onpointerleave={seekLeave}>
      {#if hover}<div class="pc-preview" style="left: {hover.left}px"><span>−{clock((shiftSpan - hover.time) * 1000)}</span></div>{/if}
      <input type="range" min="0" max={shiftSpan} step="1" value={Math.min(shiftSpan, Math.max(0, time - range.start))} oninput={(e) => seekTo(range.start + Number(e.currentTarget.value))} aria-label={tx.player.position} />
    </div>
    {/if}
    {#if !live}
    <!-- svelte-ignore a11y_no_static_element_interactions (the preview is only for the pointer, the slider controls the axis) -->
    <div class="pc-seek" onpointermove={seekHover} onpointerleave={seekLeave}>
      {#if hover}<div class="pc-preview" style="left: {hover.left}px">{#if preview && frame}<img src={frame} alt="" onload={(e) => (e.currentTarget.hidden = false)} onerror={(e) => (e.currentTarget.hidden = true)} />{/if}<span>{clock(hover.time * 1000)}</span></div>{/if}
      {#each segments ?? [] as s (s.kind)}{#if duration}<span class="pc-segment" style="left: {(s.startMs / 1000 / duration) * 100}%; width: {((s.endMs - s.startMs) / 1000 / duration) * 100}%"></span>{/if}{/each}
      <div class="pc-buffer" style="width: {duration ? (buffered / duration) * 100 : 0}%"></div>
      {#each chapters as c, i (i)}{#if duration && c.startMs > 0}<span class="pc-mark" style="left: {(c.startMs / 1000 / duration) * 100}%"></span>{/if}{/each}
      <input type="range" min="0" max={duration || 0} step="0.1" value={shownTime} oninput={seek} aria-label={tx.player.position} />
    </div>
    {/if}
    {#if compact && !live}<div class="pc-times"><span>{clock(shownTime * 1000)}</span><span>{clock(duration * 1000)}</span></div>{/if}
    <div class="pc-row" bind:this={row}>
      {#snippet liveState()}
        {#if delayed}<span class="pc-time">−{clock((range.end - time) * 1000)}</span><button class="pc-golive" onclick={goLive} title={hint(tx.player.goLive, 'End')}>{tx.player.live}</button>
        {:else}<span class="pc-time pc-live">● {tx.player.live}</span>{/if}
      {/snippet}
      {#snippet tool(icon, label, key, action, on = false, opens = null)}
        <button class="pc-tool" class:on onclick={action} aria-label={label} title={hint(label, key)} aria-haspopup={opens ? 'menu' : undefined} aria-expanded={opens ? menu === opens : undefined}><Icon name={icon} size={26} /></button>
      {/snippet}
      {#if compact}
        {@render tool(playing ? 'pause' : 'play', playing ? tx.player.pause : tx.player.play, 'K', toggle)}
        {#if live && onChannel}
          {@render tool('channel-up', tx.player.channelUp, '↑', () => onChannel(-1))}
          {@render tool('channel-down', tx.player.channelDown, '↓', () => onChannel(1))}
        {/if}
        {#if !live}
          {@render tool('back-10', tx.player.back10, '←', () => skip(-SKIP))}
          {@render tool('forward-10', tx.player.forward10, '→', () => skip(SKIP))}
        {/if}
        {#if live}{@render liveState()}{/if}
        <span class="pc-grow"></span>
        {@render tool(muted || volume === 0 ? 'mute' : 'volume', muted ? tx.player.unmute : tx.player.mute, 'M', toggleMute, muted)}
        {@render tool('more', tx.player.more, '', () => open('more'), false, 'more')}
        {@render tool(fullscreen ? 'shrink' : 'expand', tx.player.fullscreen, 'F', toggleFullscreen)}
      {:else}
      {@render tool(playing ? 'pause' : 'play', playing ? tx.player.pause : tx.player.play, 'K', toggle)}
      {#if live && onChannel}
        {@render tool('channel-up', tx.player.channelUp, '↑', () => onChannel(-1))}
        {@render tool('channel-down', tx.player.channelDown, '↓', () => onChannel(1))}
      {/if}
      {#if onLast}{@render tool('last', tx.player.channelLast, 'B', onLast)}{/if}
      {#if onList && live}{@render tool('episodes', listLabel, 'L', toggleList, listOpen)}{/if}
      {#if onProgrammePanel}{@render tool('guide', `${tx.player.programmePanel}: ${programmePanel ? tx.player.on : tx.player.off.toLocaleLowerCase(tx.code)}`, 'E', onProgrammePanel, programmePanel)}{/if}
      {#if favorite !== null}<button class="pc-tool pc-fav" class:on={favorite} aria-pressed={favorite} onclick={onFavorite} aria-label={tx.favorites.station} title={hint(tx.favorites.station, 'H')}><Icon name="heart" size={26} /></button>{/if}
      {#if !live || shiftable}
        {@render tool('back-10', tx.player.back10, '←', () => skip(-SKIP))}
        {@render tool('forward-10', tx.player.forward10, '→', () => skip(SKIP))}
      {/if}
      {#if onList && !live}{@render tool('episodes', listLabel, 'L', toggleList, listOpen)}{/if}
      {#if hasNext && !live}{@render tool('skip-next', tx.play.next, 'N', onNext)}{/if}
      {@render tool(muted || volume === 0 ? 'mute' : volume < 0.5 ? 'volume-low' : 'volume', muted ? tx.player.unmute : tx.player.mute, 'M', toggleMute, muted)}
      <input class="pc-volume" type="range" min="0" max="1" step="0.05" value={muted ? 0 : volume} oninput={setVolume} aria-label={tx.player.volume} title={live ? tx.player.volume : hint(tx.player.volume, '↑ ↓')} />
      {#if live}{@render liveState()}{:else}<span class="pc-time">{clock(shownTime * 1000)} / {clock(duration * 1000)}</span>{/if}
      {#if chapterAt?.title}<span class="pc-chapter muted">{chapterAt.title}</span>{/if}
      <span class="pc-grow"></span>
      {#if sleepLabel}<span class="pc-sleep muted small" title={tx.player.sleep}>{sleepLabel}</span>{/if}
      {@render tool('language', tx.player.audio, 'A', () => open('audio'), audioIndex > 0, 'audio')}
      {@render tool('subtitles', tx.player.subtitles, 'T', () => open('subtitles'), shownTrack >= 0, 'subtitles')}
      {#if sources.length > 1}{@render tool('layers', tx.player.source, 'S', () => open('source'), false, 'source')}{/if}
      {#if onQuality}{@render tool('general', `${tx.player.auto}: ${quality ? tx.player.qualities[quality] : tx.player.original}`, '', () => open('quality'), quality > 0, 'quality')}{/if}
      {#if chapters.length}{@render tool('book', tx.player.chapters, '', () => open('chapters'), false, 'chapters')}{/if}
      {#if !live}{@render tool('speed', `${tx.player.speed}: ${rate}×`, '< >', () => open('speed'), rate !== 1, 'speed')}{/if}
      {@render tool('moon', tx.player.sleep, '', () => open('sleep'), !!sleepLabel, 'sleep')}
      {#if onSegment}{@render tool('edit', tx.player.marks, '', () => open('segments'), false, 'segments')}{/if}
      {@render tool('info', tx.player.info, 'I', () => open('info'), false, 'info')}
      {@render tool('fit', `${tx.player.fit}: ${tx.player.fits[fit]}`, 'Z', cycleFit, fit !== 'contain')}
      {#if pipAvailable}{@render tool('pip', tx.player.pip, 'P', pip)}{/if}
      {#if onCast}{@render tool('cast', tx.cast.button, '', onCast)}{/if}
      {#if onTogether}{@render tool('users', tx.together.title, '', onTogether)}{/if}
      {@render tool('keyboard', tx.player.keys, '?', () => open('keys'), false, 'keys')}
      {@render tool(fullscreen ? 'shrink' : 'expand', tx.player.fullscreen, 'F', toggleFullscreen)}
      {/if}
    </div>
  </div>
</div>
