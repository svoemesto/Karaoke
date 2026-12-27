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
const VIEW = read('../../../views/YandexMusicView.vue')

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
})
