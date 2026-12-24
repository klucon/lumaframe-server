<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- My account → Playback: the audio and subtitle language of the active profile; applies to the web, TV and mobile. -->
<script>
  import { api, ApiError } from './api.js'
  import Icon from './Icon.svelte'

  let { tx, onerror = () => {}, onsaved = () => {} } = $props()
  const t = $derived(tx.preferences)
  // The most common languages; ISO 639-1 code (the server also accepts 639-2).
  const LANGS = ['cs', 'sk', 'en', 'de', 'pl', 'fr', 'es', 'it', 'hu', 'ru', 'uk', 'ja']
  let prefs = $state(null)

  $effect(() => {
    api.preferences().then((p) => (prefs = p)).catch((e) => onerror(e instanceof ApiError ? e.message : String(e)))
  })

  async function save(e) {
    e.preventDefault()
    try {
      prefs = await api.setPreferences({ audioLanguage: prefs.audioLanguage || null, subtitleLanguage: prefs.subtitleLanguage || null, subtitleMode: prefs.subtitleMode })
      onsaved()
    } catch (err) {
      onerror(err instanceof ApiError ? err.message : String(err))
    }
  }
  const name = (code) => t.languages[code] ?? code
</script>

<article class="panel narrow-panel">
  <h3 class="panel-title"><Icon name="play" size={18} />{t.title}</h3>
  <p class="muted small">{t.help}</p>
  {#if prefs}
    <form class="stack" onsubmit={save}>
      <label>{t.audio}
        <select bind:value={prefs.audioLanguage}>
          <option value={null}>{t.fromFile}</option>
          {#each LANGS as code}<option value={code}>{name(code)}</option>{/each}
          {#if prefs.audioLanguage && !LANGS.includes(prefs.audioLanguage)}<option value={prefs.audioLanguage}>{prefs.audioLanguage}</option>{/if}
        </select>
      </label>
      <label>{t.subtitles}
        <select bind:value={prefs.subtitleLanguage}>
          <option value={null}>{t.none}</option>
          {#each LANGS as code}<option value={code}>{name(code)}</option>{/each}
          {#if prefs.subtitleLanguage && !LANGS.includes(prefs.subtitleLanguage)}<option value={prefs.subtitleLanguage}>{prefs.subtitleLanguage}</option>{/if}
        </select>
      </label>
      <label>{t.mode}
        <select bind:value={prefs.subtitleMode}>
          {#each ['auto', 'always', 'forced', 'off'] as m}<option value={m}>{t.modes[m]}</option>{/each}
        </select>
      </label>
      <button class="adm-btn primary">{tx.admin.save}</button>
    </form>
  {/if}
</article>
