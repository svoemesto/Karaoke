// Регрессия KARAOKE-480: Vuex-модуль состояния вложен под ключ `yandexMusic`;
// компоненты обязаны читать его через getters, а не `$store.state.ym...`
// (иначе список наблюдаемых авторов и остальные данные пусты).

import { test, describe } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const read = (relative) => readFileSync(new URL(relative, import.meta.url), 'utf-8')
const MANUAL = read('../YandexMusicManualPanel.vue')
const DOWNLOADS = read('../YandexMusicDownloadsPanel.vue')
const SETTINGS = read('../YandexMusicSettingsPanel.vue')
const LINKS = read('../YandexMusicLinksPanel.vue')
const VIEW = read('../../../views/YandexMusicView.vue')
const STORE = read('../store.js')

describe('KARAOKE-480: компоненты читают Vuex-модуль через getters', () => {
  test('нет обращений к несуществующим корневым state.ym...', () => {
    for (const [name, source] of [
      ['YandexMusicManualPanel.vue', MANUAL],
      ['YandexMusicDownloadsPanel.vue', DOWNLOADS],
      ['YandexMusicSettingsPanel.vue', SETTINGS],
      ['YandexMusicView.vue', VIEW],
    ]) {
      assert.doesNotMatch(
        source,
        /\$store\.state\.ym/,
        `${name} не должен читать $store.state.ym...`,
      )
    }
  })

  test('ручная панель получает авторов и альбомы из getters', () => {
    assert.match(MANUAL, /this\.\$store\.getters\.ymAuthors/)
    assert.match(MANUAL, /this\.\$store\.getters\.ymAlbums/)
  })

  test('панели читают свой прогресс/ошибки из getters', () => {
    assert.match(DOWNLOADS, /this\.\$store\.getters\.ymDownloads/)
    assert.match(SETTINGS, /this\.\$store\.getters\.ymToken/)
    assert.match(SETTINGS, /this\.\$store\.getters\.ymSettings/)
    assert.match(VIEW, /this\.\$store\.getters\.ymError/)
    assert.match(VIEW, /this\.\$store\.getters\.ymNotice/)
  })

  test('есть действия и кнопки добавления в базу', () => {
    assert.match(STORE, /ymAddAlbumToCatalog/)
    assert.match(STORE, /addToCatalog/)
    assert.match(MANUAL, /Добавить в базу/)
    assert.match(MANUAL, /Скачать и добавить в базу/)
    assert.match(DOWNLOADS, /Добавить в базу/)
  })

  test('таблицы показывают тип релиза Яндекс-Музыки', () => {
    for (const [name, source] of [
      ['YandexMusicManualPanel.vue', MANUAL],
      ['YandexMusicDownloadsPanel.vue', DOWNLOADS],
      ['YandexMusicLinksPanel.vue', LINKS],
    ]) {
      assert.match(source, /typeLabel/, `${name} показывает typeLabel`)
      assert.match(source, /<th>Тип<\/th>/, `${name} имеет колонку «Тип»`)
    }
  })
})

describe('KARAOKE-480: статус ручной панели обновляется из сводки загрузок', () => {
  test('активный/завершённый/ошибочный статус и привязка синхронизируются', async () => {
    const store = (await import('../store.js')).default
    const state = {
      ymAlbums: [
        { albumId: 1, downloadState: 'idle', baseline: true, processId: null },
        { albumId: 2, downloadState: 'idle', baseline: true, processId: null },
        { albumId: 3, downloadState: 'idle', baseline: true, processId: null },
      ],
    }
    store.mutations.syncYmAlbumStates(state, [
      { albumId: 1, status: 'DONE', processId: 11, localAlbumId: 101 },
      { albumId: 2, status: 'WORKING', processId: 12, localAlbumId: null },
      { albumId: 3, status: 'ERROR', processId: 13, localAlbumId: null },
    ])
    assert.equal(state.ymAlbums[0].downloadState, 'downloaded')
    assert.equal(state.ymAlbums[0].localAlbumId, 101)
    assert.equal(state.ymAlbums[1].downloadState, 'active')
    assert.equal(state.ymAlbums[2].downloadState, 'error')
  })
})
