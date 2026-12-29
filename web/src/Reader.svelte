<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!--
  Lumaframe Reader: EPUB chapter by chapter, comics (CBZ) page by page with the manga direction, PDF in the
  browser's viewer. The reading position is the item's progress, so it continues on another device.
  Position: EPUB chapter + share of the chapter, CBZ page – both ×1000 against the total ×1000.
  Bookmarks (big test 27. 12.): own places of the reader (the scene bookmarks of the server, the same position): the
  current place, or a marked line in EPUB (the selected text is the note); a panel lists them and jumps there.
-->
<script>
  import { onDestroy } from 'svelte'
  import { api } from './api.js'
  import Icon from './Icon.svelte'

  let { tx, id, fileId, at = null } = $props()
  const t = $derived(tx.reader)
  let item = $state(null)
  let book = $state(null)
  let error = $state('')
  let index = $state(0)
  let fraction = 0
  let frame = $state(null)
  let fontSize = $state(Number(localStorage.getItem('reader.fontSize')) || 110)
  // Look: light, dark, or night (warm amber without blue light, like the night light of Windows/GNOME);
  // automatic night from 21:00 to 6:00 by the device's clock (on unless turned off).
  const LOOKS = ['light', 'dark', 'night']
  let look = $state(LOOKS.includes(localStorage.getItem('reader.theme')) ? localStorage.getItem('reader.theme') : 'dark')
  let nightAuto = $state(localStorage.getItem('reader.nightAuto') !== '0')
  let hour = $state(new Date().getHours())
  const hourTimer = setInterval(() => (hour = new Date().getHours()), 60000)
  onDestroy(() => clearInterval(hourTimer))
  const shown = $derived(nightAuto && (hour >= 21 || hour < 6) ? 'night' : look)
  const dark = $derived(shown !== 'light')
  let rtl = $state(false)
  let fitHeight = $state(localStorage.getItem('reader.fit') === 'height')
  let saved = 0
  let marks = $state([])
  let panel = $state(false)
  // EPUB table of contents (big test 27. 12.): the panel, a pending anchor after a jump and the entry being read.
  let tocOpen = $state(false)
  let pendingAnchor = null
  let toast = $state('')
  let selection = $state(null)
  let pendingMark = null

  const total = $derived(book?.format === 'epub' ? book.chapters.length : book?.format === 'cbz' ? book.pages : 0)
  const percent = $derived(total ? Math.min(100, Math.round(((index + (book?.format === 'epub' ? fraction : 1)) / total) * 100)) : 0)
  const partUrl = (path) => `api/v1/files/${fileId}/book/part/` + path.split('/').map(encodeURIComponent).join('/')
  const pageUrl = (n) => `api/v1/files/${fileId}/book/page/${n}`

  async function load() {
    try {
      const [detail, contents] = await Promise.all([api.item(id), api.bookContents(fileId)])
      item = detail
      book = contents
      rtl = localStorage.getItem('reader.rtl.' + id) === null ? contents.rightToLeft : localStorage.getItem('reader.rtl.' + id) === '1'
      // a bookmark link (?t=) opens its place, else the last reading position
      const from = at != null ? at / 1000 : detail.userData?.played ? 0 : (detail.userData?.positionMs ?? 0) / 1000
      const count = contents.format === 'epub' ? contents.chapters.length : contents.pages
      index = Math.min(Math.max(0, Math.floor(from)), Math.max(0, count - 1))
      fraction = from - Math.floor(from)
      if (contents.format !== 'pdf') api.itemBookmarks(id).then((b) => (marks = b)).catch(() => (marks = []))
    } catch (e) {
      error = e?.problem?.code === 'book-unreadable' ? t.unreadable : (e.message ?? String(e))
    }
  }
  load()

  // The position is saved at most every 5 s while reading and when leaving the reader.
  function save(force = false) {
    if (!total || (!force && Date.now() - saved < 5000)) return
    saved = Date.now()
    const position = Math.round((index + (book.format === 'epub' ? fraction : 0)) * 1000)
    api.progress(id, position, total * 1000).catch(() => {})
  }
  const timer = setInterval(() => save(), 5000)
  onDestroy(() => {
    clearInterval(timer)
    save(true)
  })

  function go(step) {
    const next = index + step
    if (next < 0 || next >= total) return
    index = next
    fraction = 0
    save(true)
  }

  // Bookmarks: the place is the reading position (chapter/page ×1000); a marked line keeps its text as the note.
  const place = (b) => (book?.format === 'epub' ? t.chapterAt : t.pageAt).replace('{n}', Math.floor(b.positionMs / 1000) + 1) + (book?.format === 'epub' ? ` · ${Math.round((b.positionMs % 1000) / 10)} %` : '')
  const sorted = $derived([...marks].sort((a, b) => a.positionMs - b.positionMs))
  function say(text) {
    toast = text
    setTimeout(() => (toast = ''), 2500)
  }
  async function addMark(share = fraction, note = '') {
    try {
      const position = Math.round((index + (book.format === 'epub' ? share : 0)) * 1000)
      const saved = await api.addBookmark(id, { positionMs: position, fileId, note: note.slice(0, 200) })
      marks = [...marks, saved]
      say(t.marked)
    } catch (e) {
      say(e.message ?? String(e))
    }
    selection = null
  }
  async function removeMark(b) {
    try {
      await api.deleteBookmark(b.id)
      marks = marks.filter((x) => x.id !== b.id)
    } catch (e) {
      say(e.message ?? String(e))
    }
  }
  const toc = $derived(book?.format === 'epub' ? (book.toc ?? []) : [])
  const tocCurrent = $derived(toc.findLastIndex((e) => e.chapter <= index))
  function goToc(e) {
    tocOpen = false
    pendingAnchor = e.anchor
    if (e.chapter === index) {
      fraction = 0
      place2()
    } else {
      index = e.chapter
      fraction = 0
    }
    save(true)
  }
  function jump(b) {
    const target = Math.floor(b.positionMs / 1000)
    pendingMark = b.note
    panel = false
    if (target === index) {
      fraction = (b.positionMs % 1000) / 1000
      place2()
    } else {
      index = Math.min(target, total - 1)
      fraction = book.format === 'epub' ? (b.positionMs % 1000) / 1000 : 0
    }
    save(true)
  }
  // EPUB: a selected line offers "Mark"; the place is the line a third from the top of the view.
  function selected() {
    const doc = frame?.contentDocument
    const sel = doc?.getSelection()
    const text = sel?.toString().replace(/\s+/g, ' ').trim() ?? ''
    if (!text || !sel.rangeCount) return (selection = null)
    const rect = sel.getRangeAt(0).getBoundingClientRect()
    const scroller = doc.scrollingElement ?? doc.documentElement
    const range = scroller.scrollHeight - scroller.clientHeight
    const top = scroller.scrollTop + rect.top - scroller.clientHeight / 3
    const box = frame.getBoundingClientRect()
    selection = { text, share: range > 0 ? Math.min(0.999, Math.max(0, top / range)) : 0, x: box.left + rect.left + rect.width / 2, y: box.top + rect.bottom + 8 }
  }
  // After a jump: the marked line lights up for a moment (CSS Custom Highlight, where the browser has it).
  function place2() {
    const doc = frame?.contentDocument
    if (!doc) return
    const scroller = doc.scrollingElement ?? doc.documentElement
    requestAnimationFrame(() => (scroller.scrollTop = fraction * (scroller.scrollHeight - scroller.clientHeight)))
    const anchor = pendingAnchor
    pendingAnchor = null
    if (anchor) {
      const target = doc.getElementById(anchor) ?? doc.getElementsByName(anchor)[0]
      if (target) requestAnimationFrame(() => requestAnimationFrame(() => target.scrollIntoView({ block: 'start' })))
    }
    const note = pendingMark?.slice(0, 60)
    pendingMark = null
    const highlights = doc.defaultView?.CSS?.highlights
    if (!note || !highlights || typeof doc.defaultView.Highlight !== 'function') return
    const walker = doc.createTreeWalker(doc.body ?? doc.documentElement, 4)
    for (let node = walker.nextNode(); node; node = walker.nextNode()) {
      const text = node.nodeValue.replace(/\s+/g, ' ')
      const at = text.indexOf(note)
      if (at < 0 || text.length !== node.nodeValue.length) continue
      const r = doc.createRange()
      r.setStart(node, at)
      r.setEnd(node, at + note.length)
      highlights.set('lumaframe-mark', new doc.defaultView.Highlight(r))
      requestAnimationFrame(() => r.startContainer.parentElement?.scrollIntoView({ block: 'center' }))
      setTimeout(() => highlights.delete('lumaframe-mark'), 3000)
      return
    }
  }

  // EPUB: the chapter in the frame gets the reader's font size and colours; the scroll position is the share of the chapter.
  function styleChapter() {
    const doc = frame?.contentDocument
    if (!doc?.documentElement) return
    let style = doc.getElementById('lumaframe-reader')
    if (!style) {
      style = doc.createElement('style')
      style.id = 'lumaframe-reader'
      ;(doc.head ?? doc.documentElement).appendChild(style)
    }
    const colors = shown === 'night' ? 'background:#140d05!important;color:#e0a54a!important' : dark ? 'background:#15161a!important;color:#e4e4e7!important' : 'background:#fbf8f1!important;color:#222!important'
    style.textContent = `::highlight(lumaframe-mark){background:#f5c542;color:#111}html{font-size:${fontSize}%;${colors}}body{max-width:42em;margin:0 auto!important;padding:2em 1.5em 4em!important;line-height:1.6;${colors}}img,svg{max-width:100%;height:auto}a{color:inherit}`
  }
  function chapterLoaded() {
    styleChapter()
    const doc = frame.contentDocument
    const scroller = doc.scrollingElement ?? doc.documentElement
    place2()
    doc.addEventListener('keydown', keys)
    doc.addEventListener('mouseup', () => setTimeout(selected, 0))
    doc.addEventListener('touchend', () => setTimeout(selected, 300))
    frame.contentWindow.addEventListener('scroll', () => {
      const range = scroller.scrollHeight - scroller.clientHeight
      fraction = range > 0 ? Math.min(0.999, scroller.scrollTop / range) : 0
      selection = null
      save()
    })
  }
  $effect(() => {
    void fontSize
    void shown
    localStorage.setItem('reader.fontSize', String(fontSize))
    localStorage.setItem('reader.theme', look)
    localStorage.setItem('reader.nightAuto', nightAuto ? '1' : '0')
    styleChapter()
  })

  function setRtl(value) {
    rtl = value
    localStorage.setItem('reader.rtl.' + id, value ? '1' : '0')
  }
  function setFit(height) {
    fitHeight = height
    localStorage.setItem('reader.fit', height ? 'height' : 'width')
  }

  // Arrows turn pages; with right-to-left comics the left arrow goes forward.
  function keys(e) {
    if (e.target?.closest?.('input, select')) return
    const forward = book?.format === 'cbz' && rtl ? 'ArrowLeft' : 'ArrowRight'
    const back = book?.format === 'cbz' && rtl ? 'ArrowRight' : 'ArrowLeft'
    if (e.key === forward || e.key === 'PageDown' || (e.key === ' ' && book?.format === 'cbz')) go(1)
    else if (e.key === back || e.key === 'PageUp') go(-1)
    else if (e.key === 'Escape') history.back()
    else return
    e.preventDefault()
  }
  // A click on the left or right half of a comic page turns it (by the reading direction).
  function pageClick(e) {
    const left = e.clientX < e.currentTarget.getBoundingClientRect().left + e.currentTarget.clientWidth / 2
    go(left === rtl ? 1 : -1)
  }
</script>

<svelte:window onkeydown={keys} />

<div class="reader" class:light={shown === 'light'} class:night={shown === 'night'}>
  <header class="reader-bar">
    <button class="icon-button" onclick={() => history.back()} aria-label={t.close}><Icon name="close" size={22} /></button>
    <strong class="reader-title">{item?.summary?.title ?? ''}</strong>
    {#if book && book.format !== 'pdf'}
      <span class="muted small">{(book.format === 'epub' ? t.chapter : t.page).replace('{n}', index + 1).replace('{total}', total)} · {percent} %</span>
    {/if}
    <span class="reader-tools">
      {#if book && book.format !== 'pdf'}
        <button class="icon-button" onclick={() => addMark()} aria-label={t.mark} title={t.mark}><Icon name="bookmark" size={20} /></button>
        {#if toc.length}
          <button class="icon-button" class:active={tocOpen} onclick={() => { tocOpen = !tocOpen; panel = false }} aria-label={t.toc} title={t.toc}><Icon name="book-open" size={20} /></button>
        {/if}
        <button class="icon-button" class:active={panel} onclick={() => { panel = !panel; tocOpen = false }} aria-label={t.marks} title={t.marks}><Icon name="list" size={20} />{#if marks.length}<span class="small">{marks.length}</span>{/if}</button>
      {/if}
      {#if book?.format === 'epub'}
        <button class="icon-button" onclick={() => (fontSize = Math.max(70, fontSize - 10))} aria-label={t.smaller}>A−</button>
        <button class="icon-button" onclick={() => (fontSize = Math.min(220, fontSize + 10))} aria-label={t.larger}>A+</button>
      {/if}
      {#if book && book.format !== 'pdf'}
        <button class="icon-button" onclick={() => (look = LOOKS[(LOOKS.indexOf(look) + 1) % LOOKS.length])} aria-label={t.theme} title="{t.theme}: {t.looks[look]}"><Icon name={look === 'light' ? 'sun' : 'moon'} size={20} />{#if look === 'night'}<span class="small">{t.looks.night}</span>{/if}</button>
        <label class="small" title={t.nightAutoHelp}><input type="checkbox" bind:checked={nightAuto} /> {t.nightAuto}</label>
      {/if}
      {#if book?.format === 'cbz'}
        <label class="small"><input type="checkbox" checked={rtl} onchange={(e) => setRtl(e.currentTarget.checked)} /> {t.rtl}</label>
        <button class="icon-button" onclick={() => setFit(!fitHeight)}>{fitHeight ? t.fitWidth : t.fitHeight}</button>
      {/if}
    </span>
  </header>

  {#if tocOpen}
    <aside class="reader-marks reader-toc panel" aria-label={t.toc}>
      <h2 class="section-title">{t.toc}</h2>
      <ul>
        {#each toc as e, i (i)}
          <li><button class="link-btn" class:current={i === tocCurrent} style="padding-left:{Math.min(e.level, 4) * 14}px" aria-current={i === tocCurrent ? 'true' : undefined} onclick={() => goToc(e)}><span class="small">{e.title}</span></button></li>
        {/each}
      </ul>
    </aside>
  {/if}
  {#if panel}
    <aside class="reader-marks panel" aria-label={t.marks}>
      <h2 class="section-title">{t.marks}</h2>
      {#if !sorted.length}<p class="muted small">{t.noMarks}</p>{/if}
      <ul>
        {#each sorted as b (b.id)}
          <li>
            <button class="link-btn" onclick={() => jump(b)}><strong class="small">{place(b)}</strong>{#if b.note}<span class="small">„{b.note}“</span>{/if}</button>
            <button class="icon-button" onclick={() => removeMark(b)} aria-label={tx.bookmarks.remove}><Icon name="trash" size={16} /></button>
          </li>
        {/each}
      </ul>
    </aside>
  {/if}
  {#if selection}
    <button class="reader-markline glass" style="left:{selection.x}px;top:{selection.y}px" onclick={() => addMark(selection.share, selection.text)}><Icon name="bookmark" size={16} />{t.markLine}</button>
  {/if}
  {#if toast}<p class="player-toast" role="status">{toast}</p>{/if}

  {#if error}
    <p class="reader-error">{error}</p>
  {:else if !book}
    <p class="muted reader-error">{tx.browse.loading}</p>
  {:else if book.format === 'pdf'}
    <iframe class="reader-frame" title={item?.summary?.title ?? ''} src="api/v1/files/{fileId}/stream"></iframe>
  {:else if book.format === 'epub'}
    {#key index}
      <iframe class="reader-frame" title={item?.summary?.title ?? ''} bind:this={frame} src={partUrl(book.chapters[index])} sandbox="allow-same-origin" onload={chapterLoaded}></iframe>
    {/key}
    <nav class="reader-nav">
      <button class="glass" disabled={index === 0} onclick={() => go(-1)}><Icon name="chevron-left" size={18} />{t.previous}</button>
      <button class="glass" disabled={index >= total - 1} onclick={() => go(1)}>{t.next}<Icon name="chevron-right" size={18} /></button>
    </nav>
  {:else}
    <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions (arrows turn pages for the keyboard) -->
    <div class="reader-page" class:fit-height={fitHeight} onclick={pageClick}>
      {#key index}<img src={pageUrl(index)} alt={t.page.replace('{n}', index + 1).replace('{total}', total)} />{/key}
      {#if index + 1 < total}<link rel="prefetch" href={pageUrl(index + 1)} />{/if}
    </div>
  {/if}
</div>
