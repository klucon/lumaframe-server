// SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka
// Series seasons and episodes: seasons from the newest, episodes from the newest (the default throughout Lumaframe).

/** Seasons from the newest (by number; specials = 0 at the end). */
export function newestSeasons(seasons, number = (s) => s.season) {
  return [...seasons].sort((a, b) => (number(b) ?? -1) - (number(a) ?? -1))
}

/** Season episodes from the newest. */
export function newestEpisodes(episodes) {
  return [...episodes].sort((a, b) => (b.episode ?? 0) - (a.episode ?? 0))
}

/** The first unwatched episode of a season (in progress or the next one after the last watched); episodes in broadcast order. */
export function nextUnwatched(episodes, userData) {
  const lastWatched = episodes.findLastIndex((c) => userData?.[c.id]?.played)
  const unwatched = (c) => !userData?.[c.id]?.played
  return episodes.slice(lastWatched + 1).find(unwatched) ?? episodes.find(unwatched) ?? null
}
