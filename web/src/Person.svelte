<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- The person page: photo, birth and death with age, biography and titles from the library (roles and jobs). -->
<script>
  import { api, ApiError } from './api.js'
  import Poster from './Poster.svelte'
  import { plural } from './i18n.js'

  let { tx, id } = $props()
  let person = $state(null)
  let error = $state('')
  let fullBio = $state(false)
  let filter = $state('all')

  async function load() {
    try {
      person = await api.person(id)
    } catch (e) {
      error = e instanceof ApiError && e.status === 404 ? tx.person.notFound : e instanceof ApiError ? e.message : String(e)
    }
  }
  load()

  const locale = $derived(tx.locale)
  const parse = (iso) => (iso ? new Date(`${iso}T12:00:00`) : null)
  const date = (iso) => parse(iso)?.toLocaleDateString(locale, { day: 'numeric', month: 'long', year: 'numeric' })
  // Age in whole years to today, or to the day of death.
  function years(fromIso, toIso) {
    const from = parse(fromIso)
    const to = toIso ? parse(toIso) : new Date()
    if (!from || !to) return null
    let n = to.getFullYear() - from.getFullYear()
    if (to.getMonth() < from.getMonth() || (to.getMonth() === from.getMonth() && to.getDate() < from.getDate())) n--
    return n >= 0 ? n : null
  }
  const age = $derived(person ? years(person.birthday, person.deathday) : null)
  const paragraphs = $derived((person?.biography ?? '').split(/\n\s*\n/).map((p) => p.trim()).filter(Boolean))
  const longBio = $derived(paragraphs.length > 2 || (person?.biography?.length ?? 0) > 700)
  const acting = $derived(person?.credits.filter((c) => c.roles.length || !c.jobs.length) ?? [])
  const working = $derived(person?.credits.filter((c) => c.jobs.length) ?? [])
  const initials = (name) => name.split(/\s+/).map((p) => p[0]).join('').slice(0, 2).toUpperCase()
  const job = (j) => tx.jobs[j] ?? j
  // The complete filmography: library titles highlighted and clickable, others with a link to TMDB.
  const films = $derived(
    (person?.filmography ?? []).filter((f) => filter === 'all' || (filter === 'library' ? f.itemId : !f.itemId)),
  )
  const owned = $derived((person?.filmography ?? []).filter((f) => f.itemId).length)
  const tmdbUrl = (f) => `https://www.themoviedb.org/${f.mediaType === 'tv' ? 'tv' : 'movie'}/${encodeURIComponent(f.providerId)}`
  const filmWhat = (f) =>
    [f.roles.join(' / '), f.jobs.map(job).join(', '), f.mediaType === 'tv' && f.episodes ? plural(tx.catalog.episodes, f.episodes) : null]
      .filter(Boolean)
      .join(' · ')
  const subtitle = (c, what) =>
    [c.item.year, what, c.episodes ? plural(tx.catalog.episodes, c.episodes) : null].filter(Boolean).join(' · ')
</script>

<main class="page2 person-page">
  {#if error}
    <p class="error">{error}</p>
  {:else if person}
    <header class="person-head">
      <span class="person-photo">{#if person.image}<img src="{person.image}?width=400" alt="" />{:else}{initials(person.name)}{/if}</span>
      <div class="person-info">
        <h1>{person.name}</h1>
        {#if person.knownFor}<p class="muted">{tx.departments[person.knownFor] ?? person.knownFor}</p>{/if}
        <dl class="facts">
          {#if person.birthday}<dt>{tx.person.born}</dt><dd>{date(person.birthday)}{#if person.birthplace}<span class="muted"> · {person.birthplace}</span>{/if}</dd>{/if}
          {#if !person.birthday && person.birthplace}<dt>{tx.person.birthplace}</dt><dd>{person.birthplace}</dd>{/if}
          {#if person.deathday}<dt>{tx.person.died}</dt><dd>{date(person.deathday)}</dd>{/if}
          {#if age !== null}<dt>{person.deathday ? tx.person.ageAtDeath : tx.person.age}</dt><dd>{plural(tx.person.years, age)}</dd>{/if}
          <dt>{tx.person.inLibrary}</dt><dd>{plural(tx.person.titles, person.credits.length)}</dd>
        </dl>
        {#if person.biographyFallback && paragraphs.length}<p class="bio-notice">{tx.person.fallback}</p>{/if}
        {#if paragraphs.length}
          <div class="person-bio" class:clamped={longBio && !fullBio}>
            {#each paragraphs as p}<p>{p}</p>{/each}
          </div>
          {#if longBio}<button class="link-btn" onclick={() => (fullBio = !fullBio)}>{fullBio ? tx.person.less : tx.person.more}</button>{/if}
        {/if}
        <p class="links">
          <a href="https://www.themoviedb.org/person/{encodeURIComponent(person.providerId)}" target="_blank" rel="noopener noreferrer">TMDB ↗</a>
          {#if person.biographySource === 'wikipedia' && person.biographyUrl}<a href={person.biographyUrl} target="_blank" rel="noopener noreferrer">{tx.person.wikipedia} ↗</a>{/if}
        </p>
        {#if person.biographySource === 'wikipedia'}<p class="muted small">{tx.person.wikiLicense}</p>{/if}
      </div>
    </header>

    {#if acting.length}
      <section class="person-credits">
        <h2 class="section-title">{tx.person.acting} <span class="muted small">{acting.length}</span></h2>
        <div class="poster-grid">
          {#each acting as c (c.item.id)}
            <Poster href="#/item/{c.item.id}" title={c.item.title} subtitle={subtitle(c, c.roles.join(' / '))} image={c.item.image} />
          {/each}
        </div>
      </section>
    {/if}
    {#if working.length}
      <section class="person-credits">
        <h2 class="section-title">{tx.person.crew} <span class="muted small">{working.length}</span></h2>
        <div class="poster-grid">
          {#each working as c (c.item.id)}
            <Poster href="#/item/{c.item.id}" title={c.item.title} subtitle={subtitle(c, c.jobs.map(job).join(', '))} image={c.item.image} />
          {/each}
        </div>
      </section>
    {/if}
    {#if person.filmography.length}
      <section class="person-credits">
        <div class="filmo-head">
          <h2 class="section-title">{tx.person.filmography} <span class="muted small">{person.filmography.length} · {tx.person.ownedCount.replace('{n}', owned)}</span></h2>
          <div class="tabs filmo-tabs" role="tablist">
            {#each [['all', tx.person.filterAll], ['library', tx.person.filterLibrary], ['missing', tx.person.filterMissing]] as [key, title]}
              <button role="tab" aria-selected={filter === key} class:active={filter === key} onclick={() => (filter = key)}>{title}</button>
            {/each}
          </div>
        </div>
        <ol class="filmo">
          {#each films as f (f.mediaType + f.providerId)}
            <li class:owned={f.itemId}>
              <span class="filmo-year">{f.year ?? '—'}</span>
              <span class="filmo-main">
                {#if f.itemId}<a href="#/item/{f.itemId}"><strong>{f.title}</strong></a>{:else}<a href={tmdbUrl(f)} target="_blank" rel="noopener noreferrer">{f.title} ↗</a>{/if}
                {#if filmWhat(f)}<span class="muted small">{filmWhat(f)}</span>{/if}
              </span>
              <span class="filmo-tags">
                <span class="tag">{f.mediaType === 'tv' ? tx.person.series : tx.person.movie}</span>
                {#if f.itemId}<span class="tag accent">{tx.person.owned}</span>{/if}
              </span>
            </li>
          {:else}
            <li class="muted">{tx.person.filterEmpty}</li>
          {/each}
        </ol>
      </section>
    {/if}
  {:else}
    <p class="muted">{tx.browse.loading}</p>
  {/if}
</main>
