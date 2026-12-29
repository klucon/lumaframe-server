<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!--
  Continue at the top of a library (big test 27. 12.): titles in progress of this library only, the last opened first –
  Reading for books, Listening for spoken word, Continue watching for video; a show library adds Next up. Hidden when
  empty; music and photos keep no progress. Home no longer mixes these rows across libraries.
-->
<script>
  import { api } from './api.js'
  import { clock } from './i18n.js'
  import Poster from './Poster.svelte'
  import Row from './Row.svelte'
  import { playQueue } from './queue.svelte.js'
  import { playAudiobook } from './audio.svelte.js'

  let { tx, library } = $props()
  const READING = ['books', 'comics']
  const LISTENING = ['audiobooks', 'podcasts']
  const NONE = ['music', 'photos', 'livetv', 'vod', 'radio']
  let items = $state([])
  let next = $state([])
  const pad = (n) => String(n ?? 0).padStart(2, '0')
  const title = $derived(READING.includes(library.type) ? tx.library2.reading : LISTENING.includes(library.type) ? tx.library2.listening : tx.play.continue)
  const percent = (c) => (c.durationMs ? Math.min(100, Math.round((c.positionMs / c.durationMs) * 100)) : 0)
  // books: progress is chapter/page ×1000, so a share, not time; audio and video: time left
  const subtitle = (c) => (c.item.kind === 'book' ? tx.library2.read.replace('{p}', percent(c)) : c.durationMs ? tx.play.left.replace('{t}', clock(c.durationMs - c.positionMs)) : clock(c.positionMs))
  const href = (c) => (c.item.kind === 'book' || c.item.kind === 'audiobook' ? `#/item/${c.item.id}` : `#/play/${c.item.id}`)

  // svelte-ignore state_referenced_locally
  if (!NONE.includes(library.type)) {
    api.continueWatching(20, library.id).then((c) => (items = c)).catch(() => (items = []))
    if (library.type === 'shows' || library.type === 'mixed')
      api.nextUp({ limit: 40 }).then((n) => (next = n.filter((x) => x.item.libraryId === library.id).slice(0, 20))).catch(() => (next = []))
  }
</script>

{#if items.length}
  <Row {tx} {title}>
    {#each items as c (c.item.id)}
      <div class="continue-card" class:tall={c.item.kind === 'book' || c.item.kind === 'audiobook'}>
        <Poster href={href(c)} onclick={c.item.kind === 'audiobook' ? () => playAudiobook(c.item.id) : null} contain={c.item.kind === 'audiobook' || c.item.kind === 'book'} title={c.seriesTitle ? `${c.seriesTitle} · ${c.item.title}` : c.item.title} subtitle={subtitle(c)} image={c.item.image} wide={c.item.kind !== 'book'} width={c.item.kind === 'book' ? 240 : 480} />
        {#if c.durationMs}<div class="meter thin"><div style="width: {percent(c)}%"></div></div>{/if}
      </div>
    {/each}
  </Row>
{/if}
{#if next.length}
  <Row {tx} title={tx.home.nextUp}>
    {#each next as n (n.item.id)}
      <Poster href="#/item/{n.item.id}" onclick={() => playQueue({ item: n.seriesId, start: n.item.id })} title={n.seriesTitle} subtitle={`S${pad(n.item.season)}E${pad(n.item.episode)} · ${n.item.title}`} image={n.item.image ?? `/api/v1/items/${n.seriesId}/images/poster`} wide width={480} />
    {/each}
  </Row>
{/if}
