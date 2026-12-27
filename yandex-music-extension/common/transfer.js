/**
 * Временное хранилище бинарных данных между service worker и offscreen-документом.
 * `chrome.runtime.sendMessage` сериализует значения в JSON и не подходит для больших
 * ArrayBuffer/Uint8Array (в offscreen может прийти пустой массив). Оба контекста
 * имеют общий extension-origin IndexedDB; запись адресуется случайным `jobId` и
 * удаляется после завершения/ошибки.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */

const DB_NAME = 'ym-file-transfer'
const DB_VERSION = 1
const STORE_NAME = 'files'

function openDb() {
  return new Promise((resolve, reject) => {
    const request = indexedDB.open(DB_NAME, DB_VERSION)
    request.onupgradeneeded = () => {
      const db = request.result
      if (!db.objectStoreNames.contains(STORE_NAME)) {
        db.createObjectStore(STORE_NAME, { keyPath: 'id' })
      }
    }
    request.onsuccess = () => resolve(request.result)
    request.onerror = () => reject(request.error || new Error('indexedDB open failed'))
  })
}

function withStore(mode, action) {
  return openDb().then(
    (db) =>
      new Promise((resolve, reject) => {
        const tx = db.transaction(STORE_NAME, mode)
        const store = tx.objectStore(STORE_NAME)
        let result
        try {
          result = action(store)
        } catch (e) {
          db.close()
          reject(e)
          return
        }
        tx.oncomplete = () => {
          db.close()
          resolve(result && typeof result === 'object' && 'result' in result ? result.result : undefined)
        }
        tx.onerror = () => {
          db.close()
          reject(tx.error || new Error('indexedDB transaction failed'))
        }
        tx.onabort = () => {
          db.close()
          reject(tx.error || new Error('indexedDB transaction aborted'))
        }
      }),
  )
}

function toArrayBuffer(bytes) {
  if (bytes instanceof ArrayBuffer) return bytes
  const view = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes)
  return view.buffer.slice(view.byteOffset, view.byteOffset + view.byteLength)
}

export async function putTransfer(id, bytes, meta = {}) {
  const record = {
    id,
    bytes: toArrayBuffer(bytes),
    filename: meta.filename || '',
    mimeType: meta.mimeType || 'application/octet-stream',
    conflictAction: meta.conflictAction || 'uniquify',
  }
  await withStore('readwrite', (store) => store.put(record))
}

export async function getTransfer(id) {
  return withStore('readonly', (store) => store.get(id))
}

export async function deleteTransfer(id) {
  await withStore('readwrite', (store) => store.delete(id))
}

export async function takeTransfer(id) {
  const record = await getTransfer(id)
  await deleteTransfer(id)
  return record || null
}
