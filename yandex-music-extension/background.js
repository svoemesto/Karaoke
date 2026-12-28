import {
  ERROR_KIND,
  YmError,
  coverUrl,
  downloadBytes,
  fetchAlbumWithTracks,
  fetchPlaylist,
  fetchTracksByIds,
  getFileInfo,
  normalizeAlbum,
} from './common/api.js'
import {
  decryptAes128Ctr,
  isLosslessContainer,
} from './common/crypto.js'
import { extensionForCodec, relativePath, coverRelativePath } from './common/naming.js'
import {
  clearToken,
  getDownloadedIds,
  getLastReport,
  getToken,
  markDownloaded,
  setLastReport,
  setToken,
  setTokenStatus,
} from './common/storage.js'
import { deleteTransfer, putTransfer } from './common/transfer.js'
import {
  isCompleteTrack,
  mergeFetchedFallbackNodes,
  nodeId,
  normalizeFallbackNode,
} from './common/fallback.js'

/**
 * Service worker MV3-расширения скачивания Яндекс.Музыки (спека 800, US4).
 *
 * OAuth implicit (однократно) → токен в chrome.storage.local; кнопки на страницах
 * шлют запросы на скачивание; пакетная оркестрация уважает `ymDownloadedTrackIds`,
 * одиночная кнопка обходит dedup (force/overwrite). Секреты не логируются.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */

const OAUTH_AUTHORIZE = 'https://oauth.yandex.ru/authorize'
const OAUTH_CLIENT_ID = '23cabbbdc6cd418abb4b39c32c41195d'
const OAUTH_REDIRECT_URI = 'https://music.yandex.ru/'

let oauthTabId = null

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms))
}

function broadcast(message) {
  chrome.tabs.query({ url: 'https://music.yandex.ru/*' }, (tabs) => {
    for (const tab of tabs || []) {
      if (tab.id != null) {
        chrome.tabs.sendMessage(tab.id, message).catch(() => {})
      }
    }
  })
}

async function notifyProgress(text) {
  broadcast({ type: 'ym:progress', text })
}

async function saveReport(report) {
  await setLastReport(report)
  broadcast({ type: 'ym:report', report })
}

// ------------------------------------------------------------------ OAuth

function startOAuth() {
  const url =
    `${OAUTH_AUTHORIZE}?response_type=token&client_id=${encodeURIComponent(OAUTH_CLIENT_ID)}` +
    `&redirect_uri=${encodeURIComponent(OAUTH_REDIRECT_URI)}`
  chrome.tabs.create({ url }, (tab) => {
    oauthTabId = tab.id
  })
}

async function handleOAuthRedirect(url, tabId = null) {
  if (!url || !url.includes('access_token=')) return false
  const match = /[#?&]access_token=([^&]+)/.exec(url)
  if (!match) return false
  const token = decodeURIComponent(match[1])
  if (!token) return false
  const auth = await getToken()
  const changed = auth.token !== token || auth.status !== 'ok'
  if (changed) await setToken(token)
  let closeTabId = null
  if (oauthTabId != null) {
    if (tabId == null || tabId === oauthTabId) {
      closeTabId = oauthTabId
      oauthTabId = null
    }
  }
  if (closeTabId != null) chrome.tabs.remove(closeTabId).catch(() => {})
  if (changed) broadcast({ type: 'ym:progress', text: 'Авторизация выполнена' })
  return true
}

chrome.tabs.onUpdated.addListener((tabId, changeInfo, tab) => {
  handleOAuthRedirect(changeInfo.url || (tab && tab.url), tabId).catch(() => {})
})

// ------------------------------------------------------------------ Offscreen

let offscreenCreating = null

async function ensureOffscreen() {
  if (!chrome.offscreen) throw new Error('chrome.offscreen недоступен')
  if (chrome.offscreen.hasDocument && (await chrome.offscreen.hasDocument())) return
  if (!offscreenCreating) {
    offscreenCreating = chrome.offscreen
      .createDocument({
        url: 'offscreen.html',
        reasons: ['BLOBS'],
        justification: 'Создание Blob URL для передачи файла в chrome.downloads',
      })
      .finally(() => {
        offscreenCreating = null
      })
  }
  await offscreenCreating
}

async function saveFile({ filename, mimeType, bytes, conflictAction = 'uniquify' }) {
  await ensureOffscreen()
  const jobId = globalThis.crypto.randomUUID()
  await putTransfer(jobId, bytes, { filename, mimeType, conflictAction })
  try {
    const response = await chrome.runtime.sendMessage({ type: 'ym:saveFile', jobId })
    return !!(response && response.ok)
  } finally {
    await deleteTransfer(jobId).catch(() => {})
  }
}

// ------------------------------------------------------------------ Resolve tracks

function normalizeItems(tracks) {
  return tracks.map((t) => ({
    ...t,
    author: (t.artists && t.artists[0] && t.artists[0].name) || t.author || 'Unknown',
    albumTitle: t.albumTitle || 'Unknown',
    albumYear: Number(t.albumYear) || 0,
    coverUri: t.coverUri || null,
  }))
}

function albumItems(album, tracks) {
  return normalizeItems(
    tracks
      .filter((t) => t.isMusic)
      .map((t) => ({
        ...t,
        albumId: album.id,
        albumTitle: album.title,
        albumYear: album.year,
        albumType: album.type || null,
        coverUri: album.coverUri,
        author:
          (t.artists && t.artists[0] && t.artists[0].name) ||
          (album.artists && album.artists[0] && album.artists[0].name) ||
          'Unknown',
      })),
  )
}

async function resolveFallbackTracks(request, primaryError) {
  const fallback = request.fallback && typeof request.fallback === 'object' ? request.fallback : {}
  const albumMeta =
    fallback.album && typeof fallback.album === 'object' ? normalizeAlbum(fallback.album) : null
  if (request.source === 'album' && albumMeta && albumMeta.metaType && albumMeta.metaType !== 'music') {
    throw new YmError(ERROR_KIND.NO_LOSSLESS, 'Альбом не является музыкальным')
  }
  const rawNodes = Array.isArray(fallback.tracks) ? fallback.tracks : []
  let normalized = rawNodes
    .map((node) => normalizeFallbackNode(node, albumMeta, request.albumId))
    .filter(Boolean)
  const ids = new Set()
  for (const node of normalized) {
    const id = nodeId(node)
    if (id) ids.add(id)
    else if (node.id) ids.add(Number(node.id))
  }
  if (Array.isArray(fallback.trackIds)) {
    for (const rawId of fallback.trackIds) {
      const id = Number(rawId)
      if (Number.isFinite(id) && id > 0) ids.add(id)
    }
  }
  const needsMetadata =
    normalized.length === 0 || normalized.some((node) => !isCompleteTrack(node))
  if (needsMetadata && ids.size) {
    try {
      const fetched = await fetchTracksByIds(Array.from(ids))
      normalized = mergeFetchedFallbackNodes(normalized, fetched, albumMeta, request.albumId)
    } catch (e) {
      // metadata API тоже недоступен — ниже проверим полноту уже имеющихся узлов
    }
  }
  if (!normalized.length) {
    throw primaryError || new YmError(ERROR_KIND.UNAVAILABLE, 'Нет данных для скачивания (API и SSR недоступны)')
  }
  const incomplete = normalized.filter((node) => !isCompleteTrack(node))
  if (incomplete.length) {
    const sample = incomplete
      .slice(0, 5)
      .map((node) => node.id)
      .join(', ')
    throw new YmError(
      ERROR_KIND.INVALID_RESPONSE,
      `Неполные метаданные треков (${incomplete.length}): SSR без названия/исполнителя/номера, POST /tracks не помог` +
        (sample ? ` [${sample}]` : ''),
    )
  }
  return normalizeItems(normalized.filter((t) => t.isMusic))
}

async function resolveRequest(request) {
  if (request.source === 'album') {
    let primaryError = null
    try {
      const { album, tracks } = await fetchAlbumWithTracks(request.albumId)
      if (album.metaType !== 'music') {
        throw new YmError(ERROR_KIND.NO_LOSSLESS, 'Альбом не является музыкальным')
      }
      return albumItems(album, tracks)
    } catch (e) {
      if (e instanceof YmError && e.kind === ERROR_KIND.NO_LOSSLESS) throw e
      primaryError = e
    }
    return resolveFallbackTracks(request, primaryError)
  }
  if (request.source === 'playlist') {
    let primaryError = null
    try {
      const { tracks } = await fetchPlaylist(request.uuid)
      return normalizeItems(tracks.filter((t) => t.isMusic))
    } catch (e) {
      primaryError = e
    }
    return resolveFallbackTracks(request, primaryError)
  }
  if (request.source === 'single') {
    const list = await fetchTracksByIds([request.trackId])
    return normalizeItems(list.filter((t) => t.isMusic))
  }
  if (request.source === 'tracks' || request.source === 'visibleTracks') {
    const ids = Array.isArray(request.ids) ? request.ids : []
    const list = await fetchTracksByIds(ids)
    return normalizeItems(list.filter((t) => t.isMusic))
  }
  throw new YmError(ERROR_KIND.INVALID_RESPONSE, 'Неизвестный источник треков')
}

// ------------------------------------------------------------------ Download orchestration

function buildNamingInput(item, codec) {
  return {
    author: item.author || 'Unknown',
    albumTitle: item.albumTitle || 'Unknown',
    year: Number(item.albumYear) || 0,
    trackNumber: Number(item.trackNumber) || 0,
    trackTitle: item.title || '',
    version: item.version || null,
    extension: extensionForCodec(codec),
    releaseType: item.albumType || null,
  }
}

async function downloadOne(token, item, force, downloadedIds) {
  if (item.available === false) {
    return { status: 'skipped', reason: 'трек недоступен' }
  }
  if (!force && downloadedIds.has(item.id)) {
    return { status: 'skipped', reason: 'уже скачан' }
  }
  let info = null
  let media = null
  let linkAttempt = 0
  let lastDownloadError = null
  while (!media) {
    if (!info) info = await getFileInfo(token, item.id)
    for (const url of info.urls || []) {
      try {
        media = await downloadBytes(url)
        break
      } catch (e) {
        if (
          e instanceof YmError &&
          (e.kind === ERROR_KIND.EXPIRED_LINK ||
            e.kind === ERROR_KIND.RETRYABLE ||
            e.kind === ERROR_KIND.UNAVAILABLE)
        ) {
          lastDownloadError = e
          continue
        }
        throw e
      }
    }
    if (!media) {
      if (linkAttempt < 1) {
        linkAttempt++
        info = null
        continue
      }
      throw (
        lastDownloadError ||
        new YmError(ERROR_KIND.RETRYABLE, 'Не удалось скачать файл ни с одного зеркала')
      )
    }
  }
  let plain = media
  if (info.transport === 'encraw' && info.key) {
    plain = await decryptAes128Ctr(media, info.key)
  }
  if (!isLosslessContainer(info.codec, plain)) {
    throw new YmError(ERROR_KIND.NO_LOSSLESS, 'Файл не соответствует lossless-кодеку')
  }
  const naming = buildNamingInput(item, info.codec)
  const filename = 'YandexMusic/' + relativePath(naming)
  const ok = await saveFile({
    filename,
    mimeType: info.codec === 'flac' ? 'audio/flac' : 'audio/mp4',
    bytes: plain,
    conflictAction: force ? 'overwrite' : 'uniquify',
  })
  if (!ok) {
    throw new YmError(ERROR_KIND.RETRYABLE, 'Не удалось сохранить файл')
  }
  return { status: 'downloaded', info, naming }
}

async function saveCover(item, savedAlbumKeys, report) {
  const url = coverUrl(item.coverUri)
  if (!url) return
  const key = `${item.author}|${item.albumYear}|${item.albumTitle}|${item.albumType || ''}`
  if (savedAlbumKeys.has(key)) return
  savedAlbumKeys.add(key)
  try {
    const bytes = await downloadBytes(url)
    const filename =
      'YandexMusic/' + coverRelativePath(item.author, item.albumYear, item.albumTitle, item.albumType || null)
    const ok = await saveFile({ filename, mimeType: 'image/jpeg', bytes, conflictAction: 'overwrite' })
    if (!ok) throw new Error('не удалось сохранить обложку')
  } catch (e) {
    // Ошибка обложки — предупреждение в отчёте, аудио не отменяется.
    report.warnings.push({
      scope: 'cover',
      album: `${item.author} — ${item.albumTitle}`,
      reason: (e && e.message) || String(e),
    })
  }
}

async function runDownload(request) {
  const report = {
    startedAt: new Date().toISOString(),
    mode: request.mode || 'batch',
    total: 0,
    downloaded: 0,
    skipped: 0,
    failed: 0,
    stoppedByAuth: false,
    items: [],
    warnings: [],
  }
  const force = request.force === true || request.mode === 'single'
  try {
    const auth = await getToken()
    if (!auth.token || auth.status !== 'ok') {
      report.stoppedByAuth = true
      report.failed = 1
      report.items.push({ trackId: null, status: 'error', reason: 'требуется авторизация' })
      await setTokenStatus('reauth')
      await saveReport(report)
      return
    }
    let items
    try {
      items = await resolveRequest(request)
    } catch (e) {
      report.failed = 1
      report.items.push({ trackId: null, status: 'error', reason: e.message || String(e) })
      await saveReport(report)
      return
    }
    report.total = items.length
    const downloadedIds = await getDownloadedIds()
    const savedAlbumKeys = new Set()
    for (const item of items) {
      await notifyProgress(`Скачивание: ${item.author} — ${item.title}`)
      try {
        const outcome = await downloadOne(auth.token, item, force, downloadedIds)
        if (outcome.status === 'downloaded') {
          report.downloaded++
          downloadedIds.add(item.id)
          await markDownloaded(item.id)
          await saveCover(item, savedAlbumKeys, report)
          report.items.push({ trackId: item.id, title: item.title, status: 'downloaded' })
        } else {
          report.skipped++
          report.items.push({
            trackId: item.id,
            title: item.title,
            status: 'skipped',
            reason: outcome.reason,
          })
        }
      } catch (e) {
        if (e instanceof YmError && e.kind === ERROR_KIND.AUTH_REQUIRED) {
          await setTokenStatus('reauth')
          report.stoppedByAuth = true
          report.failed++
          report.items.push({
            trackId: item.id,
            title: item.title,
            status: 'error',
            reason: 'требуется переавторизация (401)',
          })
          break
        }
        if (
          e instanceof YmError &&
          (e.kind === ERROR_KIND.NO_LOSSLESS || e.kind === ERROR_KIND.UNAVAILABLE)
        ) {
          report.skipped++
          report.items.push({
            trackId: item.id,
            title: item.title,
            status: 'skipped',
            reason: e.message || e.kind,
          })
        } else {
          report.failed++
          report.items.push({
            trackId: item.id,
            title: item.title,
            status: 'error',
            reason: (e && e.message) || String(e),
          })
        }
      }
    }
  } catch (e) {
    report.failed++
    report.items.push({ trackId: null, status: 'error', reason: (e && e.message) || String(e) })
  }
  await saveReport(report)
  await notifyProgress(
    `Готово: скачано ${report.downloaded}, пропущено ${report.skipped}, ошибок ${report.failed}`,
  )
}

// ------------------------------------------------------------------ Message router

chrome.runtime.onMessage.addListener((message, sender, sendResponse) => {
  if (!message || typeof message.type !== 'string') return false
  if (message.type === 'ym:getStatus') {
    Promise.all([getToken(), getLastReport()])
      .then(([auth, report]) => {
        sendResponse({
          ok: true,
          tokenStatus: auth.status,
          hasToken: !!auth.token,
          report,
        })
      })
      .catch((e) => sendResponse({ ok: false, error: e.message || String(e) }))
    return true
  }
  if (message.type === 'ym:startOAuth') {
    startOAuth()
    sendResponse({ ok: true })
    return false
  }
  if (message.type === 'ym:oauthToken') {
    const tabId = sender && sender.tab && sender.tab.id != null ? sender.tab.id : null
    handleOAuthRedirect(message.url, tabId)
      .then((handled) => sendResponse({ ok: !!handled }))
      .catch((e) => sendResponse({ ok: false, error: (e && e.message) || String(e) }))
    return true
  }
  if (message.type === 'ym:logout') {
    clearToken().then(() => sendResponse({ ok: true }))
    return true
  }
  if (message.type === 'ym:startDownload') {
    runDownload(message.request || {})
    sendResponse({ ok: true, accepted: true })
    return false
  }
  return false
})
