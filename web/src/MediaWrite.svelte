<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Media manager: writing NFO files and images into folders – a plan with a preview, applying with a backup, a log, undo. -->
<script>
  import { plural } from './i18n.js'
  import Icon from './Icon.svelte'
  import { api, ApiError } from './api.js'

  let { tx, libraries = [], onnotice, onerror } = $props()
  const usable = $derived(libraries.filter((l) => ['movies', 'shows', 'mixed'].includes(l.type)))
  let libraryId = $state(null)
  const library = $derived(usable.find((l) => l.id === libraryId) ?? usable[0])
  let nfo = $state(true)
  let images = $state(true)
  let busy = $state(false)
  let plan = $state(null)
  let history = $state([])
  let preview = $state(null)
  let shown = $state(200)
  const message = (e) => (e instanceof ApiError ? e.message : String(e))
  const fmt = (iso) => (iso ? new Date(iso).toLocaleString(tx.locale) : '')
  const libName = (id) => libraries.find((l) => l.id === id)?.name ?? `#${id}`

  async function loadHistory() {
    try {
      history = await api.admin.writePlans()
    } catch (e) {
      onerror(message(e))
    }
  }
  loadHistory()

  async function run(fn, notice) {
    busy = true
    try {
      await fn()
      if (notice) onnotice(notice)
    } catch (e) {
      onerror(message(e))
    } finally {
      busy = false
    }
  }
  const open = (id) => run(async () => (plan = await api.admin.writePlan(id)))
  const create = () =>
    run(async () => {
      const p = await api.admin.createWritePlan(library.id, { nfo, images })
      plan = await api.admin.writePlan(p.id)
      shown = 200
      loadHistory()
    })
  const apply = () => {
    if (!confirm(plural(tx.write.confirmApply, plan.ops.length))) return
    run(async () => {
      await api.admin.applyWritePlan(plan.plan.id)
      plan = await api.admin.writePlan(plan.plan.id)
      loadHistory()
    }, tx.write.applied)
  }
  const undo = (id) => {
    if (!confirm(tx.write.confirmUndo)) return
    run(async () => {
      await api.admin.undoWritePlan(id)
      if (plan?.plan.id === id) plan = await api.admin.writePlan(id)
      loadHistory()
    }, tx.write.undone)
  }
  const discard = () =>
    run(async () => {
      await api.admin.discardWritePlan(plan.plan.id)
      plan = null
      loadHistory()
    }, tx.write.discarded)
  const showPreview = (op) => run(async () => (preview = { op, ...(await api.admin.writePreview(plan.plan.id, op.n)) }))

  const file = (p) => p.split('/').pop()
  const folder = (p) => p.split('/').slice(-2, -1)[0]
  const changeLabel = (c) => tx.write.changes[c] ?? tx.media.fieldNames[c] ?? c
  const summary = (counts) =>
    [
      ['nfo-update', tx.write.nfoUpdate],
      ['nfo-create', tx.write.nfoCreate],
      ['image-create', tx.write.imageCreate],
    ]
      .filter(([k]) => counts[k])
      .map(([k, label]) => `${label} ${counts[k]}`)
      .join(' · ') || tx.write.nothing
  const result = (counts) =>
    ['done', 'skipped', 'failed', 'undone'].filter((k) => counts[k]).map((k) => `${tx.write.status[k]} ${counts[k]}`).join(' · ')
</script>

{#if !usable.length}
  <div class="panel empty-panel"><Icon name="film" size={28} /><p>{tx.media.noLibraries}</p></div>
{:else}
  <p class="muted small mm-intro"><Icon name="shield" size={16} />{tx.write.intro}</p>
  <section class="panel wr-new">
    <div class="tabs mm-libs" role="tablist">
      {#each usable as l (l.id)}
        <button role="tab" aria-selected={library?.id === l.id} class:active={library?.id === l.id} onclick={() => (libraryId = l.id)}>{l.name}</button>
      {/each}
    </div>
    <div class="wr-options">
      <label class="check"><input type="checkbox" bind:checked={nfo} />{tx.write.optNfo}</label>
      <label class="check"><input type="checkbox" bind:checked={images} />{tx.write.optImages}</label>
      <button class="adm-btn primary" onclick={create} disabled={busy || (!nfo && !images)}><Icon name="scan" size={16} />{busy ? tx.write.planning : tx.write.makePlan}</button>
    </div>
  </section>

  {#if plan}
    <section class="panel wr-plan">
      <header class="wr-head">
        <div>
          <h3>{tx.write.planTitle.replace('{id}', plan.plan.id)} – {libName(plan.plan.libraryId)}</h3>
          <p class="muted small">{tx.write.statuses[plan.plan.status]} · {fmt(plan.plan.createdAt)} · {summary(plan.plan.counts)}{#if result(plan.plan.counts)} · {result(plan.plan.counts)}{/if}</p>
        </div>
        <div class="wr-btns">
          {#if plan.plan.status === 'planned' && plan.ops.length}
            <button class="adm-btn ghost" onclick={discard} disabled={busy}>{tx.write.discard}</button>
            <button class="adm-btn primary" onclick={apply} disabled={busy}><Icon name="check" size={16} />{plural(tx.write.apply, plan.ops.length)}</button>
          {:else if plan.plan.status === 'applied'}
            <button class="adm-btn ghost" onclick={() => undo(plan.plan.id)} disabled={busy}>{tx.write.undo}</button>
          {/if}
          <button class="icon-btn" onclick={() => (plan = null)} aria-label={tx.health.close}><Icon name="close" size={18} /></button>
        </div>
      </header>
      {#if !plan.ops.length}
        <p class="muted">{tx.write.empty}</p>
      {:else}
        <ul class="wr-ops">
          {#each plan.ops.slice(0, shown) as op (op.n)}
            <li class="st-{op.status}">
              <span class="wr-kind {op.kind}-{op.action}">{op.kind === 'image' ? tx.write.image : op.action === 'create' ? tx.write.newNfo : tx.write.editNfo}</span>
              <span class="wr-main">
                <strong>{op.title}</strong>
                <span class="muted small" title={op.path}>{folder(op.path)} / {file(op.path)}</span>
                {#if op.kind === 'nfo' && op.changes}<span class="wr-changes">{#each op.changes.split(',') as c}<span class="tag">{changeLabel(c)}</span>{/each}</span>{/if}
                {#if op.kind === 'image'}<span class="wr-changes"><span class="tag">{tx.write.imageKinds[op.changes] ?? op.changes}</span></span>{/if}
                {#if op.message}<span class="warn-text small">{op.message}</span>{/if}
              </span>
              <span class="wr-status">{op.status !== 'planned' ? tx.write.status[op.status] : ''}</span>
              {#if op.kind === 'nfo'}<button class="adm-btn ghost" onclick={() => showPreview(op)}>{tx.write.preview}</button>{:else}<span></span>{/if}
            </li>
          {/each}
        </ul>
        {#if plan.ops.length > shown}<div class="mm-more"><button class="adm-btn ghost" onclick={() => (shown += 500)}>{tx.media.more} ({plan.ops.length - shown})</button></div>{/if}
      {/if}
    </section>
  {/if}

  <section class="panel">
    <h3 class="panel-title"><Icon name="clock" size={18} />{tx.write.history}</h3>
    {#if !history.length}
      <p class="muted small">{tx.write.noHistory}</p>
    {:else}
      <ul class="wr-history">
        {#each history as h (h.id)}
          <li>
            <span><strong>#{h.id}</strong> {libName(h.libraryId)} <span class="muted small">· {fmt(h.appliedAt ?? h.createdAt)}</span></span>
            <span class="muted small">{summary(h.counts)}{#if result(h.counts)} · {result(h.counts)}{/if}</span>
            <span class="mm-badge {h.status}">{tx.write.statuses[h.status]}</span>
            <span class="wr-btns">
              <button class="adm-btn ghost" onclick={() => open(h.id)}>{tx.write.open}</button>
              {#if h.status === 'applied'}<button class="adm-btn ghost" onclick={() => undo(h.id)} disabled={busy}>{tx.write.undo}</button>{/if}
            </span>
          </li>
        {/each}
      </ul>
    {/if}
  </section>
{/if}

{#if preview}
  <div class="drawer-shade" onclick={() => (preview = null)} role="presentation"></div>
  <div class="ext-modal-wrap">
    <div class="ext-modal wr-preview" role="dialog" aria-modal="true" aria-labelledby="wr-prev-title">
      <header class="ext-modal-head">
        <div class="ext-card-title"><h2 id="wr-prev-title">{preview.op.title}</h2><span class="muted small">{preview.op.path}</span></div>
        <button class="icon-btn" onclick={() => (preview = null)} aria-label={tx.health.close}><Icon name="close" size={18} /></button>
      </header>
      <div class="ext-modal-body wr-diff">
        <div><h4>{tx.write.before}</h4><pre>{preview.before ?? tx.write.newFile}</pre></div>
        <div><h4>{tx.write.after}</h4><pre>{preview.after}</pre></div>
      </div>
    </div>
  </div>
{/if}
