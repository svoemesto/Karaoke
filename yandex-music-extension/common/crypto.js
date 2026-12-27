/**
 * AES-128-CTR расшифровка `encraw` (нулевой IV) и проверка контейнера lossless.
 * Идентично `YandexMusicCrypto.kt`.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */

export function parseHexKey(keyHex) {
  const cleaned = String(keyHex || '').trim()
  if (!/^[0-9a-fA-F]{32}$/.test(cleaned)) {
    throw new Error('Некорректный ключ расшифровки')
  }
  const result = new Uint8Array(16)
  for (let i = 0; i < 16; i++) {
    result[i] = parseInt(cleaned.substring(i * 2, i * 2 + 2), 16)
  }
  return result
}

export async function decryptAes128Ctr(cipherBytes, keyHex) {
  const keyBytes = parseHexKey(keyHex)
  const key = await crypto.subtle.importKey('raw', keyBytes, { name: 'AES-CTR' }, false, [
    'decrypt',
  ])
  const plainBuffer = await crypto.subtle.decrypt(
    { name: 'AES-CTR', counter: new Uint8Array(16), length: 128 },
    key,
    cipherBytes,
  )
  return new Uint8Array(plainBuffer)
}

export function detectContainer(bytes) {
  if (!bytes || bytes.length < 4) return 'UNKNOWN'
  if (bytes[0] === 0x66 && bytes[1] === 0x4c && bytes[2] === 0x61 && bytes[3] === 0x43) {
    return 'FLAC'
  }
  if (
    bytes.length >= 8 &&
    bytes[4] === 0x66 &&
    bytes[5] === 0x74 &&
    bytes[6] === 0x79 &&
    bytes[7] === 0x70
  ) {
    return 'MP4'
  }
  if (bytes.length >= 3 && bytes[0] === 0x49 && bytes[1] === 0x44 && bytes[2] === 0x33) {
    return 'MP3'
  }
  if (bytes.length >= 2 && (bytes[0] & 0xff) === 0xff && (bytes[1] & 0xe0) === 0xe0) {
    return 'MP3'
  }
  return 'UNKNOWN'
}

export function isLosslessContainer(codec, bytes) {
  if (!bytes || bytes.length === 0) return false
  const c = String(codec || '').toLowerCase()
  if (c === 'flac') return detectContainer(bytes) === 'FLAC'
  if (c === 'flac-mp4') return detectContainer(bytes) === 'MP4'
  return false
}

export function isLosslessCodec(codec) {
  const c = String(codec || '').toLowerCase()
  return c === 'flac' || c === 'flac-mp4'
}
