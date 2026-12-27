/**
 * Content script расширения: кнопки «Скачать»/«Скачать всё» на страницах
 * music.yandex.ru, определение типа страницы, сбор id видимых треков на странице
 * артиста, идемпотентная инъекция при SPA-навигации, показ прогресса/отчёта.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
;(function () {
  if (window.__karaokeYmContentLoaded) return
  window.__karaokeYmContentLoaded = true

  let currentHref = ''
  let toolbar = null
  let statusEl = null
  let mainButton = null
  let oauthReportedHref = ''
  let scanTimer = null

  function pageInfo() {
    const href = location.href
    let m = /\/album\/(\d+)\/track\/(\d+)/.exec(href)
    if (m) return { type: 'track', albumId: Number(m[1]), trackId: Number(m[2]) }
    m = /\/album\/(\d+)/.exec(href)
    if (m) return { type: 'album', albumId: Number(m[1]) }
    m = /\/playlists\/([^/?#]+)/.exec(href)
    if (m) return { type: 'playlist', uuid: m[1] }
    m = /\/playlist\/([^/?#]+)/.exec(href)
    if (m) return { type: 'playlist', uuid: m[1] }
    m = /\/artist\/(\d+)/.exec(href)
    if (m) return { type: 'artist', artistId: Number(m[1]) }
    return { type: 'unknown' }
  }

  function visibleTrackIds() {
    const ids = []
    const seen = new Set()
    const links = document.querySelectorAll('a[href*="/track/"]')
    for (const a of links) {
      const m = /\/track\/(\d+)/.exec(a.getAttribute('href') || '')
      if (!m) continue
      const rect = a.getBoundingClientRect()
      const style = window.getComputedStyle(a)
      if (rect.width === 0 && rect.height === 0) continue
      if (style.display === 'none' || style.visibility === 'hidden') continue
      const id = Number(m[1])
      if (id > 0 && !seen.has(id)) {
        seen.add(id)
        ids.push(id)
      }
    }
    return ids
  }

  function allTrackIds() {
    const ids = []
    const seen = new Set()
    const links = document.querySelectorAll('a[href*="/track/"]')
    for (const a of links) {
      const m = /\/track\/(\d+)/.exec(a.getAttribute('href') || '')
      if (!m) continue
      const id = Number(m[1])
      if (id > 0 && !seen.has(id)) {
        seen.add(id)
        ids.push(id)
      }
    }
    return ids
  }

  /** id треков именно этого альбома из DOM (без рекомендаций/других альбомов страницы). */
  function albumTrackIds(albumId) {
    const ids = []
    const seen = new Set()
    const pattern = new RegExp(`/album/${albumId}/track/(\\d+)`)
    const links = document.querySelectorAll('a[href*="/track/"]')
    for (const a of links) {
      const m = pattern.exec(a.getAttribute('href') || '')
      if (!m) continue
      const id = Number(m[1])
      if (id > 0 && !seen.has(id)) {
        seen.add(id)
        ids.push(id)
      }
    }
    return ids
  }

  /** Best-effort разбор встроенного SSR/RSC JSON из script-тегов страницы. */
  function parseBalanced(text, start) {
    let depth = 0
    let inString = false
    let escaped = false
    for (let i = start; i < text.length; i++) {
      const c = text[i]
      if (inString) {
        if (escaped) escaped = false
        else if (c === '\\') escaped = true
        else if (c === '"') inString = false
        continue
      }
      if (c === '"') {
        inString = true
        continue
      }
      if (c === '{' || c === '[') depth++
      else if (c === '}' || c === ']') {
        depth--
        if (depth === 0) return text.slice(start, i + 1)
      }
    }
    return null
  }

  function parseJsonFromScript(text) {
    const trimmed = String(text || '').trim()
    if (!trimmed) return null
    const start = trimmed.search(/[\[{]/)
    if (start < 0) return null
    const json = parseBalanced(trimmed, start)
    if (!json) return null
    try {
      return JSON.parse(json)
    } catch (e) {
      return null
    }
  }

  function findKeyDeep(obj, key, depth) {
    if (!obj || typeof obj !== 'object' || depth > 6) return null
    if (Object.prototype.hasOwnProperty.call(obj, key) && obj[key] != null) return obj[key]
    const values = Array.isArray(obj) ? obj : Object.values(obj)
    for (const value of values) {
      if (value && typeof value === 'object') {
        const found = findKeyDeep(value, key, depth + 1)
        if (found) return found
      }
    }
    return null
  }

  function extractSsrState() {
    const scripts = document.querySelectorAll('script:not([src])')
    for (const script of scripts) {
      const text = script.textContent || ''
      if (
        !text.includes('preloadedAlbum') &&
        !text.includes('preloadedPlaylistByUuid') &&
        !text.includes('preloadedTrack')
      ) {
        continue
      }
      const state = parseJsonFromScript(text)
      if (!state) continue
      const album = findKeyDeep(state, 'preloadedAlbum', 0)
      const playlist = findKeyDeep(state, 'preloadedPlaylistByUuid', 0)
      const track = findKeyDeep(state, 'preloadedTrack', 0)
      if (album || playlist || track) return { album, playlist, track }
    }
    return null
  }

  function minimalTrack(t, albumFallback) {
    if (!t || typeof t !== 'object') return null
    const id = Number(t.id != null ? t.id : t.trackId)
    if (!Number.isFinite(id) || id <= 0) return null
    const albums = Array.isArray(t.albums) ? t.albums : []
    const a0 = albums[0] || {}
    const artists = Array.isArray(t.artists)
      ? t.artists.map((a) => ({
          id: a && a.id != null ? Number(a.id) : null,
          name: (a && a.name) || '',
        }))
      : []
    const pos =
      (t.trackPosition && t.trackPosition.index) ||
      (a0.trackPosition && a0.trackPosition.index) ||
      t.trackNumber ||
      0
    return {
      id,
      title: t.title || '',
      type: t.type || 'music',
      artists,
      albumTitle: t.albumTitle || a0.title || (albumFallback && albumFallback.title) || '',
      albumYear: Number(t.albumYear || a0.year || (albumFallback && albumFallback.year) || 0),
      coverUri: t.coverUri || a0.coverUri || (albumFallback && albumFallback.coverUri) || null,
      trackNumber: Number(pos) || 0,
      version: typeof t.version === 'string' && t.version ? t.version : null,
      durationMs: Number(t.durationMs || 0),
      available: typeof t.available === 'boolean' ? t.available : null,
    }
  }

  function buildFallback(info) {
    const fallback = { album: null, tracks: [], trackIds: [] }
    const ssr = extractSsrState()
    if (info.type === 'album') {
      const albumSource = ssr && ssr.album && typeof ssr.album === 'object' ? ssr.album : null
      const ssrTrackIds = []
      if (albumSource) {
        fallback.album = {
          id: Number(albumSource.id) || info.albumId || 0,
          title: albumSource.title || '',
          year: Number(albumSource.year) || 0,
          metaType: albumSource.metaType || '',
          coverUri: albumSource.coverUri || null,
          artists: Array.isArray(albumSource.artists)
            ? albumSource.artists.map((a) => ({
                id: a && a.id != null ? Number(a.id) : null,
                name: (a && a.name) || '',
              }))
            : [],
        }
        const volumes = Array.isArray(albumSource.volumes) ? albumSource.volumes : []
        for (const volume of volumes) {
          if (!Array.isArray(volume)) continue
          for (const t of volume) {
            const minimal = minimalTrack(t, fallback.album)
            if (minimal) {
              fallback.tracks.push(minimal)
              ssrTrackIds.push(minimal.id)
            }
          }
        }
      }
      fallback.trackIds = Array.from(new Set(ssrTrackIds.length ? ssrTrackIds : albumTrackIds(info.albumId)))
    } else if (info.type === 'playlist') {
      let playlistSource = null
      const ssrTrackIds = []
      if (ssr && ssr.playlist) {
        if (Array.isArray(ssr.playlist)) {
          playlistSource =
            ssr.playlist.find((p) => p && (p.uuid === info.uuid || p.id === info.uuid)) ||
            ssr.playlist[0]
        } else if (typeof ssr.playlist === 'object') {
          if (ssr.playlist[info.uuid]) playlistSource = ssr.playlist[info.uuid]
          else if (ssr.playlist.uuid === info.uuid) playlistSource = ssr.playlist
          else {
            const keys = Object.keys(ssr.playlist)
            for (const key of keys) {
              const value = ssr.playlist[key]
              if (value && typeof value === 'object') {
                playlistSource = value
                break
              }
            }
          }
        }
      }
      if (playlistSource && Array.isArray(playlistSource.tracks)) {
        for (const entry of playlistSource.tracks) {
          const t = entry && entry.track ? entry.track : entry
          const minimal = minimalTrack(t, null)
          if (minimal) {
            fallback.tracks.push(minimal)
            ssrTrackIds.push(minimal.id)
          }
        }
      }
      fallback.trackIds = Array.from(new Set(ssrTrackIds.length ? ssrTrackIds : allTrackIds()))
    }
    return fallback
  }

  function sendRequest(request) {
    chrome.runtime.sendMessage({ type: 'ym:startDownload', request }, (response) => {
      if (chrome.runtime.lastError) {
        setStatus('Ошибка связи с расширением: ' + chrome.runtime.lastError.message)
        return
      }
      if (!response || !response.ok) {
        setStatus('Не удалось запустить скачивание')
      }
    })
  }

  function setStatus(text) {
    if (statusEl) statusEl.textContent = text || ''
  }

  function ensureToolbar() {
    if (toolbar) return
    toolbar = document.createElement('div')
    toolbar.className = 'karaoke-ym-toolbar'
    toolbar.setAttribute('data-karaoke-ym', '1')
    mainButton = document.createElement('button')
    mainButton.className = 'karaoke-ym-btn'
    mainButton.type = 'button'
    mainButton.addEventListener('click', onMainClick)
    statusEl = document.createElement('span')
    statusEl.className = 'karaoke-ym-status'
    toolbar.appendChild(mainButton)
    toolbar.appendChild(statusEl)
    document.body.appendChild(toolbar)
  }

  function onMainClick() {
    const info = pageInfo()
    if (info.type === 'album') {
      sendRequest({
        source: 'album',
        albumId: info.albumId,
        mode: 'batch',
        force: false,
        fallback: buildFallback(info),
      })
    } else if (info.type === 'playlist') {
      sendRequest({
        source: 'playlist',
        uuid: info.uuid,
        mode: 'batch',
        force: false,
        fallback: buildFallback(info),
      })
    } else if (info.type === 'track') {
      sendRequest({ source: 'single', trackId: info.trackId, mode: 'single', force: true })
    } else if (info.type === 'artist') {
      const ids = visibleTrackIds()
      if (!ids.length) {
        setStatus('На странице не найдено видимых треков')
        return
      }
      sendRequest({ source: 'visibleTracks', ids, mode: 'batch', force: false })
    }
  }

  function updateMainButton() {
    const info = pageInfo()
    if (!mainButton) return
    if (info.type === 'album') mainButton.textContent = 'Скачать альбом'
    else if (info.type === 'playlist') mainButton.textContent = 'Скачать плейлист'
    else if (info.type === 'track') mainButton.textContent = 'Скачать трек'
    else if (info.type === 'artist') mainButton.textContent = 'Скачать видимые треки'
    else {
      mainButton.textContent = 'Скачать'
      mainButton.disabled = true
      return
    }
    mainButton.disabled = false
  }

  /**
   * Точечные кнопки у треков (строки/ссылки на страницах). Идемпотентно: помечаем
   * контейнер data-атрибутом. Не ломает вёрстку, не зависит от виртуализации — при
   * перерисовке DOM сканирование повторяется.
   */
  function injectTrackButtons() {
    const links = document.querySelectorAll('a[href*="/track/"]')
    for (const a of links) {
      const m = /\/track\/(\d+)/.exec(a.getAttribute('href') || '')
      if (!m) continue
      const trackId = Number(m[1])
      if (!trackId) continue
      const container = a.closest('tr, li, [data-track-id], [class*="Track"], [class*="track"]') || a.parentElement
      if (!container) continue
      if (container.querySelector(':scope > [data-karaoke-ym-row="1"]')) continue
      const btn = document.createElement('button')
      btn.type = 'button'
      btn.className = 'karaoke-ym-btn karaoke-ym-row-btn'
      btn.setAttribute('data-karaoke-ym-row', '1')
      btn.textContent = '↓'
      btn.title = 'Скачать трек (lossless)'
      btn.addEventListener('click', (ev) => {
        ev.preventDefault()
        ev.stopPropagation()
        sendRequest({ source: 'single', trackId, mode: 'single', force: true })
      })
      const wrap = document.createElement('span')
      wrap.className = 'karaoke-ym-row-wrap'
      wrap.appendChild(btn)
      container.appendChild(wrap)
    }
  }

  function injectPageHook() {
    if (window.__karaokeYmHookInjected) return
    window.__karaokeYmHookInjected = true
    try {
      const script = document.createElement('script')
      script.src = chrome.runtime.getURL('page-hook.js')
      script.async = false
      script.onload = () => script.remove()
      ;(document.head || document.documentElement).appendChild(script)
    } catch (e) {
      // если браузер/политика страницы не дали внедрить main-world hook,
      // остаются MutationObserver + setInterval fallback
    }
  }

  function checkOAuthFragment() {
    const href = location.href
    if (!href.includes('access_token=')) return
    if (oauthReportedHref === href) return
    oauthReportedHref = href
    try {
      chrome.runtime.sendMessage({ type: 'ym:oauthToken', url: href }, () => {
        void chrome.runtime.lastError
      })
    } catch (e) {
      // URL с токеном не логируем
    }
  }

  function scheduleScan(delay) {
    if (scanTimer != null) return
    scanTimer = setTimeout(() => {
      scanTimer = null
      scan()
    }, typeof delay === 'number' ? delay : 50)
  }

  function onNavigation() {
    currentHref = ''
    checkOAuthFragment()
    scheduleScan(0)
  }

  function scan() {
    checkOAuthFragment()
    ensureToolbar()
    if (location.href !== currentHref) {
      currentHref = location.href
      updateMainButton()
    }
    try {
      injectTrackButtons()
    } catch (e) {
      // не ломаем страницу
    }
  }

  chrome.runtime.onMessage.addListener((message) => {
    if (!message || typeof message.type !== 'string') return
    if (message.type === 'ym:progress') {
      setStatus(message.text || '')
    } else if (message.type === 'ym:report' && message.report) {
      const r = message.report
      setStatus(
        `Скачано: ${r.downloaded}, пропущено: ${r.skipped}, ошибок: ${r.failed}` +
          (r.stoppedByAuth ? ' (требуется переавторизация)' : ''),
      )
    }
  })

  injectPageHook()
  window.addEventListener('karaoke-ym:navigation', onNavigation)
  window.addEventListener('popstate', onNavigation)
  window.addEventListener('hashchange', onNavigation)
  try {
    const observer = new MutationObserver(() => scheduleScan())
    if (document.documentElement) {
      observer.observe(document.documentElement, { childList: true, subtree: true })
    }
  } catch (e) {
    // fallback — setInterval ниже
  }
  setInterval(scan, 1000)
  checkOAuthFragment()
  scan()
})()
