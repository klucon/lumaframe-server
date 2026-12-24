// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Ondřej Klučka
// Title versions and parts: files are grouped by version (1080p / 2160p …), sorted by part inside.

/** The resolution from the technical data when the version has no name. */
function resolution(file) {
  const w = file.mediaInfo?.video?.width
  return w ? (w >= 3200 ? '4K' : w >= 1800 ? '1080p' : w >= 1200 ? '720p' : 'SD') : null
}

/** Version groups: [{ key, label, files }] – files sorted by part; label null when there is only one version. */
/** Quality by the picture width: SD, HD (720p), FHD (1080p), 4K (UHD), 8K. */
export function qualityLabel(width) {
  if (!width) return null
  if (width >= 7000) return '8K'
  if (width >= 3200) return '4K'
  if (width >= 1700) return 'FHD'
  if (width >= 1200) return 'HD'
  return 'SD'
}

/** A poster badge: quality and HDR, e.g. "4K HDR", "4K DV", "FHD"; null = unknown (no analysis). */
export function qualityBadge(item) {
  const label = qualityLabel(item?.videoWidth)
  if (!label) return null
  const hdr = item.hdr && item.hdr !== 'SDR' ? (item.hdr.startsWith('Dolby Vision') ? 'DV' : 'HDR') : null
  return hdr ? `${label} ${hdr}` : label
}

/** Audio channels as 2.0 / 5.1 / 7.1. */
export function channelsLabel(n) {
  if (!n) return null
  return n >= 8 ? '7.1' : n >= 6 ? '5.1' : n === 1 ? 'Mono' : '2.0'
}

export function versionGroups(files) {
  const groups = new Map()
  for (const f of files) {
    const key = f.version ?? ''
    if (!groups.has(key)) groups.set(key, [])
    groups.get(key).push(f)
  }
  const list = [...groups.entries()].map(([key, fs]) => ({ key, files: [...fs].sort((a, b) => a.part - b.part) }))
  return list.map((g, i) => ({ ...g, label: list.length > 1 ? (g.key || resolution(g.files[0]) || `${i + 1}`) : null }))
}

/** Part starts in ms and the total duration; null when some part has no duration (not analysed yet). */
export function partTimeline(files) {
  const durations = files.map((f) => f.mediaInfo?.durationMs ?? null)
  if (durations.some((d) => !d)) return null
  const offsets = durations.map((_, i) => durations.slice(0, i).reduce((a, b) => a + b, 0))
  return { offsets, total: durations.reduce((a, b) => a + b, 0) }
}

/** The part and the position in it for the total position [ms]. */
export function locate(timeline, positionMs) {
  if (!timeline || !positionMs) return { part: 0, offsetMs: positionMs ?? 0 }
  let part = 0
  while (part + 1 < timeline.offsets.length && timeline.offsets[part + 1] <= positionMs) part++
  return { part, offsetMs: positionMs - timeline.offsets[part] }
}

/**
 * What this browser can play directly – detected by its own canPlayType, codec names as in ffprobe.
 * MKV is not reported (browsers do not officially support it); the player then offers "Try direct anyway".
 */
export function browserCapabilities() {
  const v = document.createElement('video')
  const can = (type) => v.canPlayType(type) !== ''
  const pick = (map) => Object.entries(map).filter(([, type]) => can(type)).map(([name]) => name)
  return {
    containers: pick({ mp4: 'video/mp4', webm: 'video/webm', ogg: 'video/ogg' }),
    videoCodecs: pick({
      h264: 'video/mp4; codecs="avc1.640028"',
      hevc: 'video/mp4; codecs="hvc1.2.4.L153.B0"',
      av1: 'video/mp4; codecs="av01.0.08M.08"',
      vp9: 'video/webm; codecs="vp9"',
      vp8: 'video/webm; codecs="vp8"',
    }),
    audioCodecs: pick({
      aac: 'audio/mp4; codecs="mp4a.40.2"',
      opus: 'audio/webm; codecs="opus"',
      vorbis: 'audio/webm; codecs="vorbis"',
      mp3: 'audio/mpeg',
      flac: 'audio/flac',
      ac3: 'audio/mp4; codecs="ac-3"',
      eac3: 'audio/mp4; codecs="ec-3"',
    }),
    hdr: window.matchMedia?.('(dynamic-range: high)').matches ?? false,
    dolbyVision: false,
    languages: [...(navigator.languages ?? [navigator.language])].map((l) => l.split('-')[0]),
  }
}
