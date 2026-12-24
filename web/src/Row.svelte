<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- A horizontal row (posters, tiles): a heading, an optional subtitle and a "Show more ›" link, arrows for scrolling with the mouse. -->
<script>
  let { tx, title, subtitle = '', more = null, children } = $props()
  let track = $state(null)
  let atStart = $state(true)
  let atEnd = $state(false)

  function update() {
    if (!track) return
    atStart = track.scrollLeft <= 4
    atEnd = track.scrollLeft + track.clientWidth >= track.scrollWidth - 4
  }
  // Scrolling by almost the whole visible width, so it is clear where the row continues.
  function scroll(direction) {
    track?.scrollBy({ left: direction * track.clientWidth * 0.85, behavior: 'smooth' })
  }
  $effect(() => {
    if (!track) return
    update()
    const observer = new ResizeObserver(update)
    observer.observe(track)
    return () => observer.disconnect()
  })
</script>

<section class="row-section">
  <header class="row-head">
    <h2>{title}</h2>
    {#if subtitle}<span class="row-sub">{subtitle}</span>{/if}
    {#if more}<a class="row-more" href={more}>{tx.home.more} <span aria-hidden="true">›</span></a>{/if}
  </header>
  <div class="row-wrap">
    {#if !atStart}<button class="row-arrow prev" aria-label={tx.home.prev} onclick={() => scroll(-1)}>‹</button>{/if}
    <div class="row-track" bind:this={track} onscroll={update}>
      {@render children()}
    </div>
    {#if !atEnd}<button class="row-arrow next" aria-label={tx.home.next} onclick={() => scroll(1)}>›</button>{/if}
  </div>
</section>
