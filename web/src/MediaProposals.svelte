<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Media manager → Proposals: one list of titles from the nightly Media check. For a title all proposals – renaming,
     NFO, images – with Accept / Reject / Undo and check findings (ignore). Nothing is applied without acceptance. -->
<script>
  import { plural } from './i18n.js'
  import Icon from './Icon.svelte'
  import { api, ApiError } from './api.js'

  let { tx, libraries = [], onnotice, onerror } = $props()
  const t = $derived(tx.proposals)
  const usable = $derived(libraries.filter((l) => ['movies', 'shows', 'mixed'].includes(l.type)))
  let libraryId = $state(null)
  let tab = $state('open')
  let kind = $state('all')
  let data = $state(null)
  let busy = $state(false)
  let selected = $state(new Set())
  let expanded = $state(null)
  let shown = $state(150)
  const message = (e) => (e instanceof ApiError ? e.message : String(e))
  const fmt = (iso) => (iso ? new Date(iso).toLocaleString(tx.locale, { dateStyle: 'medium', timeStyle: 'short' }) : '')
  const libName = (id) => libraries.find((l) => l.id === id)?.name ?? ''
  const name = (p) => p.split('/').pop()

  async function load() {
    try {
      data = await api.admin.proposals(tab, libraryId)
    } catch (e) {
      onerror(message(e))
    }
  }
  $effect(() => {
    void tab
    void libraryId
    selected = new Set()
    shown = 150
    load()
  })

  function finalPath(path, folders) {
    let p = path
    for (const f of folders) if (p === f.source || p.startsWith(f.source + '/')) p = f.target + p.slice(f.source.length)
    return p
  }
  // A title = a row; in it proposals by kind (rename, NFO and images) and check findings.
  const allTitles = $derived.by(() => {
    if (!data) return []
    const map = new Map()
    const row = (key, libraryId, title) => {
      if (!map.has(key)) map.set(key, { key, libraryId, title, rename: null, write: null, findings: [] })
      return map.get(key)
    }
    for (const op of data.ops) {
      const r = row(op.rootId ?? 'n' + op.planId + op.n, op.libraryId, op.title)
      const part = op.proposal === 'rename' ? 'rename' : 'write'
      r[part] ??= { planId: op.planId, ops: [] }
      r[part].ops.push(op)
    }
    for (const f of data.findings) row(f.rootId ?? 'f' + f.key, f.libraryId, f.title ?? f.path ?? f.code).findings.push(f)
    return [...map.values()]
      .map((r) => {
        const folders = r.rename?.ops.filter((o) => o.kind === 'folder') ?? []
        const files = r.rename?.ops.filter((o) => o.kind === 'file') ?? []
        const media = files.filter((o) => o.reason !== 'sidecar')
        const nfo = r.write?.ops.filter((o) => o.proposal === 'nfo') ?? []
        const images = r.write?.ops.filter((o) => o.proposal === 'image') ?? []
        return { ...r, folders, top: folders[folders.length - 1], media, sidecars: files.length - media.length, nfo, images, blocked: r.rename?.ops.some((o) => o.status === 'blocked') }
      })
  })
  const titles = $derived(
    allTitles.filter((r) => kind === 'all' || (kind === 'rename' && r.rename) || (kind === 'nfo' && r.nfo.length) || (kind === 'images' && r.images.length) || (kind === 'findings' && r.findings.length)),
  )
  const counts = $derived({
    rename: allTitles.filter((r) => r.rename).length,
    nfo: allTitles.filter((r) => r.nfo.length).length,
    images: allTitles.filter((r) => r.images.length).length,
    findings: allTitles.filter((r) => r.findings.length).length,
  })
  // Title action targets by part: rename, nfo, poster, fanart, logo (write = NFO and images at once, bulk acceptance).
  const targets = (r, which = ['rename', 'write']) =>
    which.flatMap((p) => {
      const source = p === 'rename' ? r.rename : r.write
      if (!source || typeof r.key !== 'number' || (p === 'rename' && r.blocked)) return []
      return [{ planId: source.planId, itemId: r.key, proposal: p }]
    })
  const imageKinds = (ops) => [...new Set(ops.map((o) => o.reason))]
  // Bulk actions by the kind filter: All = all parts, otherwise only the shown kind (e.g. only logos).
  const targetsShown = (r) => {
    if (kind === 'all') return targets(r)
    if (kind === 'rename') return targets(r, ['rename'])
    if (!r.write || typeof r.key !== 'number') return []
    const parts = kind === 'nfo' ? (r.nfo.length ? ['nfo'] : []) : kind === 'images' ? imageKinds(r.images) : []
    return parts.map((p) => ({ planId: r.write.planId, itemId: r.key, proposal: p }))
  }
  const actionable = $derived(titles.filter((r) => targetsShown(r).length))
  const chosen = $derived(actionable.filter((r) => selected.has(r.key)))

  async function act(action, items, confirmText) {
    if (!items.length || (confirmText && !confirm(confirmText))) return
    busy = true
    try {
      await api.admin.proposalAction(action, { items })
      onnotice(t.done[action])
      selected = new Set()
      await load()
    } catch (e) {
      onerror(message(e))
    } finally {
      busy = false
    }
  }
  async function check() {
    busy = true
    try {
      const r = await api.admin.checkProposals()
      onnotice(plural(t.checked, r.titles))
      tab = 'open'
      await load()
    } catch (e) {
      onerror(message(e))
    } finally {
      busy = false
    }
  }
  async function ignore(f) {
    try {
      await api.admin.ignoreFinding(f.libraryId, f.code, f.key, true)
      onnotice(tx.check.ignoredNotice)
      await load()
    } catch (e) {
      onerror(message(e))
    }
  }
  const toggle = (r) => {
    const next = new Set(selected)
    if (next.has(r.key)) next.delete(r.key)
    else next.add(r.key)
    selected = next
  }
  const fieldNames = (o) => (o.reason ?? '').split(',').filter(Boolean).map((c) => tx.write.changes[c] ?? tx.media.fieldNames[c] ?? c).join(', ')
  const nfoText = (ops) => {
    const created = ops.filter((o) => o.kind === 'create').length
    const updated = ops.filter((o) => o.kind === 'update')
    const fields = [...new Set(updated.flatMap((o) => fieldNames(o).split(', ').filter(Boolean)))]
    return [created && t.nfoCreate.replace('{n}', created), updated.length && t.nfoUpdate.replace('{n}', updated.length) + (fields.length ? ` (${fields.slice(0, 6).join(', ')})` : '')].filter(Boolean).join(' · ')
  }
  const findingText = (f) =>
    (tx.check.codes[f.code] ?? tx.health.codes[f.code] ?? f.code) + (f.detail ? ' – ' + f.detail : '') + (f.path && f.path !== f.title ? ' · ' + name(f.path) : '')
  const lineStatus = (ops) => {
    const s = new Set(ops.map((o) => o.status))
    return s.has('failed') ? 'failed' : s.has('skipped') ? 'skipped' : null
  }
</script>

<p class="muted small mm-intro"><Icon name="shield" size={16} />{t.intro}</p>
<section class="panel pr-head">
  <div>
    <strong>{t.lastCheck}</strong>
    <span class="muted small">{data?.lastCheck ? fmt(data.lastCheck) : t.never} · {t.schedule}</span>
  </div>
  <button class="adm-btn primary" onclick={check} disabled={busy}><Icon name="scan" size={16} />{busy ? t.checking : t.checkNow}</button>
</section>

<div class="pr-filters">
  <div class="tabs" role="tablist">
    {#each ['open', 'done', 'rejected'] as k (k)}
      <button role="tab" aria-selected={tab === k} class:active={tab === k} onclick={() => (tab = k)}>{t.tabs[k]}</button>
    {/each}
  </div>
  <div class="chips" role="group" aria-label={t.library}>
    <button class="chip" class:active={libraryId === null} onclick={() => (libraryId = null)}>{t.all}</button>
    {#each usable as l (l.id)}<button class="chip" class:active={libraryId === l.id} onclick={() => (libraryId = l.id)}>{l.name}</button>{/each}
  </div>
</div>
<div class="chips pr-kinds" role="group" aria-label={t.kindLabel}>
  <button class="chip" class:active={kind === 'all'} onclick={() => (kind = 'all')}>{t.all}</button>
  {#each ['rename', 'nfo', 'images', 'findings'] as k (k)}
    <button class="chip" class:active={kind === k} onclick={() => (kind = k)}>{t.kinds[k]} <span>{counts[k]}</span></button>
  {/each}
</div>

<section class="panel">
  {#if data === null}
    <p class="muted">{t.loading}</p>
  {:else if !titles.length}
    <p class="muted">{t.empty[tab]}</p>
  {:else}
    <header class="wr-head">
      <p class="muted small">{plural(t.count, titles.length)}</p>
      <div class="wr-btns">
        {#if tab === 'open'}
          {#if chosen.length}
            <button class="adm-btn ghost" onclick={() => act('reject', chosen.flatMap((r) => targetsShown(r)))} disabled={busy}>{t.rejectSelected.replace('{n}', chosen.length)}</button>
            <button class="adm-btn" onclick={() => act('accept', chosen.flatMap((r) => targetsShown(r)), plural(t.confirmAccept, chosen.length))} disabled={busy}><Icon name="check" size={16} />{t.acceptSelected.replace('{n}', chosen.length)}</button>
          {/if}
          <button class="adm-btn ghost" onclick={() => act('reject', actionable.flatMap((r) => targetsShown(r)), plural(t.confirmRejectAll, actionable.length))} disabled={busy || !actionable.length}>{t.rejectAll.replace('{n}', actionable.length)}</button>
          <button class="adm-btn primary" onclick={() => act('accept', actionable.flatMap((r) => targetsShown(r)), plural(t.confirmAccept, actionable.length))} disabled={busy || !actionable.length}><Icon name="check" size={16} />{t.acceptAll.replace('{n}', actionable.length)}</button>
        {/if}
      </div>
    </header>
    {#if tab === 'done'}<p class="warn-text small">{t.rescanOthers}</p>{/if}
    <ul class="pr-titles">
      {#each titles.slice(0, shown) as r (r.key)}
        <li class="pr-title">
          <span class="rn-check">{#if tab === 'open' && targetsShown(r).length}<input type="checkbox" checked={selected.has(r.key)} onchange={() => toggle(r)} aria-label={r.title} />{/if}</span>
          <div class="pr-main">
            <div class="pr-name"><strong>{r.title}</strong> <span class="muted small">{libName(r.libraryId)}</span></div>
            {#if r.rename}
              <div class="pr-line">
                <span class="pr-kind k-rename">{t.kinds.rename}</span>
                <span class="pr-what">
                  {#if r.top}<span class="rn-path rn-before">{name(r.top.source)}</span><span class="rn-path">→ {name(r.top.target)}</span>{/if}
                  {#each r.media.slice(0, 1) as m (m.n)}<span class="rn-path rn-before">{name(m.source)}</span><span class="rn-path">→ {name(m.target)}</span>{/each}
                  <span class="muted small">{#if r.media.length > 1}{plural(t.moreMedia, r.media.length - 1)} · {/if}{#if r.sidecars}{plural(t.sidecars, r.sidecars)} · {/if}<button class="link-btn" onclick={() => (expanded = expanded === r.key ? null : r.key)}>{expanded === r.key ? t.hideDetail : t.showDetail}</button></span>
                  {#if r.blocked}<span class="warn-text small">{r.rename.ops.find((o) => o.message)?.message}</span>{:else if lineStatus(r.rename.ops)}<span class="warn-text small">{r.rename.ops.find((o) => o.message)?.message}</span>{/if}
                  {#if expanded === r.key}
                    <ul class="rn-detail">{#each r.rename.ops as op (op.n)}<li><span class="tag">{op.kind === 'folder' ? t.folder : op.reason === 'sidecar' ? t.sidecar : t.file}</span><span class="rn-path">{op.kind === 'file' ? finalPath(op.target, r.folders).split('/').slice(-2).join(' / ') : name(op.target)}</span></li>{/each}</ul>
                  {/if}
                </span>
                <span class="pr-acts">{@render actions(r, 'rename')}</span>
              </div>
            {/if}
            {#if r.nfo.length}
              <div class="pr-line">
                <span class="pr-kind k-nfo">NFO</span>
                <span class="pr-what">{nfoText(r.nfo)}{#if lineStatus(r.nfo)} <span class="warn-text small">{r.nfo.find((o) => o.message)?.message}</span>{/if}</span>
                <span class="pr-acts">{@render actions(r, 'nfo')}</span>
              </div>
            {/if}
            {#each imageKinds(r.images) as img (img)}
              <div class="pr-line">
                <span class="pr-kind k-img">{tx.write.imageKinds[img] ?? img}</span>
                <span class="pr-what">{t.imagesAdd.replace('{list}', tx.write.imageKinds[img] ?? img)}</span>
                <span class="pr-acts">{@render actions(r, img)}</span>
              </div>
            {/each}
            {#each r.findings as f (f.code + f.key)}
              <div class="pr-line">
                <span class="pr-kind k-find">{t.finding}</span>
                <span class="pr-what">{findingText(f)}</span>
                <span class="pr-acts"><button class="adm-btn ghost small-btn" onclick={() => ignore(f)}>{t.ignore}</button></span>
              </div>
            {/each}
          </div>
        </li>
      {/each}
    </ul>
    {#if titles.length > shown}<div class="mm-more"><button class="adm-btn ghost" onclick={() => (shown += 300)}>{tx.media.more} ({titles.length - shown})</button></div>{/if}
  {/if}
</section>

{#snippet actions(r, part)}
  {#if typeof r.key === 'number' && !(part === 'rename' && r.blocked)}
    {@const items = part === 'rename' ? targets(r, ['rename']) : r.write ? [{ planId: r.write.planId, itemId: r.key, proposal: part }] : []}
    {#if tab === 'open'}
      <button class="adm-btn ghost small-btn" onclick={() => act('reject', items)} disabled={busy}>{t.reject}</button>
      <button class="adm-btn small-btn ok-btn" onclick={() => act('accept', items)} disabled={busy}><Icon name="check" size={14} />{t.accept}</button>
    {:else if tab === 'done'}
      <button class="adm-btn ghost small-btn" onclick={() => act('undo', items, t.confirmUndo)} disabled={busy}>{t.undo}</button>
    {:else}
      <button class="adm-btn ghost small-btn" onclick={() => act('restore', items)} disabled={busy}>{t.restore}</button>
    {/if}
  {/if}
{/snippet}
