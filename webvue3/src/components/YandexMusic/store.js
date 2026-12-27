import { promisedXMLHttpRequest } from '../../lib/utils.js'

/**
 * Vuex-модуль страницы «Яндекс.Музыка» (спека 800, FR-027/FR-028).
 *
 * Все запросы — к karaoke-app `/api/yandex-music/*` через promisedXMLHttpRequest.
 * Секретов в состоянии нет: статус токена приходит без значения.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
const defaultToken = () => ({ status: 'MISSING', message: '', instruction: '' })
const defaultSettings = () => ({ autoDownload: false, periodicCheck: false, intervalMinutes: 60 })
const mapYmDownloadState = (status) => {
  switch (status) {
    case 'QUEUED':
    case 'WORKING':
      return 'active'
    case 'DONE':
      return 'downloaded'
    case 'PARTIAL':
    case 'ERROR':
      return 'error'
    default:
      return null
  }
}

export default {
  state: {
    ymState: {
      token: defaultToken(),
      settings: defaultSettings(),
      activeDownloads: 0,
      knownAlbums: 0,
      downloadedTracks: 0,
      lastPeriodicCheckAt: null,
    },
    ymAuthors: [],
    ymAlbums: [],
    ymCheckAuthor: null,
    ymDownloads: [],
    ymLinkAlbums: [],
    ymLinkAlbum: null,
    ymLinkTracks: [],
    ymLocalAlbumOptions: [],
    ymLocalSongOptions: [],
    ymBusy: false,
    ymError: null,
    ymNotice: null,
  },
  getters: {
    ymToken(state) {
      return state.ymState.token || defaultToken()
    },
    ymSettings(state) {
      return state.ymState.settings || defaultSettings()
    },
    ymState(state) {
      return state.ymState
    },
    ymAuthors(state) {
      return state.ymAuthors
    },
    ymAlbums(state) {
      return state.ymAlbums
    },
    ymCheckAuthor(state) {
      return state.ymCheckAuthor
    },
    ymDownloads(state) {
      return state.ymDownloads
    },
    ymLinkAlbums(state) {
      return state.ymLinkAlbums
    },
    ymSelectedLinkAlbum(state) {
      return state.ymLinkAlbum
    },
    ymLinkTracks(state) {
      return state.ymLinkTracks
    },
    ymLocalAlbumOptions(state) {
      return state.ymLocalAlbumOptions
    },
    ymLocalSongOptions(state) {
      return state.ymLocalSongOptions
    },
    ymBusy(state) {
      return state.ymBusy
    },
    ymError(state) {
      return state.ymError
    },
    ymNotice(state) {
      return state.ymNotice
    },
  },
  mutations: {
    setYmState(state, value) {
      state.ymState = { ...state.ymState, ...value }
    },
    setYmAuthors(state, value) {
      state.ymAuthors = value || []
    },
    setYmAlbums(state, value) {
      state.ymAlbums = value || []
    },
    setYmCheckAuthor(state, value) {
      state.ymCheckAuthor = value || null
    },
    setYmDownloads(state, value) {
      state.ymDownloads = value || []
    },
    syncYmAlbumStates(state, downloads) {
      if (!state.ymAlbums.length || !downloads.length) return
      const byAlbumId = new Map(downloads.map((item) => [item.albumId, item]))
      state.ymAlbums = state.ymAlbums.map((album) => {
        const summary = byAlbumId.get(album.albumId)
        if (!summary) return album
        const downloadState = mapYmDownloadState(summary.status)
        return {
          ...album,
          downloadState: downloadState || album.downloadState,
          processId: summary.processId ?? album.processId,
          localAlbumId: summary.localAlbumId ?? null,
        }
      })
    },
    setYmLinkAlbums(state, value) {
      state.ymLinkAlbums = value || []
    },
    setYmLinkAlbum(state, value) {
      state.ymLinkAlbum = value || null
    },
    setYmLinkTracks(state, value) {
      state.ymLinkTracks = value || []
    },
    setYmLocalAlbumOptions(state, value) {
      state.ymLocalAlbumOptions = value || []
    },
    setYmLocalSongOptions(state, value) {
      state.ymLocalSongOptions = value || []
    },
    setYmBusy(state, value) {
      state.ymBusy = value
    },
    setYmError(state, value) {
      state.ymError = value
    },
    setYmNotice(state, value) {
      state.ymNotice = value
    },
  },
  actions: {
    async loadYmState({ commit }) {
      try {
        const data = await promisedXMLHttpRequest({ method: 'GET', url: '/api/yandex-music/state' })
        commit('setYmState', JSON.parse(data))
        commit('setYmError', null)
      } catch (e) {
        commit('setYmError', `Не удалось загрузить состояние: ${e.message || e}`)
      }
    },
    async loadYmAuthors({ commit }) {
      try {
        const data = await promisedXMLHttpRequest({
          method: 'GET',
          url: '/api/yandex-music/authors',
        })
        commit('setYmAuthors', JSON.parse(data).authors || [])
      } catch (e) {
        commit('setYmError', `Не удалось загрузить авторов: ${e.message || e}`)
      }
    },
    async saveYmSettings({ commit, dispatch }, settings) {
      commit('setYmBusy', true)
      commit('setYmError', null)
      try {
        const data = await promisedXMLHttpRequest({
          method: 'POST',
          url: '/api/yandex-music/settings',
          body: settings,
        })
        const parsed = JSON.parse(data)
        commit('setYmState', { settings: parsed.settings })
        commit('setYmNotice', 'Настройки сохранены')
        await dispatch('loadYmState')
        return true
      } catch (e) {
        const msg = e.responseBody ? e.responseBody : e.message || e
        commit('setYmError', `Не удалось сохранить настройки: ${msg}`)
        return false
      } finally {
        commit('setYmBusy', false)
      }
    },
    async checkYmAuthor({ commit, dispatch }, authorId) {
      commit('setYmBusy', true)
      commit('setYmError', null)
      commit('setYmNotice', null)
      try {
        // Metadata-обход синхронный, но с таймаутами; даём UI запас времени.
        const data = await promisedXMLHttpRequest({
          method: 'POST',
          url: `/api/yandex-music/authors/${authorId}/check`,
          body: {},
          timeout: 60000,
        })
        const parsed = JSON.parse(data)
        commit('setYmCheckAuthor', { id: authorId })
        commit('setYmAlbums', parsed.albums || [])
        commit(
          'setYmNotice',
          parsed.baselineInitialized
            ? `Baseline выполнен: ${parsed.newAlbumIds.length} текущих альбомов записаны как известные`
            : `Новых альбомов: ${parsed.newAlbumIds.length}, поставлено задач: ${parsed.enqueuedProcessIds.length}`,
        )
        await dispatch('loadYmState')
        await dispatch('loadYmDownloads')
        return true
      } catch (e) {
        const msg = e.responseBody ? e.responseBody : e.message || e
        commit('setYmError', `Ошибка проверки автора: ${msg}`)
        return false
      } finally {
        commit('setYmBusy', false)
      }
    },
    async ymDownloadAlbum({ commit, dispatch }, { albumId, authorId, addToCatalog = false }) {
      commit('setYmError', null)
      try {
        const params = new URLSearchParams()
        if (authorId) params.set('authorId', String(authorId))
        if (addToCatalog) params.set('addToCatalog', 'true')
        const query = params.toString() ? `?${params.toString()}` : ''
        const data = await promisedXMLHttpRequest({
          method: 'POST',
          url: `/api/yandex-music/albums/${albumId}/download${query}`,
          body: {},
        })
        const parsed = JSON.parse(data)
        if (parsed.status === 'no_music_tracks') {
          commit('setYmNotice', parsed.message || 'В альбоме нет музыкальных треков')
        } else {
          commit(
            'setYmNotice',
            addToCatalog
              ? `Задача #${parsed.processId} поставлена: скачать и добавить в базу (${parsed.status})`
              : `Задача #${parsed.processId} поставлена (${parsed.status})`,
          )
        }
        await dispatch('loadYmDownloads')
        await dispatch('loadYmState')
        return parsed
      } catch (e) {
        const msg = e.responseBody ? e.responseBody : e.message || e
        commit('setYmError', `Не удалось скачать альбом: ${msg}`)
        return null
      }
    },
    async ymAddAlbumToCatalog({ commit, dispatch }, { albumId, authorId }) {
      commit('setYmBusy', true)
      commit('setYmError', null)
      try {
        const params = new URLSearchParams()
        if (authorId) params.set('authorId', String(authorId))
        const query = params.toString() ? `?${params.toString()}` : ''
        const data = await promisedXMLHttpRequest({
          method: 'POST',
          url: `/api/yandex-music/albums/${albumId}/add-to-catalog${query}`,
          body: {},
          timeout: 300000,
        })
        const parsed = JSON.parse(data)
        commit('setYmNotice', parsed.message || `Альбом ${albumId} добавлен в базу`)
        await dispatch('loadYmDownloads')
        await dispatch('loadYmState')
        return parsed
      } catch (e) {
        const msg = e.responseBody ? e.responseBody : e.message || e
        commit('setYmError', `Не удалось добавить альбом в базу: ${msg}`)
        return null
      } finally {
        commit('setYmBusy', false)
      }
    },
    async ymResolveDownload({ commit, dispatch }, { ref, authorId, addToCatalog = false }) {
      commit('setYmError', null)
      try {
        const data = await promisedXMLHttpRequest({
          method: 'POST',
          url: '/api/yandex-music/albums/resolve-download',
          body: { ref, authorId: authorId || null, addToCatalog: !!addToCatalog },
        })
        const parsed = JSON.parse(data)
        if (parsed.status === 'no_music_tracks') {
          commit('setYmNotice', parsed.message || 'В альбоме нет музыкальных треков')
        } else {
          commit('setYmNotice', `Задача #${parsed.processId} поставлена (${parsed.status})`)
        }
        await dispatch('loadYmDownloads')
        return parsed
      } catch (e) {
        const msg = e.responseBody ? e.responseBody : e.message || e
        commit('setYmError', `Не удалось скачать по id/ссылке: ${msg}`)
        return null
      }
    },
    async loadYmDownloads({ commit }) {
      try {
        const data = await promisedXMLHttpRequest({
          method: 'GET',
          url: '/api/yandex-music/downloads',
        })
        const albums = JSON.parse(data).albums || []
        commit('setYmDownloads', albums)
        commit('syncYmAlbumStates', albums)
      } catch (e) {
        commit('setYmError', `Не удалось загрузить сводку: ${e.message || e}`)
      }
    },
    async loadYmLinkAlbums({ commit, state }, authorId) {
      try {
        const query = authorId ? `?authorId=${encodeURIComponent(authorId)}` : ''
        const data = await promisedXMLHttpRequest({
          method: 'GET',
          url: `/api/yandex-music/albums${query}`,
        })
        const albums = JSON.parse(data).albums || []
        commit('setYmLinkAlbums', albums)
        if (state.ymLinkAlbum) {
          const refreshed = albums.find(
            (a) =>
              a.authorId === state.ymLinkAlbum.authorId && a.albumId === state.ymLinkAlbum.albumId,
          )
          if (refreshed) commit('setYmLinkAlbum', refreshed)
        }
        commit('setYmError', null)
      } catch (e) {
        commit(
          'setYmError',
          `Не удалось загрузить альбомы для привязки: ${e.responseBody || e.message || e}`,
        )
      }
    },
    async ymLinkAlbum({ dispatch, commit }, { authorId, albumId, localAlbumId }) {
      try {
        await promisedXMLHttpRequest({
          method: 'POST',
          url: `/api/yandex-music/albums/${albumId}/link`,
          body: { authorId, localAlbumId },
        })
        commit('setYmNotice', `Альбом ${albumId} привязан к локальному альбому #${localAlbumId}`)
        await dispatch('loadYmLinkAlbums', authorId)
        await dispatch('loadYmDownloads')
        return true
      } catch (e) {
        commit('setYmError', `Не удалось привязать альбом: ${e.responseBody || e.message || e}`)
        return false
      }
    },
    async ymUnlinkAlbum({ dispatch, commit }, { authorId, albumId }) {
      try {
        await promisedXMLHttpRequest({
          method: 'POST',
          url: `/api/yandex-music/albums/${albumId}/unlink`,
          body: { authorId },
        })
        commit('setYmNotice', `Альбом ${albumId} отвязан`)
        await dispatch('loadYmLinkAlbums', authorId)
        await dispatch('loadYmDownloads')
        return true
      } catch (e) {
        commit('setYmError', `Не удалось отвязать альбом: ${e.responseBody || e.message || e}`)
        return false
      }
    },
    async loadYmAlbumTracks({ commit, state }, { authorId, albumId }) {
      try {
        const data = await promisedXMLHttpRequest({
          method: 'GET',
          url: `/api/yandex-music/albums/${albumId}/tracks?authorId=${encodeURIComponent(authorId)}`,
        })
        const album =
          state.ymLinkAlbums.find((a) => a.albumId === albumId && a.authorId === authorId) || null
        commit('setYmLinkAlbum', album)
        commit('setYmLinkTracks', JSON.parse(data).tracks || [])
        commit('setYmLocalSongOptions', [])
        commit('setYmError', null)
      } catch (e) {
        commit('setYmError', `Не удалось загрузить треки: ${e.responseBody || e.message || e}`)
      }
    },
    async ymLinkTrack({ dispatch, commit }, { authorId, albumId, trackId, localSongId }) {
      try {
        await promisedXMLHttpRequest({
          method: 'POST',
          url: `/api/yandex-music/tracks/${trackId}/link`,
          body: { localSongId },
        })
        commit('setYmNotice', `Трек ${trackId} привязан к песне #${localSongId}`)
        await dispatch('loadYmAlbumTracks', { authorId, albumId })
        return true
      } catch (e) {
        commit('setYmError', `Не удалось привязать трек: ${e.responseBody || e.message || e}`)
        return false
      }
    },
    async ymUnlinkTrack({ dispatch, commit }, { authorId, albumId, trackId }) {
      try {
        await promisedXMLHttpRequest({
          method: 'POST',
          url: `/api/yandex-music/tracks/${trackId}/unlink`,
          body: {},
        })
        commit('setYmNotice', `Трек ${trackId} отвязан`)
        await dispatch('loadYmAlbumTracks', { authorId, albumId })
        return true
      } catch (e) {
        commit('setYmError', `Не удалось отвязать трек: ${e.responseBody || e.message || e}`)
        return false
      }
    },
    async searchYmLocalAlbums({ commit }, { q, authorId }) {
      try {
        const params = new URLSearchParams()
        if (q) params.set('q', q)
        if (authorId) params.set('authorId', String(authorId))
        const data = await promisedXMLHttpRequest({
          method: 'GET',
          url: `/api/yandex-music/local-albums?${params.toString()}`,
        })
        commit('setYmLocalAlbumOptions', JSON.parse(data).albums || [])
      } catch (e) {
        commit(
          'setYmError',
          `Не удалось найти локальные альбомы: ${e.responseBody || e.message || e}`,
        )
      }
    },
    async loadYmLocalAlbumSongs({ commit }, localAlbumId) {
      try {
        const data = await promisedXMLHttpRequest({
          method: 'GET',
          url: `/api/yandex-music/local-albums/${localAlbumId}/songs`,
        })
        commit('setYmLocalSongOptions', JSON.parse(data).songs || [])
      } catch (e) {
        commit(
          'setYmError',
          `Не удалось загрузить песни альбома: ${e.responseBody || e.message || e}`,
        )
      }
    },
    ymSseUpdate({ commit, dispatch }, data) {
      // Событие YANDEX_MUSIC_DOWNLOAD: показываем уведомление и обновляем сводку.
      if (!data) return
      const suffix = data.message ? ` (${data.message})` : ''
      commit(
        'setYmNotice',
        `${data.status === 'ERROR' ? 'Ошибка' : 'Готово'}: альбом «${data.albumTitle}» — скачано ${data.downloaded}, пропущено ${data.skipped}, ошибок ${data.failed}${suffix}`,
      )
      dispatch('loadYmDownloads')
      dispatch('loadYmState')
    },
  },
}
