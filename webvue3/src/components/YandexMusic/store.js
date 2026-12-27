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
    async ymDownloadAlbum({ commit, dispatch }, { albumId, authorId }) {
      commit('setYmError', null)
      try {
        const query = authorId ? `?authorId=${encodeURIComponent(authorId)}` : ''
        const data = await promisedXMLHttpRequest({
          method: 'POST',
          url: `/api/yandex-music/albums/${albumId}/download${query}`,
          body: {},
        })
        const parsed = JSON.parse(data)
        if (parsed.status === 'no_music_tracks') {
          commit('setYmNotice', parsed.message || 'В альбоме нет музыкальных треков')
        } else {
          commit('setYmNotice', `Задача #${parsed.processId} поставлена (${parsed.status})`)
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
    async ymResolveDownload({ commit, dispatch }, { ref, authorId }) {
      commit('setYmError', null)
      try {
        const data = await promisedXMLHttpRequest({
          method: 'POST',
          url: '/api/yandex-music/albums/resolve-download',
          body: { ref, authorId: authorId || null },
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
        commit('setYmDownloads', JSON.parse(data).albums || [])
      } catch (e) {
        commit('setYmError', `Не удалось загрузить сводку: ${e.message || e}`)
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
