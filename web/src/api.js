// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Ondřej Klučka
// Server API calls. The CSRF token from sign-in is sent with modifying requests.

let csrfToken = null

export function setCsrf(token) {
  csrfToken = token
}

// Error messages in the UI language: by the reason, otherwise by the code; the server text is a fallback.
let errorTexts = null
export function setErrorTexts(texts) {
  errorTexts = texts
}
function translate(problem) {
  if (!errorTexts || !problem) return null
  const text = (problem.reason && errorTexts.reasons?.[problem.reason]) || errorTexts.codes?.[problem.code]
  return text ? text.replace(/\{(\w+)\}/g, (_, key) => problem.params?.[key] ?? '') : null
}

export class ApiError extends Error {
  constructor(status, problem) {
    super(translate(problem) || problem?.title || `HTTP ${status}`)
    this.status = status
    this.code = problem?.code
    this.reason = problem?.reason
  }
}

// Query parameters without empty values ("?path=…&q=…").
function query(params) {
  const parts = Object.entries(params).filter(([, v]) => v).map(([k, v]) => k + '=' + encodeURIComponent(v))
  return parts.length ? '?' + parts.join('&') : ''
}

async function request(method, path, body) {
  return requestWith(method, path, body)
}

async function requestWith(method, path, body, signal) {
  const headers = {}
  if (body !== undefined) headers['Content-Type'] = 'application/json'
  if (method !== 'GET' && csrfToken) headers['X-CSRF-Token'] = csrfToken
  const response = await fetch(path, {
    method,
    headers,
    credentials: 'same-origin',
    body: body === undefined ? undefined : JSON.stringify(body),
    signal,
  })
  if (!response.ok) {
    const problem = await response.json().catch(() => null)
    throw new ApiError(response.status, problem)
  }
  // An empty body (204, 202 Run now …) = null; previously a 202 without a body ended with a JSON error.
  const text = await response.text()
  return text ? JSON.parse(text) : null
}

// A file as the request body (backup restore).
async function upload(path, file, type) {
  const headers = { 'Content-Type': type }
  if (csrfToken) headers['X-CSRF-Token'] = csrfToken
  const response = await fetch(path, { method: 'POST', headers, credentials: 'same-origin', body: file })
  if (!response.ok) throw new ApiError(response.status, await response.json().catch(() => null))
  const text = await response.text()
  return text ? JSON.parse(text) : null
}

export const api = {
  status: () => request('GET', 'api/v1/setup/status'),
  systemInfo: () => request('GET', 'api/v1/system/info'),
  me: () => request('GET', 'api/v1/auth/me'),
  login: (username, password) => request('POST', 'api/v1/auth/login', { username, password }),
  setLanguage: (language) => request('POST', 'api/v1/setup/language', { language }),
  createAdmin: (username, displayName, password, setupCode) =>
    request('POST', 'api/v1/setup/admin', { username, displayName, password, setupCode }),
  environment: () => request('GET', 'api/v1/setup/environment'),
  // The setup wizard: its own names, so the library keys of the same name below do not overwrite them.
  setupLibraries: () => request('GET', 'api/v1/setup/libraries'),
  setupFolders: (path, q) => request('GET', 'api/v1/setup/folders' + query({ path, q })),
  addLibrary: (name, type, folders) => request('POST', 'api/v1/setup/libraries', { name, type, folders }),
  removeLibrary: (id) => request('DELETE', 'api/v1/setup/libraries/' + id),
  complete: () => request('POST', 'api/v1/setup/complete'),
  logout: () => request('POST', 'api/v1/auth/logout'),
  changeOwnPassword: (current, next) => request('POST', 'api/v1/me/password', { current, new: next }),
  profiles: () => request('GET', 'api/v1/me/profiles'),
  createProfile: (profile) => request('POST', 'api/v1/me/profiles', profile),
  updateProfile: (id, changes) => request('PATCH', 'api/v1/me/profiles/' + id, changes),
  removeProfile: (id) => request('DELETE', 'api/v1/me/profiles/' + id),
  setAccountPin: (pin) => request('PUT', 'api/v1/me/pin', { pin }),
  preferences: () => request('GET', 'api/v1/me/preferences'),
  setPreferences: (p) => request('PUT', 'api/v1/me/preferences', p),
  switchProfile: (profileId, pin) => request('POST', 'api/v1/me/profile', { profileId, pin }),
  // Connect a device by code
  approveDevice: (code) => request('POST', 'api/v1/auth/device/approve', { code }),
  libraries: () => request('GET', 'api/v1/libraries'),
  items: (libraryId, params) => request('GET', 'api/v1/libraries/' + libraryId + '/items' + query(params)),
  letters: (libraryId, params) => request('GET', 'api/v1/libraries/' + libraryId + '/letters' + query(params)),
  random: (libraryId, params) => request('GET', 'api/v1/libraries/' + libraryId + '/random' + query(params)),
  // Live TV
  live: {
    channels: () => request('GET', 'api/v1/live/channels'),
    now: () => request('GET', 'api/v1/live/now'),
    guide: (hours) => request('GET', 'api/v1/live/guide' + query({ hours })),
    channelGuide: (id) => request('GET', 'api/v1/live/channels/' + id + '/guide'),
    // Programme reminders
    reminders: () => request('GET', 'api/v1/live/reminders'),
    remind: (channelId, p, autoSwitch = false) => request('PUT', 'api/v1/live/reminders', { channelId, start: p.start, stop: p.stop, title: p.title, autoSwitch }),
    forget: (channelId, start) => request('DELETE', 'api/v1/live/reminders' + query({ channelId, start })),
    // Recording; without a start the programme currently on
    recordings: () => request('GET', 'api/v1/live/recordings'),
    record: (channelId, start, repeat = false) => request('POST', 'api/v1/live/recordings', { channelId, start: start ?? null, repeat }),
    cancelRecording: (channelId, start, repeat = false) => request('DELETE', 'api/v1/live/recordings' + query({ channelId, start, repeat: repeat ? 1 : undefined })),
    deleteRecording: (id) => request('DELETE', 'api/v1/live/recordings/' + id),
    setRecordingRule: (id, rule) => request('PUT', 'api/v1/live/recordings/rules/' + id, rule),
    deleteRecordingRule: (id) => request('DELETE', 'api/v1/live/recordings/rules/' + id),
    play: (id, transcode, source, tracks = {}) =>
      request('POST', 'api/v1/live/channels/' + id + '/play' + query({
        transcode: transcode ? 1 : undefined,
        source: source || undefined,
        audio: tracks.audio || undefined,
        subtitle: tracks.subtitle != null ? String(tracks.subtitle) : undefined,
        dash: tracks.dash ? 1 : undefined,
        shift: 1, // the player can pause and seek
        language: tracks.language || undefined,
        width: tracks.width || undefined,
      })),
    tracks: (session) => request('GET', 'api/v1/live/' + session + '/tracks'),
    stop: (session) => request('DELETE', 'api/v1/live/' + session),
    stopDash: (session) => request('DELETE', 'api/v1/live/dash/' + session),
    addons: () => request('GET', 'api/v1/admin/live/addons'),
    categories: (addon) => request('GET', 'api/v1/admin/live/' + encodeURIComponent(addon) + '/categories'),
    setCategories: (addon, ids, enabled) => request('PUT', 'api/v1/admin/live/' + encodeURIComponent(addon) + '/categories', { ids, enabled }),
    setCategory: (addon, id, change) => request('PUT', 'api/v1/admin/live/' + encodeURIComponent(addon) + '/categories/' + encodeURIComponent(id), change),
    sync: (addon, what) => request('POST', 'api/v1/admin/live/' + encodeURIComponent(addon) + '/' + what + '/sync'),
    adminChannels: (addon) => request('GET', 'api/v1/admin/live/' + encodeURIComponent(addon) + '/channels'),
    setChannel: (id, change) => request('PUT', 'api/v1/admin/live/channels/' + id, change),
    stations: () => request('GET', 'api/v1/admin/live/stations'),
    setStation: (id, change) => request('PUT', 'api/v1/admin/live/stations/' + id, change),
    // Custom categories
    groups: () => request('GET', 'api/v1/admin/live/groups'),
    createGroup: (name) => request('POST', 'api/v1/admin/live/groups', { name }),
    setGroups: (change) => request('PUT', 'api/v1/admin/live/groups', change),
    renameGroup: (id, name) => request('PUT', 'api/v1/admin/live/groups/' + id, { name }),
    deleteGroup: (id) => request('DELETE', 'api/v1/admin/live/groups/' + id),
    assignGroup: (id, stationIds, member) => request('PUT', 'api/v1/admin/live/groups/' + id + '/stations', { stationIds, member }),
    proposals: () => request('GET', 'api/v1/admin/live/proposals'),
    check: (id) => request('POST', 'api/v1/admin/live/stations/' + id + '/check'),
    decide: (stationIds, accept) => request('POST', 'api/v1/admin/live/proposals', { stationIds, accept }),
    // Swapping the provider
    swap: (from, to) => request('GET', 'api/v1/admin/live/swap' + query({ from: from || undefined, to: to || undefined })),
    applySwap: (from, to, pairs) => request('POST', 'api/v1/admin/live/swap', { from, to, pairs }),
    guideChannels: (q) => request('GET', 'api/v1/admin/live/guide-channels' + query({ q, limit: 40 })),
    stationGuides: () => request('GET', 'api/v1/admin/live/station-guides'),
    setGuide: (id, mode, guideId) => request('PUT', 'api/v1/admin/live/stations/' + id + '/guide', { mode, guideId }),
    setLogo: (id, body) => request('PUT', 'api/v1/admin/live/stations/' + id + '/logo', body),
    resetStation: (id) => request('POST', 'api/v1/admin/live/stations/' + id + '/reset'),
    resetAll: () => request('POST', 'api/v1/admin/live/reset'),
  },
  // Notifications
  // Vault: libraries behind a PIN
  vault: {
    state: () => request('GET', 'api/v1/vault'),
    unlock: (pin) => request('POST', 'api/v1/vault/unlock', { pin }),
    lock: () => request('POST', 'api/v1/vault/lock'),
    setPin: (pin) => request('PUT', 'api/v1/admin/vault', { pin: pin || null }),
  },
  // Requests for films and series
  requests: {
    list: (all = false) => request('GET', 'api/v1/requests' + query({ all: all ? 1 : undefined })),
    add: (r) => request('POST', 'api/v1/requests', r),
    withdraw: (id) => request('DELETE', 'api/v1/requests/' + id),
    answer: (id, status, answer) => request('PUT', 'api/v1/admin/requests/' + id, { status, answer: answer || null }),
  },
  notifications: {
    list: () => request('GET', 'api/v1/notifications'),
    read: (upTo) => request('POST', 'api/v1/notifications/read', { upTo }),
    remove: (id) => request('DELETE', 'api/v1/notifications/' + id),
    clear: () => request('DELETE', 'api/v1/notifications'),
    settings: () => request('GET', 'api/v1/notifications/settings'),
    set: (kind, enabled) => request('PUT', 'api/v1/notifications/settings', { kind, enabled }),
  },
  item: (id) => request('GET', 'api/v1/items/' + id),
  bookmarks: () => request('GET', 'api/v1/bookmarks'),
  itemBookmarks: (itemId) => request('GET', 'api/v1/items/' + itemId + '/bookmarks'),
  addBookmark: (itemId, bookmark) => request('POST', 'api/v1/items/' + itemId + '/bookmarks', bookmark),
  setBookmarkNote: (id, note) => request('PUT', 'api/v1/bookmarks/' + id, { note }),
  deleteBookmark: (id) => request('DELETE', 'api/v1/bookmarks/' + id),
  displayBoards: () => request('GET', 'api/v1/display-boards'),
  displayBoard: (id) => request('GET', 'api/v1/display-boards/' + id + '/play'),
  bookContents: (fileId) => request('GET', 'api/v1/files/' + fileId + '/book'),
  // Context menu actions: {item} | {station} | {station, start}
  actions: (target) => request('GET', 'api/v1/actions' + query({ ...target, extended: 1 })),
  removeContinue: (id) => request('DELETE', 'api/v1/items/' + id + '/progress'),
  // My list: favourite items and Live TV channels.
  collections: {
    list: () => request('GET', 'api/v1/collections'),
    create: (body) => request('POST', 'api/v1/collections', body),
    update: (id, body) => request('PUT', 'api/v1/collections/' + id, body),
    remove: (id) => request('DELETE', 'api/v1/collections/' + id),
    items: (id, params) => request('GET', 'api/v1/collections/' + id + '/items' + query(params)),
  },
  // Internet radio (big test 28. 12.): stations of the Radio library; a station plays in its original quality (direct),
  // a source the provider hands out as HLS through live.play
  radio: {
    stations: () => request('GET', 'api/v1/radio/stations'),
    play: (id, source) => request('POST', 'api/v1/radio/stations/' + id + '/play' + query({ source })),
    now: (id) => request('GET', 'api/v1/radio/stations/' + id + '/now'),
  },
  favorites: {
    list: (library) => request('GET', 'api/v1/favorites' + query({ library })),
    item: (id, on) => request(on ? 'PUT' : 'DELETE', 'api/v1/favorites/items/' + id),
    station: (id, on) => request(on ? 'PUT' : 'DELETE', 'api/v1/favorites/stations/' + id),
  },
  person: (id) => request('GET', 'api/v1/people/' + id),
  progress: (id, positionMs, durationMs, stats, state) => request('PUT', 'api/v1/items/' + id + '/progress', { positionMs, durationMs, stats, state }),
  startHls: (fileId, body) => request('POST', 'api/v1/files/' + fileId + '/hls', body),
  stopHls: (session) => request('DELETE', 'api/v1/hls/' + session),
  // Play on another device
  remoteTargets: () => request('GET', 'api/v1/remote/targets'),
  stats: (year) => request('GET', 'api/v1/stats' + (year ? `?year=${year}` : '')),
  remoteCommands: (name, wait, signal) => requestWith('GET', 'api/v1/remote/commands' + query({ name, wait }), undefined, signal),
  remoteLeave: () => request('DELETE', 'api/v1/remote/commands'),
  remoteState: (name, state) => request('PUT', 'api/v1/remote/state' + query({ name }), state),
  // Watch together
  togetherCreate: (itemId, positionMs) => request('POST', 'api/v1/together', { itemId, positionMs }),
  togetherJoin: (code) => request('POST', 'api/v1/together/' + encodeURIComponent(code) + '/join'),
  togetherWait: (code, since, wait, signal) => requestWith('GET', 'api/v1/together/' + encodeURIComponent(code) + query({ since, wait }), undefined, signal),
  togetherChange: (code, change) => request('POST', 'api/v1/together/' + encodeURIComponent(code) + '/state', change),
  togetherLeave: (code) => request('DELETE', 'api/v1/together/' + encodeURIComponent(code)),
  remoteCommand: (target, command) => request('POST', 'api/v1/remote/targets/' + encodeURIComponent(target) + '/commands', command),
  decide: (fileId, capabilities) => request('POST', 'api/v1/files/' + fileId + '/playback', capabilities),
  setPlayed: (id, played) => request('POST', 'api/v1/items/' + id + '/played', { played }),
  nextUp: (params) => request('GET', 'api/v1/next-up' + query(params ?? {})),
  continueWatching: (limit, library) => request('GET', 'api/v1/continue' + query({ limit, library })),
  folders: (libraryId, params) => request('GET', 'api/v1/libraries/' + libraryId + '/folders' + query(params)),
  timeline: (libraryId) => request('GET', 'api/v1/libraries/' + libraryId + '/timeline'),
  memories: (libraryId) => request('GET', 'api/v1/libraries/' + libraryId + '/memories'),
  memoryPhotos: (libraryId, from, to, params) => request('GET', 'api/v1/libraries/' + libraryId + '/memories/photos' + query({ from, to, ...params })),
  timelineMonth: (libraryId, month, params) => request('GET', 'api/v1/libraries/' + libraryId + '/timeline/' + encodeURIComponent(month) + query(params)),
  queue: (params) => request('GET', 'api/v1/queue' + query(params)),
  search: (params) => request('GET', 'api/v1/search' + query(params)),
  // Video on demand: platforms from add-ons; the server does the shuffling and merging with the library.
  vod: {
    providers: () => request('GET', 'api/v1/vod/providers'),
    action: (id, action, body) => request('POST', 'api/v1/vod/' + encodeURIComponent(id) + '/' + action, body),
    browse: (provider) => request('GET', 'api/v1/vod/browse' + query(provider ? { provider } : {})),
    search: (q) => request('GET', 'api/v1/vod/search' + query({ q })),
    sources: (item) => request('GET', 'api/v1/vod/sources' + query({ item })),
    categories: (id) => request('GET', 'api/v1/admin/vod/' + encodeURIComponent(id) + '/categories'),
    saveCategories: (id, enabled) => request('PUT', 'api/v1/admin/vod/' + encodeURIComponent(id) + '/categories', { enabled }),
  },
  reportPlayback: (report) => request('POST', 'api/v1/playback/reports', report),
  segments: (fileId) => request('GET', 'api/v1/files/' + fileId + '/segments'),
  setSegment: (fileId, kind, range) => request('PUT', 'api/v1/admin/files/' + fileId + '/segments/' + kind, range ?? {}),
  chapters: (fileId) => request('GET', 'api/v1/files/' + fileId + '/chapters'),
  // Song lyrics: local .lrc/.txt, tags or the LRCLIB add-on; 404 = no lyrics.
  lyrics: (fileId) => request('GET', 'api/v1/files/' + fileId + '/lyrics'),
  genres: (libraryId) => request('GET', 'api/v1/libraries/' + libraryId + '/genres'),
  // E-books: authors / series and the books of one of them
  bookGroups: (libraryId, group) => request('GET', 'api/v1/libraries/' + libraryId + '/books/' + group),
  books: (libraryId, params) => request('GET', 'api/v1/libraries/' + libraryId + '/books' + query(params)),
  recent: (limit) => request('GET', 'api/v1/recent' + query({ limit })),
  admin: {
    // Scheduled tasks
    tasks: () => request('GET', 'api/v1/admin/tasks'),
    setTask: (key, change) => request('PUT', 'api/v1/admin/tasks/' + encodeURIComponent(key), change),
    backup: () => request('GET', 'api/v1/admin/backup'),
    backupDownloadUrl: 'api/v1/admin/backup/download',
    setBackupSettings: (folder, keep) => request('PUT', 'api/v1/admin/backup/settings', { folder, keep }),
    uploadRestore: (file) => upload('api/v1/admin/backup/restore', file, 'application/zip'),
    cancelRestore: () => request('DELETE', 'api/v1/admin/backup/restore'),
    webhooks: () => request('GET', 'api/v1/admin/webhooks'),
    createDisplayBoard: (board) => request('POST', 'api/v1/admin/display-boards', board),
    updateDisplayBoard: (id, board) => request('PUT', 'api/v1/admin/display-boards/' + id, board),
    deleteDisplayBoard: (id) => request('DELETE', 'api/v1/admin/display-boards/' + id),
    createWebhook: (hook) => request('POST', 'api/v1/admin/webhooks', hook),
    updateWebhook: (id, hook) => request('PUT', 'api/v1/admin/webhooks/' + id, hook),
    deleteWebhook: (id) => request('DELETE', 'api/v1/admin/webhooks/' + id),
    rotateWebhookSecret: (id) => request('POST', 'api/v1/admin/webhooks/' + id + '/secret'),
    testWebhook: (id) => request('POST', 'api/v1/admin/webhooks/' + id + '/test'),
    maintenanceWindow: () => request('GET', 'api/v1/admin/maintenance-window'),
    setMaintenanceWindow: (window) => request('PUT', 'api/v1/admin/maintenance-window', window),
    runTask: (key) => request('POST', 'api/v1/admin/tasks/' + encodeURIComponent(key) + '/run'),
    overview: () => request('GET', 'api/v1/admin/overview'),
    recordings: () => request('GET', 'api/v1/admin/recordings'),
    setRecordings: (settings) => request('PUT', 'api/v1/admin/recordings', settings),
    events: (kind) => request('GET', 'api/v1/admin/events' + query({ kind })),
    setLanguage: (language) => request('PATCH', 'api/v1/admin/settings', { language }),
    setMetadataLocale: (metadataLanguage, metadataCountry) => request('PATCH', 'api/v1/admin/settings', { metadataLanguage, metadataCountry }),
    folders: (path, q) => request('GET', 'api/v1/admin/folders' + query({ path, q })),
    libraries: () => request('GET', 'api/v1/admin/libraries'),
    extensions: () => request('GET', 'api/v1/admin/extensions'),
    updateExtension: (id, changes) => request('PATCH', 'api/v1/admin/extensions/' + encodeURIComponent(id), changes),
    extensionServerOptions: (id, options) => request('PUT', 'api/v1/admin/extensions/' + encodeURIComponent(id) + '/server-options', { options }),
    clearExtensionEvents: (id) => request('DELETE', 'api/v1/admin/extensions/' + encodeURIComponent(id) + '/events'),
    extensionEvents: (id, limit) => request('GET', 'api/v1/admin/extensions/' + encodeURIComponent(id) + '/events' + query({ limit })),
    testExtension: (id) => request('POST', 'api/v1/admin/extensions/' + encodeURIComponent(id) + '/test'),
    mediaManager: (libraryId, params = {}) => request('GET', 'api/v1/admin/media-manager/libraries/' + libraryId + query(params)),
    identifySearch: (itemId, params) => request('GET', 'api/v1/admin/items/' + itemId + '/identify' + query(params)),
    identify: (itemId, provider, providerId) => request('POST', 'api/v1/admin/items/' + itemId + '/identify', { provider, providerId }),
    unidentify: (itemId) => request('DELETE', 'api/v1/admin/items/' + itemId + '/identify'),
    reloadItem: (itemId) => request('POST', 'api/v1/admin/items/' + itemId + '/reload'),
    subtitles: (fileId, languages) => request('GET', 'api/v1/admin/files/' + fileId + '/subtitles' + query({ languages })),
    downloadSubtitles: (fileId, body) => request('POST', 'api/v1/admin/files/' + fileId + '/subtitles', body),
    removeSubtitles: (id) => request('DELETE', 'api/v1/admin/subtitle-downloads/' + id),
    addonItems: (id) => request('GET', 'api/v1/admin/extensions/' + encodeURIComponent(id) + '/items'),
    addAddonItem: (id, body) => request('POST', 'api/v1/admin/extensions/' + encodeURIComponent(id) + '/items', body),
    updateAddonItem: (item, body) => request('PATCH', 'api/v1/admin/extension-items/' + item, body),
    removeAddonItem: (item) => request('DELETE', 'api/v1/admin/extension-items/' + item),
    runAddonItem: (item) => request('POST', 'api/v1/admin/extension-items/' + item + '/run'),
    seriesEpisodes: (seriesId) => request('GET', 'api/v1/admin/items/' + seriesId + '/episodes'),
    seasonEpisodes: (seriesId, season) => request('GET', 'api/v1/admin/items/' + seriesId + '/episodes/seasons/' + season),
    mapEpisode: (itemId, season, episode, episodeEnd) => request('PUT', 'api/v1/admin/items/' + itemId + '/episode', { season, episode, episodeEnd }),
    unmapEpisode: (itemId) => request('DELETE', 'api/v1/admin/items/' + itemId + '/episode'),
    itemMetadata: (itemId) => request('GET', 'api/v1/admin/items/' + itemId + '/metadata'),
    updateItemMetadata: (itemId, fields) => request('PUT', 'api/v1/admin/items/' + itemId + '/metadata', { fields }),
    revertItemMetadata: (itemId, field) => request('DELETE', 'api/v1/admin/items/' + itemId + '/metadata/' + encodeURIComponent(field)),
    itemMetadataHistory: (itemId) => request('GET', 'api/v1/admin/items/' + itemId + '/metadata/history'),
    restoreItemMetadata: (itemId, changeId) => request('POST', 'api/v1/admin/items/' + itemId + '/metadata/history/' + changeId + '/restore'),
    lockItemMetadata: (itemId, fields = []) => request('POST', 'api/v1/admin/items/' + itemId + '/metadata/lock', { fields }),
    unlockItemMetadata: (itemId, field) => request('DELETE', 'api/v1/admin/items/' + itemId + '/metadata/' + encodeURIComponent(field) + '/lock'),
    libraryCheck: (libraryId, refresh) => request('GET', 'api/v1/admin/media-manager/libraries/' + libraryId + '/check' + (refresh ? '?refresh=1' : '')),
    ignoreFinding: (libraryId, code, key, ignored) => request('PUT', 'api/v1/admin/media-manager/libraries/' + libraryId + '/ignore', { code, key, ignored }),
    createWritePlan: (libraryId, options) => request('POST', 'api/v1/admin/media-manager/libraries/' + libraryId + '/write-plans', options),
    writePlans: (library) => request('GET', 'api/v1/admin/media-manager/write-plans' + query({ library })),
    writePlan: (id) => request('GET', 'api/v1/admin/media-manager/write-plans/' + id),
    writePreview: (id, n) => request('GET', 'api/v1/admin/media-manager/write-plans/' + id + '/ops/' + n),
    applyWritePlan: (id) => request('POST', 'api/v1/admin/media-manager/write-plans/' + id + '/apply'),
    undoWritePlan: (id) => request('POST', 'api/v1/admin/media-manager/write-plans/' + id + '/undo'),
    discardWritePlan: (id) => request('DELETE', 'api/v1/admin/media-manager/write-plans/' + id),
    // Proposals from the Media check
    proposals: (state, library) => request('GET', 'api/v1/admin/media-manager/proposals' + query({ state, library: library ?? undefined })),
    checkProposals: () => request('POST', 'api/v1/admin/media-manager/proposals/check'),
    proposalAction: (action, body) => request('POST', 'api/v1/admin/media-manager/proposals/' + action, body),
    // Renaming by templates
    createRenamePlan: (libraryId) => request('POST', 'api/v1/admin/media-manager/libraries/' + libraryId + '/rename-plans'),
    renamePlans: () => request('GET', 'api/v1/admin/media-manager/rename-plans'),
    renamePlan: (id) => request('GET', 'api/v1/admin/media-manager/rename-plans/' + id),
    applyRenamePlan: (id, items) => request('POST', 'api/v1/admin/media-manager/rename-plans/' + id + '/apply', { items: items ?? null }),
    undoRenamePlan: (id, items) => request('POST', 'api/v1/admin/media-manager/rename-plans/' + id + '/undo', { items: items ?? null }),
    discardRenamePlan: (id) => request('DELETE', 'api/v1/admin/media-manager/rename-plans/' + id),
    extensionSources: () => request('GET', 'api/v1/admin/extension-sources'),
    addExtensionSource: (url) => request('POST', 'api/v1/admin/extension-sources', { url }),
    removeExtensionSource: (id) => request('DELETE', 'api/v1/admin/extension-sources/' + id),
    refreshExtensionSource: (id) => request('POST', 'api/v1/admin/extension-sources/' + id + '/refresh'),
    installExtension: (source, id, consent) => request('POST', 'api/v1/admin/extension-catalog/' + source + '/' + encodeURIComponent(id) + '/install', { consent }),
    uninstallExtension: (id, deleteData) =>
      request('DELETE', 'api/v1/admin/extensions/' + encodeURIComponent(id) + (deleteData ? '?data=delete' : '')),
    extensionCatalog: () => request('GET', 'api/v1/admin/extension-catalog'),
    // Add-on updates from the catalog
    extensionUpdates: () => request('GET', 'api/v1/admin/extension-updates'),
    setExtensionAutoUpdate: (autoUpdate) => request('PUT', 'api/v1/admin/extension-updates', { autoUpdate }),
    checkExtensionUpdates: () => request('POST', 'api/v1/admin/extension-updates/check'),
    addLibrary: (name, type, folders) => request('POST', 'api/v1/admin/libraries', { name, type, folders }),
    updateLibrary: (id, changes) => request('PATCH', 'api/v1/admin/libraries/' + id, changes),
    removeLibrary: (id) => request('DELETE', 'api/v1/admin/libraries/' + id),
    scanLibrary: (id) => request('POST', 'api/v1/admin/libraries/' + id + '/scan'),
    libraryHealth: (id) => request('GET', 'api/v1/admin/libraries/' + id + '/health'),
    users: () => request('GET', 'api/v1/admin/users'),
    addUser: (username, displayName, password, role) => request('POST', 'api/v1/admin/users', { username, displayName, password, role }),
    updateUser: (id, changes) => request('PATCH', 'api/v1/admin/users/' + id, changes),
    userLibraries: (id) => request('GET', 'api/v1/admin/users/' + id + '/libraries'),
    setUserLibraries: (id, access) => request('PUT', 'api/v1/admin/users/' + id + '/libraries', access),
    resetPassword: (id, password) => request('POST', 'api/v1/admin/users/' + id + '/password', { password }),
    removeUser: (id) => request('DELETE', 'api/v1/admin/users/' + id),
    sessions: () => request('GET', 'api/v1/admin/sessions'),
    revokeSession: (id) => request('DELETE', 'api/v1/admin/sessions/' + id),
    activity: () => request('GET', 'api/v1/admin/activity'),
    playing: () => request('GET', 'api/v1/admin/playing'),
    playbackHistory: (limit) => request('GET', 'api/v1/admin/playback-history' + query({ limit })),
    transcoding: () => request('GET', 'api/v1/admin/transcoding'),
  },
}
