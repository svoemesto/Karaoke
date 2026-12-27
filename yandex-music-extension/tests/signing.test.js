import test from 'node:test'
import assert from 'node:assert/strict'
import { createHmac } from 'node:crypto'
import { buildMessage, sign } from '../common/signing.js'

/**
 * Тест HMAC-подписи `get-file-info` расширения (FR-014).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */

test('buildMessage склеивает поля и убирает запятые из codecs', () => {
  const msg = buildMessage({
    ts: 1700000000,
    trackId: 53404,
    quality: 'lossless',
    codecs: 'flac,flac-mp4,aac-mp4',
    transport: 'encraw',
  })
  assert.equal(msg, '170000000053404losslessflacflac-mp4aac-mp4encraw')
})

test('sign совпадает с эталонным HMAC-SHA256 base64 без padding', async () => {
  const params = {
    ts: 1700000000,
    trackId: 111,
    quality: 'lossless',
    codecs: 'flac,flac-mp4',
    transport: 'encraw',
    signKey: 'test-key',
  }
  const expected = createHmac('sha256', 'test-key')
    .update(buildMessage(params))
    .digest('base64')
    .replace(/=+$/, '')
  const actual = await sign(params)
  assert.equal(actual, expected)
  assert.ok(!actual.endsWith('='))
})

test('другой ключ даёт другую подпись', async () => {
  const a = await sign({ ts: 1, trackId: 2, signKey: 'a' })
  const b = await sign({ ts: 1, trackId: 2, signKey: 'b' })
  assert.notEqual(a, b)
})
