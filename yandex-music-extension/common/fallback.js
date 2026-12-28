import { normalizeTrack } from './api.js'

/**
 * Чистые помощники SSR-fallback расширения. SSR-состояние Яндекс.Музыки
 * (`preloadedAlbum.volumes`, `preloadedPlaylistByUuid.tracks`) по research-472 может
 * содержать только `{id}` — такие узлы нельзя считать полными метаданными: их нужно
 * добирать через `POST /tracks`, а при неудаче не сохранять файлы с пустыми именами.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */

export function nodeId(node) {
  if (!node || typeof node !== 'object') return null
  const id = Number(node.id != null ? node.id : node.trackId)
  return Number.isFinite(id) && id > 0 ? id : null
}

/** Полные ли метаданные для схемы имён: id, название, исполнитель, номер, альбом. */
export function isCompleteTrack(track) {
  if (!track || typeof track !== 'object') return false
  const title = typeof track.title === 'string' ? track.title.trim() : ''
  const artists = Array.isArray(track.artists) ? track.artists : []
  const hasArtist = artists.some((a) => a && typeof a.name === 'string' && a.name.trim())
  const trackNumber = Number(track.trackNumber) || 0
  const albumTitle = typeof track.albumTitle === 'string' ? track.albumTitle.trim() : ''
  return Boolean(title && hasArtist && trackNumber > 0 && albumTitle)
}

function applyAlbumMeta(track, albumMeta, requestAlbumId) {
  if (!albumMeta) {
    if (requestAlbumId && !track.albumId) track.albumId = requestAlbumId
    return track
  }
  track.albumId = albumMeta.id || track.albumId || requestAlbumId || null
  track.albumTitle = albumMeta.title || track.albumTitle
  track.albumYear = albumMeta.year || track.albumYear
  track.albumType = albumMeta.type || track.albumType || null
  track.coverUri = albumMeta.coverUri || track.coverUri
  track.author =
    (track.artists && track.artists[0] && track.artists[0].name) ||
    (albumMeta.artists && albumMeta.artists[0] && albumMeta.artists[0].name) ||
    'Unknown'
  return track
}

export function normalizeFallbackNode(node, albumMeta, requestAlbumId) {
  if (!node || typeof node !== 'object') return null
  const rich = { ...node }
  if (albumMeta) {
    if (!rich.albumTitle) rich.albumTitle = albumMeta.title
    if (!rich.albumYear) rich.albumYear = albumMeta.year
    if (!rich.coverUri) rich.coverUri = albumMeta.coverUri
  }
  const norm = normalizeTrack(rich)
  if (!norm) return null
  return applyAlbumMeta(norm, albumMeta, requestAlbumId)
}

/** Заменить неполные SSR-узлы полными метаданными, добранными через `POST /tracks`. */
export function mergeFetchedFallbackNodes(normalized, fetched, albumMeta, requestAlbumId) {
  const byId = new Map()
  for (const node of normalized) {
    const id = nodeId(node)
    if (id) byId.set(id, node)
  }
  for (const node of fetched) {
    const full = normalizeFallbackNode(node, albumMeta, requestAlbumId)
    if (full && full.id) byId.set(Number(full.id), full)
  }
  return Array.from(byId.values())
}
