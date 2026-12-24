<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<script>
  import { api, setCsrf, ApiError } from './api.js'
  import { t } from './i18n.js'
  import LibraryForm from './LibraryForm.svelte'

  let { initialLanguage = 'en', ondone } = $props()
  // The initial language from the server; then the choice in the wizard changes it.
  // svelte-ignore state_referenced_locally
  let language = $state(initialLanguage)
  let tx = $derived(t(language))
  let step = $state(0)
  let loading = $state(true)
  let error = $state('')
  let completed = $state(false)
  let finished = $state(false)
  let hasAdmin = $state(false)
  let admin = $state(null)
  let env = $state(null)
  let libraries = $state([])
  let form = $state({ username: '', displayName: '', password: '', password2: '', setupCode: '' })
  let removing = $state(null)

  // An error belongs to the step in which it occurred; it disappears when moving to another step.
  $effect(() => {
    step
    error = ''
  })

  async function run(action) {
    error = ''
    try {
      await action()
    } catch (e) {
      error = e instanceof ApiError ? e.message : String(e)
    }
  }

  async function load() {
    await run(async () => {
      const s = await api.status()
      completed = s.completed
      hasAdmin = s.hasAdmin
      language = s.language
      if (hasAdmin && !completed) {
        try {
          const me = await api.me()
          admin = me.user
          setCsrf(me.csrfToken)
          step = 2
          await refresh()
        } catch {
          step = 1
        }
      }
    })
    loading = false
  }

  async function refresh() {
    libraries = await api.setupLibraries()
    env = await api.environment()
  }

  function chooseLanguage(code) {
    run(async () => {
      language = code
      if (!hasAdmin || admin) await api.setLanguage(code)
      step = 1
    })
  }

  function createAdmin() {
    if (form.password !== form.password2) {
      error = tx.passwordsDiffer
      return
    }
    run(async () => {
      const session = await api.createAdmin(form.username, form.displayName, form.password, form.setupCode)
      admin = session.user
      setCsrf(session.csrfToken)
      hasAdmin = true
      form.password = form.password2 = ''
      await refresh()
      step = 2
    })
  }

  function login() {
    run(async () => {
      const session = await api.login(form.username, form.password)
      admin = session.user
      setCsrf(session.csrfToken)
      form.password = ''
      await refresh()
      step = 2
    })
  }

  async function addLibrary({ name, type, folders }) {
    let ok = false
    await run(async () => {
      await api.addLibrary(name, type, folders)
      libraries = await api.setupLibraries()
      ok = true
    })
    return ok
  }

  const showError = (e) => (error = e instanceof ApiError ? e.message : String(e))

  function removeLibrary(id) {
    run(async () => {
      await api.removeLibrary(id)
      removing = null
      libraries = await api.setupLibraries()
    })
  }

  // Finished steps can be returned to by clicking; forward only with the button (the steps build on each other).
  function goTo(i) {
    if (i < step && (i < 2 || admin)) step = i
  }

  function finish() {
    run(async () => {
      await api.complete()
      finished = true
    })
  }

  load()
</script>

<h1>{tx.title}</h1>
  {#if loading}
    <p class="muted">…</p>
  {:else if finished}
    <section class="card">
      <h2>{tx.doneTitle}</h2>
      <p>{tx.doneText}</p>
      <div class="row end"><button class="primary" onclick={() => ondone?.()}>{tx.admin.title}</button></div>
    </section>
  {:else if completed}
    <section class="card"><p>{tx.alreadyDone}</p></section>
  {:else}
    <ol class="steps">
      {#each tx.steps as name, i}
        <li class:active={i === step} class:done={i < step}>
          {#if i < step}<button type="button" class="pill" onclick={() => goTo(i)}>{name}</button>{:else}{name}{/if}
        </li>
      {/each}
    </ol>

    <section class="card">
      {#if error}<p class="error" role="alert">{tx.error}: {error}</p>{/if}

      {#if step === 0}
        <p>{tx.languageIntro}</p>
        <div class="row">
          <button class:primary={language === 'cs'} onclick={() => chooseLanguage('cs')}>Čeština</button>
          <button class:primary={language === 'en'} onclick={() => chooseLanguage('en')}>English</button>
        </div>
      {:else if step === 1 && !hasAdmin}
        <p>{tx.adminIntro}</p>
        <form onsubmit={(e) => { e.preventDefault(); createAdmin() }}>
          <label>{tx.username}<input bind:value={form.username} autocomplete="username" required /></label>
          <label>{tx.displayName}<input bind:value={form.displayName} /></label>
          <label>{tx.password}<input type="password" bind:value={form.password} autocomplete="new-password" minlength="8" required /></label>
          <label>{tx.passwordAgain}<input type="password" bind:value={form.password2} autocomplete="new-password" required /></label>
          <label>{tx.setupCode}<input bind:value={form.setupCode} autocomplete="off" spellcheck="false" required /><span class="muted small">{tx.setupCodeHint}</span></label>
          <div class="row"><button type="button" onclick={() => (step = 0)}>{tx.back}</button><button class="primary">{tx.createAdmin}</button></div>
        </form>
      {:else if step === 1 && admin}
        <p>{tx.adminDone} <strong>{admin.displayName}</strong> ({admin.username})</p>
        <div class="row end"><button onclick={() => (step = 0)}>{tx.back}</button><button class="primary" onclick={() => (step = 2)}>{tx.next}</button></div>
      {:else if step === 1}
        <p>{tx.loginIntro}</p>
        <form onsubmit={(e) => { e.preventDefault(); login() }}>
          <label>{tx.username}<input bind:value={form.username} autocomplete="username" required /></label>
          <label>{tx.password}<input type="password" bind:value={form.password} autocomplete="current-password" required /></label>
          <div class="row"><button class="primary">{tx.login}</button></div>
        </form>
      {:else if step === 2}
        <p>{tx.librariesIntro}</p>
        {#if libraries.length === 0}<p class="muted">{tx.noLibraries}</p>{/if}
        <ul class="libs">
          {#each libraries as l}
            <li>
              <div><strong>{l.name}</strong> · {tx.types[l.type]}<br /><code>{l.folders.join(', ')}</code></div>
              {#if removing === l.id}
                <span class="confirm">{tx.confirmRemove}
                  <button type="button" class="small-btn danger" onclick={() => removeLibrary(l.id)}>{tx.yes}</button>
                  <button type="button" class="small-btn" onclick={() => (removing = null)}>{tx.no}</button>
                </span>
              {:else}
                <button type="button" class="small-btn" onclick={() => (removing = l.id)}>{tx.removeLibrary}</button>
              {/if}
            </li>
          {/each}
        </ul>
        <LibraryForm {tx} loadFolders={api.setupFolders} submitLabel={tx.addLibrary} onsubmit={addLibrary} onerror={showError} />
        <div class="row end"><button onclick={() => (step = 1)}>{tx.back}</button><button class="primary" onclick={() => (step = 3)}>{tx.next}</button></div>
      {:else if step === 3}
        <p>{tx.pluginsIntro}</p>
        <div class="row end"><button onclick={() => (step = 2)}>{tx.back}</button><button class="primary" onclick={() => (step = 4)}>{tx.next}</button></div>
      {:else if step === 4}
        <p>{tx.accessIntro}</p>
        {#if env?.inContainer}
          <p>{tx.accessContainer}</p>
        {:else}
          <ul>{#each env?.networkAddresses ?? [] as a}<li><code>http://{a.includes(':') ? `[${a}]` : a}:{env.port}/</code></li>{/each}</ul>
          <p class="muted">{tx.accessDocker}</p>
        {/if}
        <p>{tx.accessPort}: <code>{env?.port}</code> · {tx.accessPublic}: {#if env?.publicUrl}<code>{env.publicUrl}</code>{:else}<span class="muted">{tx.accessPublicNone}</span>{/if}</p>
        <p class="muted">{tx.accessInternet}</p>
        <div class="row end"><button onclick={() => (step = 3)}>{tx.back}</button><button class="primary" onclick={() => (step = 5)}>{tx.next}</button></div>
      {:else if step === 5}
        <p>{tx.hardwareIntro}</p>
        <ul>
          <li>{tx.hardwareRender}: {#if env?.renderNodes.length}{tx.hardwareFound} <code>{env.renderNodes.join(', ')}</code>{:else}{tx.hardwareNone}{/if}</li>
        </ul>
        <p class="muted">{tx.hardwareNote}</p>
        <div class="row end"><button onclick={() => (step = 4)}>{tx.back}</button><button class="primary" onclick={() => (step = 6)}>{tx.next}</button></div>
      {:else}
        <p>{tx.summaryIntro}</p>
        <dl>
          <dt>{tx.summaryLanguage}</dt><dd>{language === 'cs' ? 'Čeština' : 'English'}</dd>
          <dt>{tx.summaryAdmin}</dt><dd>{admin?.displayName} ({admin?.username})</dd>
          <dt>{tx.summaryLibraries}</dt><dd>{libraries.length ? libraries.map((l) => l.name).join(', ') : '—'}</dd>
        </dl>
        <div class="row end"><button onclick={() => (step = 5)}>{tx.back}</button><button class="primary" onclick={finish}>{tx.finish}</button></div>
      {/if}
    </section>
  {/if}
