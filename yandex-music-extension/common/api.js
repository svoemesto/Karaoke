import { sign, DESKTOP_CLIENT, USER_AGENT, LOSSLESS_CODECS } from './signing.js'

/**
 * HTTP-клиент Яндекс.Музыки для расширения (metadata anonymous + download OAuth).
 * Контракт — `specs/800-yandex-music-downloader/contracts/yandex-music-api.md`.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */

export const METADATA_BASE = 'https://api.music.yandex.ru'
export const DOWNLOAD_BASE = 'https://api.music.yandex.net'

export const ERROR_KIND = {
  AUTH_REQUIRED: 'AUTH_REQUIRED',
  RETRYABLE: 'RETRYABLE',
  NOT_FOUND: 'NOT_FOUND',
  NO_LOSSLESS: 'NO_LOSSLESS',
  UNAVAILABLE: 'UNAVAILABLE',
  EXPIRED_LINK: 'EXPIRED_LINK',
  INVALID_RESPONSE: 'INVALID_RESPONSE',
}

export class YmError extends Error {
  constructor(kind, message) {
    super(message)
    this.name = 'YmError'
    this.kind = kind
  }
}

const MAX_ATTEMPTS = 4
const BACKOFF_BASE_MS = 2000

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms))
}

async function fetchWithRetry(url, options = {}, attempts = MAX_ATTEMPTS) {
  let lastError = null
  for (let attempt = 1; attempt <= attempts; attempt++) {
    try {
      const response = await fetch(url, options)
      const code = response.status
      if (code === 401 || code === 403 || code === 404 || code === 410) return response
      if (code === 429 || code >= 500) {
        if (attempt < attempts) {
          const retryAfter = Number(response.headers.get('Retry-After'))
          const delay = retryAfter > 0 ? retryAfter * 1000 : BACKOFF_BASE_MS << (attempt - 1)
          await sleep(delay)
          continue
        }
        return response
      }
      return response
    } catch (e) {
      lastError = e
      if (attempt < attempts) await sleep(BACKOFF_BASE_MS << (attempt - 1))
    }
  }
  throw new YmError(ERROR_KIND.RETRYABLE, `Сеть/таймаут: ${lastError ? lastError.message : ''}`)
}

function normalizeArtist(a) {
  return { id: a && a.id != null ? Number(a.id) || null : null, name: (a && a.name) || '' }
}

export function normalizeTrack(node) {
  if (!node) return null
  const idRaw = node.id != null ? node.id : node.trackId
  const id = Number(idRaw)
  if (!Number.isFinite(id) || id <= 0) return null
  const artists = Array.isArray(node.artists) ? node.artists.map(normalizeArtist) : []
  const albums = Array.isArray(node.albums) ? node.albums : []
  const firstAlbum = albums[0] || null
  const albumTitle = (firstAlbum && firstAlbum.title) || node.albumTitle || ''
  const albumYear = Number((firstAlbum && firstAlbum.year) || node.albumYear || 0) || 0
  const coverUri =
    (firstAlbum && firstAlbum.coverUri) || node.coverUri || node.albumCoverUri || null
  const albumId = firstAlbum && firstAlbum.id != null ? Number(firstAlbum.id) : null
  const pos = (node.trackPosition && node.trackPosition.index) ||
    (firstAlbum && firstAlbum.trackPosition && firstAlbum.trackPosition.index) ||
    node.trackNumber || 0
  return {
    id,
    title: node.title || '',
    type: node.type || 'music',
    artists,
    albumId,
    albumTitle,
    albumYear,
    albumType: (firstAlbum && firstAlbum.type) || null,
    coverUri,
    trackNumber: Number(pos) || 0,
    version: typeof node.version === 'string' && node.version ? node.version : null,
    durationMs: Number(node.durationMs || 0),
    available: typeof node.available === 'boolean' ? node.available : null,
    isMusic: (node.type || 'music') === 'music',
  }
}

export function normalizeAlbum(node) {
  return {
    id: Number(node.id) || 0,
    title: node.title || '',
    metaType: node.metaType || '',
    year: Number(node.year) || 0,
    releaseDate: node.releaseDate || null,
    coverUri: node.coverUri || null,
    trackCount: Number(node.trackCount) || 0,
    type: node.type || null,
    version: typeof node.version === 'string' && node.version ? node.version : null,
    artists: Array.isArray(node.artists) ? node.artists.map(normalizeArtist) : [],
  }
}

async function getJson(url) {
  const response = await fetchWithRetry(url, { headers: { 'User-Agent': USER_AGENT } })
  if (response.status === 401) throw new YmError(ERROR_KIND.AUTH_REQUIRED, 'Metadata API: 401')
  if (response.status === 404) throw new YmError(ERROR_KIND.NOT_FOUND, 'Альбом/трек не найден')
  if (!response.ok) {
    throw new YmError(ERROR_KIND.RETRYABLE, `Metadata API: HTTP ${response.status}`)
  }
  try {
    return await response.json()
  } catch (e) {
    throw new YmError(ERROR_KIND.INVALID_RESPONSE, 'Некорректный JSON от Metadata API')
  }
}

export async function fetchDirectAlbums(ymId) {
  const result = []
  let page = 0
  let totalPages = 1
  while (page < totalPages && page < 20) {
    const data = await getJson(
      `${METADATA_BASE}/artists/${encodeURIComponent(ymId)}/direct-albums?sort-by=year&page=${page}&page-size=100`,
    )
    const root = data.result || {}
    const albums = root.albums || []
    for (const a of albums) result.push(normalizeAlbum(a))
    const perPage = Number((root.pager && root.pager.perPage) || 100) || 100
    const total = Number((root.pager && root.pager.total) || 0) || 0
    totalPages = perPage > 0 ? Math.ceil(total / perPage) : 1
    page++
  }
  return result
}

export async function fetchAlbumWithTracks(albumId) {
  const data = await getJson(`${METADATA_BASE}/albums/${Number(albumId)}/with-tracks`)
  const root = data.result || {}
  if (!root || root.id == null) {
    throw new YmError(ERROR_KIND.NOT_FOUND, `Альбом ${albumId} не найден`)
  }
  const album = normalizeAlbum(root)
  const tracks = []
  const volumes = Array.isArray(root.volumes) ? root.volumes : []
  volumes.forEach((volume) => {
    if (!Array.isArray(volume)) return
    volume.forEach((t) => {
      const rich = {
        ...t,
        albumTitle: album.title,
        albumYear: album.year,
        coverUri: album.coverUri,
      }
      const norm = normalizeTrack(rich)
      if (norm) {
        norm.albumId = album.id
        norm.albumTitle = album.title
        norm.albumYear = album.year
        norm.albumType = album.type || null
        norm.coverUri = album.coverUri
        tracks.push(norm)
      }
    })
  })
  return { album, tracks }
}

export async function fetchPlaylist(uuid) {
  const data = await getJson(`${METADATA_BASE}/playlist/${encodeURIComponent(uuid)}`)
  const root = data.result || {}
  const rawTracks = Array.isArray(root.tracks) ? root.tracks : []
  const tracks = []
  for (const item of rawTracks) {
    const node = item && item.track ? item.track : item
    const norm = normalizeTrack(node)
    if (norm) tracks.push(norm)
  }
  return { playlist: { title: root.title || '', uuid }, tracks }
}

export async function fetchTracksByIds(ids) {
  const body = new URLSearchParams()
  for (const id of ids) body.append('trackIds', String(id))
  const response = await fetchWithRetry(`${METADATA_BASE}/tracks`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/x-www-form-urlencoded',
      'User-Agent': USER_AGENT,
    },
    body: body.toString(),
  })
  if (response.status === 401) throw new YmError(ERROR_KIND.AUTH_REQUIRED, 'Metadata API: 401')
  if (!response.ok) throw new YmError(ERROR_KIND.RETRYABLE, `Metadata API: HTTP ${response.status}`)
  const data = await response.json()
  const list = Array.isArray(data.result) ? data.result : []
  return list.map(normalizeTrack).filter(Boolean)
}

export async function fetchTrackFullInfo(trackId) {
  const data = await getJson(`${METADATA_BASE}/tracks/${Number(trackId)}/full-info`)
  const result = data.result || data
  const tracks = Array.isArray(result) ? result : [result]
  const norm = normalizeTrack(tracks[0])
  return norm
}

export async function getFileInfo(token, trackId) {
  const ts = Math.floor(Date.now() / 1000)
  const quality = 'lossless'
  const codecs = LOSSLESS_CODECS
  const transport = 'encraw'
  const signature = await sign({ ts, trackId, quality, codecs, transport })
  const url =
    `${DOWNLOAD_BASE}/get-file-info?ts=${ts}&trackId=${trackId}&quality=${quality}` +
    `&codecs=${encodeURIComponent(codecs)}&transports=${transport}&sign=${encodeURIComponent(signature)}`
  const response = await fetchWithRetry(url, {
    headers: {
      Authorization: `OAuth ${token}`,
      'X-Yandex-Music-Client': DESKTOP_CLIENT,
      'User-Agent': USER_AGENT,
    },
  })
  if (response.status === 401) throw new YmError(ERROR_KIND.AUTH_REQUIRED, 'Требуется переавторизация')
  if (response.status === 404) throw new YmError(ERROR_KIND.UNAVAILABLE, 'Трек недоступен')
  if (!response.ok) throw new YmError(ERROR_KIND.RETRYABLE, `get-file-info: HTTP ${response.status}`)
  let data
  try {
    data = await response.json()
  } catch (e) {
    throw new YmError(ERROR_KIND.INVALID_RESPONSE, 'Некорректный JSON get-file-info')
  }
  const info = data && data.result && data.result.downloadInfo
  if (!info) throw new YmError(ERROR_KIND.UNAVAILABLE, 'Нет downloadInfo')
  const qualityOut = info.quality || ''
  const codec = info.codec || ''
  if (qualityOut !== 'lossless' || (codec !== 'flac' && codec !== 'flac-mp4')) {
    throw new YmError(
      ERROR_KIND.NO_LOSSLESS,
      `Нет lossless (quality=${qualityOut}, codec=${codec})`,
    )
  }
  let urls = Array.isArray(info.urls) ? info.urls.filter(Boolean) : []
  if (!urls.length && info.url) urls = [info.url]
  if (!urls.length) throw new YmError(ERROR_KIND.UNAVAILABLE, 'Сервер не вернул ссылку')
  return {
    trackId: Number(info.trackId) || Number(trackId),
    quality: qualityOut,
    codec,
    bitrate: Number(info.bitrate) || 0,
    transport: info.transport || transport,
    key: info.key || null,
    urls,
  }
}

export async function downloadBytes(url) {
  const response = await fetchWithRetry(url, { headers: { 'User-Agent': USER_AGENT } })
  if (response.status === 403 || response.status === 404 || response.status === 410) {
    throw new YmError(ERROR_KIND.EXPIRED_LINK, `Ссылка истекла (HTTP ${response.status})`)
  }
  if (!response.ok) throw new YmError(ERROR_KIND.RETRYABLE, `Скачивание: HTTP ${response.status}`)
  const buffer = await response.arrayBuffer()
  if (!buffer || buffer.byteLength === 0) throw new YmError(ERROR_KIND.UNAVAILABLE, 'Пустой файл')
  return new Uint8Array(buffer)
}

export function coverUrl(coverUri, size = '1000x1000') {
  if (!coverUri) return null
  const withSize = coverUri.replace('%%', size)
  if (withSize.startsWith('//')) return 'https:' + withSize
  if (withSize.startsWith('http://') || withSize.startsWith('https://')) return withSize
  return 'https://' + withSize
}
