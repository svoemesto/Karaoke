/**
 * chrome.storage.local для расширения: токен/статус, множество успешно скачанных
 * `track.id`, последний отчёт. Только local (не синхронизируется между устройствами).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */

const KEY_TOKEN = 'ymToken'
const KEY_TOKEN_STATUS = 'ymTokenStatus'
const KEY_DOWNLOADED = 'ymDownloadedTrackIds'
const KEY_REPORT = 'ymLastReport'

function storageArea() {
  return chrome.storage.local
}

export async function getToken() {
  const data = await storageArea().get([KEY_TOKEN, KEY_TOKEN_STATUS])
  return {
    token: data[KEY_TOKEN] || null,
    status: data[KEY_TOKEN_STATUS] || 'none',
  }
}

export async function setToken(token) {
  await storageArea().set({ [KEY_TOKEN]: token, [KEY_TOKEN_STATUS]: 'ok' })
}

export async function clearToken() {
  await storageArea().remove([KEY_TOKEN])
  await storageArea().set({ [KEY_TOKEN_STATUS]: 'reauth' })
}

export async function setTokenStatus(status) {
  await storageArea().set({ [KEY_TOKEN_STATUS]: status })
}

export async function getDownloadedIds() {
  const data = await storageArea().get([KEY_DOWNLOADED])
  return new Set(Array.isArray(data[KEY_DOWNLOADED]) ? data[KEY_DOWNLOADED].map(Number) : [])
}

export async function markDownloaded(trackId) {
  const ids = await getDownloadedIds()
  ids.add(Number(trackId))
  await storageArea().set({ [KEY_DOWNLOADED]: Array.from(ids) })
}

export async function getLastReport() {
  const data = await storageArea().get([KEY_REPORT])
  return data[KEY_REPORT] || null
}

export async function setLastReport(report) {
  await storageArea().set({ [KEY_REPORT]: report })
}
