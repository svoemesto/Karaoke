/**
 * Offscreen-документ расширения: создаёт Blob URL для расшифрованного/проверенного файла
 * и отдаёт его в `chrome.downloads.download` (MV3 service worker не имеет Blob URL).
 * Ждёт завершения загрузки (complete/interrupted) и отвечает в background.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */

import { deleteTransfer, takeTransfer } from './common/transfer.js'

function waitDownloadFinished(downloadId) {
  return new Promise((resolve) => {
    let settled = false
    const finish = (ok) => {
      if (settled) return
      settled = true
      chrome.downloads.onChanged.removeListener(onChanged)
      resolve(ok)
    }
    const onChanged = (delta) => {
      if (delta.id !== downloadId) return
      if (delta.state && delta.state.current === 'complete') finish(true)
      else if (delta.state && delta.state.current === 'interrupted') finish(false)
    }
    chrome.downloads.onChanged.addListener(onChanged)
    chrome.downloads.search({ id: downloadId }, (items) => {
      const item = items && items[0]
      if (item && item.state === 'complete') finish(true)
      else if (item && item.state === 'interrupted') finish(false)
    })
  })
}

async function saveFile(message) {
  const record = await takeTransfer(message.jobId)
  if (!record) {
    return { ok: false, error: 'Файл для сохранения не найден' }
  }
  const blob = new Blob([record.bytes], { type: record.mimeType || 'application/octet-stream' })
  const url = URL.createObjectURL(blob)
  try {
    const downloadId = await chrome.downloads.download({
      url,
      filename: record.filename,
      saveAs: false,
      conflictAction: record.conflictAction || 'uniquify',
    })
    const ok = await waitDownloadFinished(downloadId)
    return { ok, downloadId }
  } finally {
    URL.revokeObjectURL(url)
    await deleteTransfer(message.jobId).catch(() => {})
  }
}

chrome.runtime.onMessage.addListener((message, sender, sendResponse) => {
  if (!message || message.type !== 'ym:saveFile') return false
  saveFile(message)
    .then((result) => sendResponse(result))
    .catch((e) => sendResponse({ ok: false, error: (e && e.message) || String(e) }))
  return true
})
