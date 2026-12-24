<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Connect a device: the user confirms the code shown on the TV; the device gets a sign-in of their account. -->
<script>
  import { api, ApiError } from './api.js'

  let { tx, initialCode = '' } = $props()
  // svelte-ignore state_referenced_locally
  let code = $state(initialCode.replace(/\D/g, '').slice(0, 8))
  let busy = $state(false)
  let error = $state('')
  let done = $state(false)

  const pretty = (c) => c.replace(/\D/g, '').slice(0, 8).replace(/^(\d{4})(\d)/, '$1 $2')

  async function confirm(e) {
    e.preventDefault()
    busy = true
    error = ''
    try {
      await api.approveDevice(code)
      done = true
    } catch (err) {
      error = err instanceof ApiError ? (err.status === 404 ? tx.pair.invalid : err.message) : String(err)
    } finally {
      busy = false
    }
  }
</script>

<section class="pair card narrow">
  <h1>{tx.pair.title}</h1>
  {#if done}
    <p class="ok" role="status">✓ {tx.pair.done}</p>
    <p class="muted">{tx.pair.doneHint}</p>
    <div class="row center"><button onclick={() => { done = false; code = '' }}>{tx.pair.another}</button><a class="button primary" href="#/">{tx.browse.home}</a></div>
  {:else}
    <p class="muted">{tx.pair.hint}</p>
    <form onsubmit={confirm}>
      {#if error}<p class="error" role="alert">{error}</p>{/if}
      <!-- svelte-ignore a11y_autofocus -->
      <input class="pair-input" inputmode="numeric" autocomplete="off" autofocus aria-label={tx.pair.code} placeholder="0000 0000" value={pretty(code)} oninput={(e) => { code = e.currentTarget.value.replace(/\D/g, '').slice(0, 8); e.currentTarget.value = pretty(code) }} />
      <div class="row center"><button class="primary big" disabled={busy || code.length !== 8}>{tx.pair.confirm}</button></div>
    </form>
  {/if}
</section>
