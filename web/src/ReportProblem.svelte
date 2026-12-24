<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Report a playback problem to the administrator: the title and the data the viewer currently sees in the Info menu. -->
<script>
  import { api } from './api.js'
  import Icon from './Icon.svelte'

  let { tx, title, read = () => [] } = $props()
  let phase = $state('')
  let error = $state('')

  async function send() {
    phase = 'busy'
    error = ''
    let details = []
    try {
      details = read().filter(([, value]) => value).map(([label, value]) => ({ label, value: String(value) }))
    } catch {
      /* the player did not start – the report goes out with the title only */
    }
    try {
      await api.reportPlayback({ title: title || '–', details })
      phase = 'sent'
    } catch (e) {
      phase = ''
      error = e.message
    }
  }
</script>

<span class="report">
  <button type="button" class="report-btn" onclick={send} disabled={phase !== ''}><Icon name={phase === 'sent' ? 'check' : 'flag'} size={18} /> {phase === 'sent' ? tx.player.reportSent : tx.player.report}</button>
  {#if error}<span class="error-text" role="alert">{error}</span>{/if}
</span>
