// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Ondřej Klučka
// Library types (docs/architecture/LIBRARY-TYPES.md).
export const TYPES = ['movies', 'shows', 'mixed', 'music', 'audiobooks', 'podcasts', 'photos', 'books', 'comics', 'musicvideos', 'videos', 'vod', 'livetv', 'radio']
// Libraries without folders – add-ons supply the content.
export const ADDON_TYPES = ['vod', 'livetv', 'radio']
// Types the scanner can load (mirrors LibraryType.supported on the server); the others (comics, podcasts) will come later.
export const SUPPORTED = ['movies', 'shows', 'mixed', 'videos', 'musicvideos', 'audiobooks', 'music', 'books', 'photos']

// Metadata languages and countries – the same as on the server (MetadataLocale).
export const METADATA_LANGUAGES = ['cs', 'sk', 'en', 'de', 'pl', 'hu', 'fr', 'es', 'it', 'ru', 'uk']
export const METADATA_COUNTRIES = ['CZ', 'SK', 'US', 'GB', 'DE', 'AT', 'PL', 'HU', 'FR', 'ES', 'IT']
