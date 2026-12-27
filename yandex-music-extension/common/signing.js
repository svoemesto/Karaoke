/**
 * HMAC-SHA256 подпись `get-file-info` (идентична `YandexMusicSigner.kt`).
 *
 * message = ts + trackId + quality + codecs(без запятых) + transport
 * sign    = base64(HMAC-SHA256(desktopSignKey, message)) без завершающего "="
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */

export const DESKTOP_SIGN_KEY = 'kzqU4XhfCaY6B6JTHODeq5'
export const DESKTOP_CLIENT = 'YandexMusicDesktopAppWindows/5.95.0'
export const USER_AGENT = 'Yandex-Music-API'
export const LOSSLESS_CODECS = 'flac,flac-mp4,aac-mp4,he-aac-mp4,aac,he-aac,mp3'

export function buildMessage({ ts, trackId, quality, codecs, transport }) {
  return `${ts}${trackId}${quality}${String(codecs).replace(/,/g, '')}${transport}`
}

export async function sign({
  ts,
  trackId,
  quality = 'lossless',
  codecs = LOSSLESS_CODECS,
  transport = 'encraw',
  signKey = DESKTOP_SIGN_KEY,
}) {
  const message = buildMessage({ ts, trackId, quality, codecs, transport })
  const encoder = new TextEncoder()
  const key = await crypto.subtle.importKey(
    'raw',
    encoder.encode(signKey),
    { name: 'HMAC', hash: 'SHA-256' },
    false,
    ['sign'],
  )
  const signature = await crypto.subtle.sign('HMAC', key, encoder.encode(message))
  let binary = ''
  for (const b of new Uint8Array(signature)) binary += String.fromCharCode(b)
  return btoa(binary).replace(/=+$/, '')
}
