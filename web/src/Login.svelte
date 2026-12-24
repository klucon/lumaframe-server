<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<script>
  import { api, ApiError } from './api.js'

  let { tx, onlogin } = $props()
  let username = $state('')
  let password = $state('')
  let error = $state('')
  let busy = $state(false)

  async function submit(e) {
    e.preventDefault()
    error = ''
    busy = true
    try {
      const session = await api.login(username, password)
      password = ''
      onlogin(session)
    } catch (err) {
      error = err instanceof ApiError ? err.message : String(err)
    } finally {
      busy = false
    }
  }
</script>

<section class="card narrow">
  <h2>{tx.admin.loginTitle}</h2>
  {#if error}<p class="error" role="alert">{error}</p>{/if}
  <form onsubmit={submit}>
    <label>{tx.username}<input bind:value={username} autocomplete="username" required /></label>
    <label>{tx.admin.password}<input type="password" bind:value={password} autocomplete="current-password" required /></label>
    <div class="row end"><button class="primary" disabled={busy}>{tx.login}</button></div>
  </form>
</section>
