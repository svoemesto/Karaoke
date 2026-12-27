import test from 'node:test'
import assert from 'node:assert/strict'
import {
  isCompleteTrack,
  mergeFetchedFallbackNodes,
  nodeId,
  normalizeFallbackNode,
} from '../common/fallback.js'

/**
 * Тест SSR-fallback: узлы только с `{id}` не считаются полными метаданными и должны
 * добираться через API, а не давать файлы с пустыми названиями.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */

test('SSR-узел только с id неполный', () => {
  assert.equal(nodeId({ id: 123 }), 123)
  const normalized = normalizeFallbackNode(
    { id: 123 },
    { id: 1, title: 'Album', year: 2020, coverUri: null, artists: [{ id: 7, name: 'Artist' }] },
    1,
  )
  assert.equal(normalized.id, 123)
  assert.equal(normalized.title, '')
  assert.equal(normalized.trackNumber, 0)
  assert.equal(isCompleteTrack(normalized), false)
})

test('полные метаданные трека проходят проверку', () => {
  const complete = normalizeFallbackNode(
    {
      id: 456,
      title: 'Song',
      type: 'music',
      artists: [{ id: 7, name: 'Artist' }],
      trackPosition: { index: 2 },
      albums: [{ id: 10, title: 'Album', year: 2021 }],
    },
    null,
    null,
  )
  assert.equal(isCompleteTrack(complete), true)
  assert.equal(complete.albumTitle, 'Album')
  assert.equal(complete.albumYear, 2021)
  assert.equal(complete.trackNumber, 2)
})

test('обложка/альбом из SSR подставляются в неполный узел', () => {
  const normalized = normalizeFallbackNode(
    { id: 789, title: 'Song', artists: [{ name: 'A' }], trackNumber: 1 },
    { id: 10, title: 'Album', year: 2022, coverUri: '//cover/%%', artists: [] },
    10,
  )
  assert.equal(normalized.albumTitle, 'Album')
  assert.equal(normalized.albumId, 10)
  assert.equal(normalized.coverUri, '//cover/%%')
  assert.equal(isCompleteTrack(normalized), true)
})

test('отсутствие исполнителя или номера делает узел неполным', () => {
  const noArtist = normalizeFallbackNode(
    { id: 1, title: 'Song', artists: [], trackNumber: 1, albumTitle: 'Album' },
    null,
    null,
  )
  const noNumber = normalizeFallbackNode(
    { id: 2, title: 'Song', artists: [{ name: 'A' }], trackNumber: 0, albumTitle: 'Album' },
    null,
    null,
  )
  assert.equal(isCompleteTrack(noArtist), false)
  assert.equal(isCompleteTrack(noNumber), false)
})

test('id-only SSR-узел заменяется полными метаданными из POST /tracks', () => {
  const partial = [
    normalizeFallbackNode(
      { id: 123 },
      { id: 1, title: 'Album', year: 2020, coverUri: null, artists: [{ id: 7, name: 'Artist' }] },
      1,
    ),
  ]
  const fetched = [
    {
      id: 123,
      title: 'Song',
      type: 'music',
      artists: [{ id: 7, name: 'Artist' }],
      trackPosition: { index: 3 },
      albums: [{ id: 1, title: 'Album', year: 2020 }],
    },
  ]
  const merged = mergeFetchedFallbackNodes(partial, fetched, null, 1)
  assert.equal(merged.length, 1)
  assert.equal(merged[0].title, 'Song')
  assert.equal(merged[0].trackNumber, 3)
  assert.equal(isCompleteTrack(merged[0]), true)
})

test('если POST /tracks не помог, id-only узел остаётся неполным', () => {
  const partial = [normalizeFallbackNode({ id: 124 }, null, null)]
  const merged = mergeFetchedFallbackNodes(partial, [], null, null)
  assert.equal(merged.length, 1)
  assert.equal(isCompleteTrack(merged[0]), false)
})
