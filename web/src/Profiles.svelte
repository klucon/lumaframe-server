<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Managing profiles and the main profile PIN (My account, only in the main profile). -->
<script>
  import { pinType } from './pin.js'
  import { api, ApiError } from './api.js'
  import LibraryAccess from './LibraryAccess.svelte'

  let { tx, onerror, onsaved } = $props()
  let data = $state(null)
  let libraries = $state([])
  let adding = $state(false)
  let editing = $state(null)
  let confirming = $state(null)
  let form = $state({ name: '', pin: '', child: false, access: { allLibraries: true, libraryIds: [] } })
  let mainPin = $state('')

  async function load() {
    try {
      ;[data, libraries] = await Promise.all([api.profiles(), api.libraries()])
    } catch (e) {
      onerror(e instanceof ApiError ? e.message : String(e))
    }
  }

  async function run(action) {
    try {
      await action()
      await load()
      onsaved()
      return true
    } catch (e) {
      onerror(e instanceof ApiError ? e.message : String(e))
      return false
    }
  }

  function startAdd() {
    form = { name: '', pin: '', child: false, access: { allLibraries: true, libraryIds: [] } }
    editing = null
    adding = true
  }

  function startEdit(p) {
    form = { name: p.name, pin: '', child: p.child, access: { ...p.access, libraryIds: [...p.access.libraryIds] } }
    adding = false
    editing = p.id
  }

  // A kids profile always has listed libraries, so no new one is shown to the child by itself.
  function setChild(on) {
    form.child = on
    if (on) form.access = { ...form.access, allLibraries: false }
  }

  const save = (e) => {
    e.preventDefault()
    run(async () => {
      if (adding) await api.createProfile({ ...form, pin: form.pin || null })
      else await api.updateProfile(editing, { name: form.name, pin: form.pin || null, child: form.child, access: form.access })
      adding = false
      editing = null
    })
  }

  const accessLabel = (p) => (p.access.allLibraries ? tx.profiles.allLibraries : tx.profiles.someLibraries.replace('{n}', p.access.libraryIds.length))

  load()
</script>

{#if data}
  <article class="card">
    <h3>{tx.profiles.title}</h3>
    <p class="muted small">{tx.profiles.intro}</p>
    {#if data.profiles.length === 0 && !adding}<p class="muted">{tx.profiles.noProfiles}</p>{/if}
    <ul class="plain profile-list">
      {#each data.profiles as p}
        <li>
          {#if editing === p.id}
            {@render editor()}
          {:else}
            <span><strong>{p.name}</strong> <span class="badge" class:bad={!p.hasPin}>{p.hasPin ? tx.profiles.hasPin : tx.profiles.noPin}</span> {#if p.child}<span class="badge">{tx.profiles.child}</span>{/if} <span class="muted small">{accessLabel(p)}</span></span>
            {#if confirming === p.id}
              <span class="row">{tx.profiles.confirmRemove}
                <button class="small-btn danger" onclick={() => run(async () => { await api.removeProfile(p.id); confirming = null })}>{tx.yes}</button>
                <button class="small-btn" onclick={() => (confirming = null)}>{tx.no}</button></span>
            {:else}
              <span class="row">
                <button class="small-btn" onclick={() => startEdit(p)}>{tx.admin.edit}</button>
                {#if p.hasPin}<button class="small-btn" onclick={() => run(() => api.updateProfile(p.id, { pin: '' }))}>{tx.profiles.removePin}</button>{/if}
                <button class="small-btn" onclick={() => (confirming = p.id)}>{tx.profiles.remove}</button>
              </span>
            {/if}
          {/if}
        </li>
      {/each}
    </ul>
    {#if adding}{@render editor()}{:else if editing === null}<button class="primary" onclick={startAdd}>{tx.profiles.add}</button>{/if}
  </article>

  <article class="card">
    <h3>{tx.profiles.mainPin}</h3>
    <p class="muted small">{data.owner.hasPin ? tx.profiles.mainPinSet : tx.profiles.mainPinNone} {tx.profiles.mainPinNote}</p>
    <form class="row" onsubmit={(e) => { e.preventDefault(); run(async () => { await api.setAccountPin(mainPin); mainPin = '' }) }}>
      <input class="pin-mask pin-small" type={pinType} autocomplete="off" data-1p-ignore data-lpignore="true" data-form-type="other" inputmode="numeric" pattern={"[0-9]{4,8}"} maxlength="8" bind:value={mainPin} aria-label={tx.profiles.mainPin} />
      <button class="primary" disabled={mainPin.length < 4}>{tx.profiles.setPin}</button>
      {#if data.owner.hasPin}<button type="button" onclick={() => run(() => api.setAccountPin(''))}>{tx.profiles.removePin}</button>{/if}
    </form>
  </article>
{/if}

{#snippet editor()}
  <form class="profile-form" onsubmit={save}>
    <label>{tx.profiles.name}<input bind:value={form.name} maxlength="40" required /></label>
    <label>{adding ? tx.profiles.pinOptional : tx.profiles.newPin}<input class="pin-mask" type={pinType} autocomplete="off" data-1p-ignore data-lpignore="true" data-form-type="other" inputmode="numeric" pattern={"[0-9]{4,8}"} maxlength="8" bind:value={form.pin} /></label>
    <label class="check"><input type="checkbox" checked={form.child} onchange={(e) => setChild(e.currentTarget.checked)} />{tx.profiles.childProfile}</label>
    <p class="muted small">{tx.profiles.childNote}{#if form.child && !data.owner.hasPin}{' '}<strong>{tx.profiles.childNeedsPin}</strong>{/if}</p>
    <div class="field"><span class="label">{tx.access.title}</span><LibraryAccess {tx} {libraries} chosen={form.child} bind:access={form.access} /></div>
    <div class="row">
      <button type="button" onclick={() => { adding = false; editing = null }}>{tx.admin.cancel}</button>
      <button class="primary" disabled={form.child && !data.owner.hasPin}>{adding ? tx.profiles.add : tx.admin.save}</button>
    </div>
  </form>
{/snippet}
