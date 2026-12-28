import test from 'node:test'
import assert from 'node:assert/strict'
import {
  albumDir,
  coverRelativePath,
  extensionForCodec,
  relativePath,
  sanitizeSegment,
} from '../common/naming.js'

/**
 * Тест схемы имён/санитайзинга расширения (идентична приложению).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */

test('путь совпадает со схемой коллекции', () => {
  const rel = relativePath({
    author: 'Сегодня в Мире',
    albumTitle: 'Та, что лучше (сингл)',
    year: 2025,
    trackNumber: 1,
    trackTitle: 'Та, что лучше',
    extension: 'flac',
  })
  assert.equal(
    rel,
    'Сегодня в Мире/2025 - Та, что лучше (сингл)/2025 (01) [Сегодня в Мире] - Та, что лучше.flac',
  )
})

test('двузначный номер и расширение по кодеку', () => {
  const rel = relativePath({
    author: 'A',
    albumTitle: 'B',
    year: 2024,
    trackNumber: 7,
    trackTitle: 'C',
    extension: extensionForCodec('flac-mp4'),
  })
  assert.equal(rel, 'A/2024 - B/2024 (07) [A] - C.m4a')
  assert.equal(extensionForCodec('flac'), 'flac')
  assert.equal(extensionForCodec('mp3'), 'mp3')
})

test('сохраняет пробелы и & | как коллекция', () => {
  const rel = relativePath({
    author: 'Глеб Самойлоff & The MatriXX',
    albumTitle: 'Алло | שָׁלוֹם',
    year: 2022,
    trackNumber: 2,
    trackTitle: 'Песня & | тест',
    extension: 'flac',
  })
  assert.ok(rel.startsWith('Глеб Самойлоff & The MatriXX/2022 - Алло | שָׁלוֹם/'))
  assert.ok(rel.endsWith(' - Песня & | тест.flac'))
})

test('замены по карте SanitizePath', () => {
  assert.equal(sanitizeSegment('a:b'), 'a-b')
  assert.equal(sanitizeSegment('a$*'), 'asx')
  assert.equal(sanitizeSegment('a?b'), 'a_b')
  assert.equal(sanitizeSegment("a'b"), 'a`b')
  assert.equal(sanitizeSegment('a/b'), 'a_b')
  assert.equal(sanitizeSegment('a;b'), 'a_b')
  assert.equal(sanitizeSegment(''), '_')
  assert.equal(sanitizeSegment('   '), '_')
})

test('совместимость с regex импорта', () => {
  const rel = relativePath({
    author: 'Автор',
    albumTitle: 'Альбом',
    year: 2020,
    trackNumber: 3,
    trackTitle: 'Песня',
    extension: 'flac',
  })
  const fileName = rel.substring(rel.lastIndexOf('/') + 1).replace(/\.flac$/, '')
  const regex = /(\d+)\s+\((\d+)\)\s+\[([\S|\s]+)]\s+-\s+([\S|\s]+)/
  const m = regex.exec(fileName)
  assert.ok(m, `имя должно разбираться импортом: ${fileName}`)
  assert.equal(m[1], '2020')
  assert.equal(m[2], '03')
  assert.equal(m[3], 'Автор')
  assert.equal(m[4], 'Песня')
})

test('коллизия добавляет суффикс track id', () => {
  const rel = relativePath(
    {
      author: 'A',
      albumTitle: 'B',
      year: 2020,
      trackNumber: 1,
      trackTitle: 'C',
      extension: 'flac',
    },
    123456,
  )
  assert.ok(rel.endsWith('C [track 123456].flac'))
})

test('каталог альбома и обложка', () => {
  assert.equal(albumDir('A', 2020, 'B'), 'A/2020 - B')
  assert.equal(coverRelativePath('A', 2020, 'B'), 'A/2020 - B/cover.jpg')
  assert.equal(albumDir('A', 2020, 'B', 'single'), 'A/2020 - B (сингл)')
  assert.equal(albumDir('A', 2020, 'B (сингл)', 'single'), 'A/2020 - B (сингл)')
  assert.equal(coverRelativePath('A', 2020, 'B', 'single'), 'A/2020 - B (сингл)/cover.jpg')
})

test('длина имени файла не больше 255 байт utf8', () => {
  const rel = relativePath({
    author: 'Ю'.repeat(300),
    albumTitle: 'А'.repeat(300),
    year: 2020,
    trackNumber: 1,
    trackTitle: 'я'.repeat(400),
    extension: 'flac',
  })
  const fileName = rel.substring(rel.lastIndexOf('/') + 1)
  assert.ok(new TextEncoder().encode(fileName).length <= 255)
})
