<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Router: the wizard (before the setup is finished), sign-in, administration / My account. -->
<script>
  import { api, ApiError, setCsrf, setErrorTexts } from './api.js'
  import { t } from './i18n.js'
  import Wizard from './Wizard.svelte'
  import Login from './Login.svelte'
  import Admin from './Admin.svelte'
  import Home from './Home.svelte'
  import ProfilePicker from './ProfilePicker.svelte'
  import { clearQueue } from './queue.svelte.js'
  import AudioBar from './AudioBar.svelte'
  import { stopAudio } from './audio.svelte.js'

  let status = $state(null)
  let user = $state(null)
  let language = $state('en')
  // After sign-in the main window; the server admin and My account have their own addresses (#/admin/page, #/account),
  // so F5 restores the open page and Back in the browser works.
  const ADMIN = /^#\/(admin|account)(?:\/([a-z]+))?/
  function adminRoute() {
    const m = location.hash.match(ADMIN)
    return m ? { view: m[1], page: m[1] === 'account' ? 'account' : (m[2] ?? 'overview') } : null
  }
  let view = $state(adminRoute()?.view ?? 'home')
  let adminPage = $state(adminRoute()?.page ?? 'overview')
  function routeChanged() {
    const r = adminRoute()
    if (r) {
      view = r.view
      adminPage = r.page
    } else if (view === 'admin' || view === 'account') {
      view = 'home'
    }
  }
  const openAdmin = (page = 'overview') => (location.hash = page === 'account' ? '#/account' : `#/admin/${page}`)
  const goHome = () => (location.hash = '#/')
  // The active session profile (null = the main profile) and data for the profile picker.
  let profile = $state(null)
  let picker = $state(null)
  let tx = $derived(t(language))
  $effect(() => setErrorTexts(tx.errors))

  // The server state and the sign-in are checked concurrently and the view is chosen once both are known – otherwise
  // the sign-in form would flash for a moment on page reload before the /auth/me response arrives.
  // Only 401 means "not signed in". A server outage (a restart during deployment: 502/503, a network error) does not
  // drop the sign-in – the page waits and tries again.
  let unavailable = $state(false)
  const meOrNull = () => api.me().catch((e) => (e instanceof ApiError && e.status === 401 ? null : Promise.reject(e)))
  async function load() {
    for (let attempt = 1; ; attempt++) {
      try {
        const [s, me] = await Promise.all([api.status(), meOrNull()])
        language = s.language
        if (s.completed && me) applyMe(me)
        else user = null
        status = s
        unavailable = false
        return
      } catch {
        unavailable = true
        await new Promise((resolve) => setTimeout(resolve, Math.min(attempt * 2000, 10000)))
      }
    }
  }

  async function refreshMe() {
    applyMe(await api.me())
  }

  function applyMe(me) {
    setCsrf(me.csrfToken)
    profile = me.profileId === null || me.profileId === undefined ? null : { id: me.profileId, name: me.profileName }
    user = me.user
  }

  // After sign-in: if the account has profiles, "Who is watching?" first.
  async function signedIn(session) {
    setCsrf(session.csrfToken)
    profile = null
    // Find out the profiles first, only then show – otherwise Home would flash for a moment before "Who is watching?".
    const data = await api.profiles().catch(() => ({ profiles: [] }))
    picker = data.profiles.length ? data : null
    view = picker ? 'pick' : 'home'
    user = session.user
  }

  async function openPicker() {
    stopAudio() // the progress belongs to the profile that was listening
    picker = await api.profiles()
    view = 'pick'
  }

  async function picked() {
    await refreshMe()
    picker = null
    view = 'home'
  }

  // Sign-out: away from the last page (the next sign-in starts on the home page) and delete the play queue.
  function signedOut() {
    setCsrf(null)
    user = null
    view = 'home'
    clearQueue()
    stopAudio()
    history.replaceState(null, '', location.pathname + location.search)
  }

  load()
</script>

<svelte:window onhashchange={routeChanged} />

{#if status?.completed && user}
  {#key user.id + view + (profile?.id ?? '')}
    {#if view === 'pick' && picker}
      <ProfilePicker {tx} data={picker} onpicked={picked} oncancel={profile !== null ? () => (view = 'home') : null} />
    {:else if view === 'home' || profile}
      <Home {tx} {user} {profile} onswitch={openPicker} onadmin={() => openAdmin()} onaccount={() => openAdmin('account')} onlogout={signedOut} />
    {:else}
      <Admin {tx} {user} initialPage={view === 'admin' ? adminPage : 'account'} onnavigate={openAdmin} onhome={goHome} onlogout={signedOut} onlanguage={(code) => (language = code)} />
    {/if}
  {/key}
  <!-- The audio player stays while browsing and when switching to the admin. -->
  <AudioBar {tx} />
{:else}
  <!-- The wizard and sign-in: centred on the page. -->
  <main class="center-page" class:login={status?.completed}>
    <div class="logo">Lumaframe <span>Server</span></div>
    {#if !status}
      <p class="muted">{unavailable ? tx.serverUnavailable : '…'}</p>
    {:else if !status.completed}
      <Wizard initialLanguage={status.language} ondone={load} />
    {:else}
      <Login {tx} onlogin={signedIn} />
    {/if}
  </main>
{/if}
