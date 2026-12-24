// SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka

function timeOffset(position) {
  if (position === 0) return 'start'
  if (position === -1) return 'end'
  const parts = [Math.floor(position / 3600), Math.floor(position / 60) % 60, position % 60]
  return parts.map(part => String(part).padStart(2, '0')).join(':')
}

function isHttps(value) {
  try {
    const url = new URL(value)
    return url.protocol === 'https:' && !url.username && !url.password && url.origin !== location.origin
  } catch {
    return false
  }
}

async function readVast(url, signal, wrapper = false) {
  const response = await fetch(url, { credentials: 'omit', signal })
  if (response.redirected && new URL(response.url).origin !== new URL(url).origin) {
    throw new Error('VAST redirected outside its origin')
  }
  if (!response.ok) throw new Error('VAST request failed')
  if (response.status === 204) return null
  if (wrapper && response.headers.get('content-type')?.startsWith('image/gif')) {
    // Prima+ delivers an empty wrapper as a 1×1 GIF.
    const bytes = new Uint8Array(await response.arrayBuffer())
    if (bytes.length >= 13 && bytes.length <= 64 &&
      bytes[0] === 71 && bytes[1] === 73 && bytes[2] === 70 &&
      bytes[6] === 1 && bytes[7] === 0 && bytes[8] === 1 && bytes[9] === 0) return null
    throw new Error('Invalid VAST wrapper response')
  }
  const xml = await response.text()
  const parser = new DOMParser()
  let doc = parser.parseFromString(xml, 'application/xml')
  if (doc.querySelector('parsererror')) {
    // Some Prima creatives have typographic quotes in attributes (delivery=“progressive”) – in any tag.
    const normalized = xml.replace(/<[A-Za-z][^<>]*>/g, tag => tag.replace(/[“”„]/g, '"'))
    doc = parser.parseFromString(normalized, 'application/xml')
  }
  if (doc.doctype || doc.documentElement.tagName !== 'VAST' || doc.querySelector('parsererror')) {
    throw new Error('Invalid VAST response')
  }
  return doc
}

function appendTracking(inline, wrapper) {
  for (const node of wrapper.querySelectorAll(':scope > Impression, :scope > Error')) {
    inline.appendChild(node.cloneNode(true))
  }
  const events = wrapper.querySelectorAll('Linear > TrackingEvents > Tracking')
  for (const linear of inline.querySelectorAll('Creative > Linear')) {
    const tracking = linear.querySelector('TrackingEvents') || linear.appendChild(inline.ownerDocument.createElement('TrackingEvents'))
    for (const event of events) tracking.appendChild(event.cloneNode(true))
  }
}

async function resolveAds(doc, request, depth = 0) {
  if (!doc) return []
  const ads = [...doc.querySelectorAll('VAST > Ad')]
  const results = await Promise.all(ads.map(async ad => {
    const wrapper = ad.querySelector('Wrapper')
    if (!wrapper) return [ad]
    if (depth === 3) throw new Error('VAST wrapper limit exceeded')
    const nested = await resolveAds(await request(wrapper.querySelector('VASTAdTagURI')?.textContent.trim()), request, depth + 1)
    for (const child of nested) {
      const inline = child.querySelector('InLine')
      if (inline) appendTracking(inline, wrapper)
    }
    return nested
  }))
  return results.flat()
}

async function linearVast(url, index, signal) {
  const doc = await readVast(url, signal)
  if (!doc) return null
  const origin = new URL(url).origin
  let remaining = 12
  const resolved = await resolveAds(doc, target => {
    if (!isHttps(target) || new URL(target).origin !== origin || --remaining < 0) {
      throw new Error('Unsupported VAST wrapper URL')
    }
    const cacheBust = String(crypto.getRandomValues(new Uint32Array(1))[0]).slice(-8).padStart(8, '0')
    return readVast(target.replaceAll('[CACHEBUSTING]', cacheBust), signal, true)
  })
  doc.documentElement.replaceChildren(...resolved)
  for (const node of doc.querySelectorAll('NonLinearAds, CompanionAds, Extensions, AdVerifications, ClickThrough, Mezzanine')) {
    node.remove()
  }
  for (const node of doc.querySelectorAll('MediaFile')) {
    if (node.getAttribute('type') !== 'video/mp4' || node.hasAttribute('apiFramework') || !isHttps(node.textContent.trim())) {
      node.remove()
    }
  }
  for (const node of doc.querySelectorAll('Tracking, Impression, Error, ClickTracking')) {
    if (!isHttps(node.textContent.trim())) node.remove()
  }
  // An ad without a playable video is skipped (the others in the block play).
  for (const ad of doc.querySelectorAll('VAST > Ad')) {
    if (!ad.querySelector('InLine > Creatives > Creative > Linear > MediaFiles > MediaFile')) ad.remove()
  }
  const ads = [...doc.querySelectorAll('VAST > Ad')]
  for (const [adIndex, ad] of ads.entries()) ad.setAttribute('id', `vast-${index}-${adIndex}`)
  return ads.length ? new XMLSerializer().serializeToString(doc) : null
}

export async function scheduleVodAds(manager, container, breaks, signal) {
  // A block that fails to load (network, broken XML, timeout) is skipped – the movie does not stop because of it.
  const tags = await Promise.all(breaks.map(async ({ url, position }, index) => {
    const xml = await linearVast(url, index, signal).catch((e) => {
      console.warn('Ad block failed to load, skipping:', e?.message)
      return null
    })
    return { position, xml }
  }))
  if (signal.aborted) return

  const blobs = []
  function objectUrl(xml) {
    const url = URL.createObjectURL(new Blob([xml], { type: 'application/xml' }))
    blobs.push(url)
    return url
  }

  try {
    const slots = tags.filter(({ xml }) => xml).map(({ position, xml }) => `
      <vmap:AdBreak timeOffset="${timeOffset(position)}">
        <vmap:AdSource><vmap:AdTagURI>${objectUrl(xml)}</vmap:AdTagURI></vmap:AdSource>
      </vmap:AdBreak>`).join('')
    if (!slots) return
    const vmap = objectUrl(`<vmap:VMAP xmlns:vmap="http://www.iab.net/videosuite/vmap">${slots}</vmap:VMAP>`)
    manager.setContainers(container, null)
    await manager.addAdUrlInterstitial(vmap)
  } finally {
    blobs.forEach(url => URL.revokeObjectURL(url))
  }
}
