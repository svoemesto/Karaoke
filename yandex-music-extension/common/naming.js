/**
 * Схема имён/путей Яндекс.Музыки (идентична `YandexMusicNaming.kt` в приложении).
 * Контракт — `specs/800-yandex-music-downloader/contracts/file-layout.md`.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */

const MAX_FILE_NAME_BYTES = 255

/**
 * Санитайзинг одного сегмента: карта замен как у SanitizePath, но `&` и `|` и пробелы
 * сохраняются (как в коллекции /sm-karaoke/done2).
 */
export function sanitizeSegment(raw) {
  if (!raw) return '_'
  let out = ''
  for (const c of String(raw)) {
    if (c === '!' || c === '?' || c === '\n' || c === '\r' || c === '\t' || c === '\u0000') {
      out += '_'
    } else if (c === '<' || c === '>' || c === ';' || c === '"' || c === '/' || c === '\\') {
      out += '_'
    } else if (c === '&' || c === '|') {
      out += c
    } else if (c === "'") {
      out += '`'
    } else if (c === '$') {
      out += 's'
    } else if (c === '*') {
      out += 'x'
    } else if (c === ':') {
      out += '-'
    } else if (c.charCodeAt(0) < 0x20) {
      out += '_'
    } else {
      out += c
    }
  }
  const result = out.trim().replace(/\.+$/, '')
  return result || '_'
}

export function sanitizeExtension(ext) {
  const cleaned = String(ext || '')
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9]/g, '')
  return cleaned || 'bin'
}

function utf8Length(str) {
  return new TextEncoder().encode(str).length
}

export function limitFileName(base, extension) {
  const ext = sanitizeExtension(extension)
  const suffix = '.' + ext
  const maxBaseBytes = MAX_FILE_NAME_BYTES - utf8Length(suffix)
  let result = base
  while (utf8Length(result) > maxBaseBytes && result.length > 0) {
    result = result.slice(0, -1)
  }
  result = result.trim().replace(/\.+$/, '')
  if (!result) result = '_'
  return result + suffix
}

export function albumFolderTitle(albumTitle, releaseType) {
  const base = String(albumTitle || '').trim()
  const suffix = ' (сингл)'
  if (String(releaseType || '').toLowerCase() === 'single' && !base.toLowerCase().endsWith(suffix)) {
    return base + suffix
  }
  return base
}

export function albumDir(author, year, albumTitle, releaseType = null) {
  return `${sanitizeSegment(author)}/${year} - ${sanitizeSegment(albumFolderTitle(albumTitle, releaseType))}`
}

export function relativePath(input, collisionTrackId = null) {
  const author = sanitizeSegment(input.author)
  const titleSegment =
    sanitizeSegment(input.trackTitle) +
    (input.version && String(input.version).trim() ? ` (${sanitizeSegment(input.version)})` : '')
  const suffix = collisionTrackId ? ` [track ${collisionTrackId}]` : ''
  const base = `${input.year} (${String(input.trackNumber).padStart(2, '0')}) [${author}] - ${titleSegment}${suffix}`
  const dir = albumDir(input.author, input.year, input.albumTitle, input.releaseType || null)
  return `${dir}/${limitFileName(base, input.extension)}`
}

export function coverRelativePath(author, year, albumTitle, releaseType = null) {
  return `${albumDir(author, year, albumTitle, releaseType)}/cover.jpg`
}

export function extensionForCodec(codec) {
  switch (String(codec || '').toLowerCase()) {
    case 'flac':
      return 'flac'
    case 'flac-mp4':
    case 'aac-mp4':
    case 'he-aac-mp4':
      return 'm4a'
    case 'mp3':
      return 'mp3'
    case 'aac':
    case 'he-aac':
      return 'aac'
    default:
      return 'bin'
  }
}
