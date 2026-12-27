import test from 'node:test'
import assert from 'node:assert/strict'
import { createCipheriv } from 'node:crypto'
import {
  decryptAes128Ctr,
  detectContainer,
  isLosslessContainer,
  parseHexKey,
} from '../common/crypto.js'

/**
 * Тест AES-128-CTR расшифровки и распознавания контейнеров (FR-016).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */

const KEY_HEX = '00112233445566778899aabbccddeeff'

test('AES-128-CTR с нулевым IV расшифровывается обратно', async () => {
  const plain = new Uint8Array(Buffer.concat([Buffer.from('fLaC test payload'), Buffer.alloc(32, 7)]))
  const key = Buffer.from(KEY_HEX, 'hex')
  const cipher = createCipheriv('aes-128-ctr', key, Buffer.alloc(16))
  const encrypted = Buffer.concat([cipher.update(Buffer.from(plain)), cipher.final()])
  const decrypted = await decryptAes128Ctr(new Uint8Array(encrypted), KEY_HEX)
  assert.deepEqual(Array.from(decrypted), Array.from(plain))
})

test('некорректный ключ отклоняется', () => {
  assert.throws(() => parseHexKey('xyz'))
  assert.throws(() => parseHexKey('00'))
})

test('распознавание контейнеров по сигнатуре', () => {
  const flac = new Uint8Array([0x66, 0x4c, 0x61, 0x43, 0, 0, 0, 34])
  const mp4 = new Uint8Array(16)
  mp4.set([0x66, 0x74, 0x79, 0x70], 4)
  const mp3 = new Uint8Array(16)
  mp3.set([0x49, 0x44, 0x33], 0)
  assert.equal(detectContainer(flac), 'FLAC')
  assert.equal(detectContainer(mp4), 'MP4')
  assert.equal(detectContainer(mp3), 'MP3')
  assert.equal(detectContainer(new Uint8Array(16)), 'UNKNOWN')
})

test('lossless-кодек требует соответствующего контейнера', () => {
  const flac = new Uint8Array([0x66, 0x4c, 0x61, 0x43, 0, 0, 0, 34])
  const mp4 = new Uint8Array(16)
  mp4.set([0x66, 0x74, 0x79, 0x70], 4)
  assert.equal(isLosslessContainer('flac', flac), true)
  assert.equal(isLosslessContainer('flac', mp4), false)
  assert.equal(isLosslessContainer('flac-mp4', mp4), true)
  assert.equal(isLosslessContainer('aac-mp4', mp4), false)
  assert.equal(isLosslessContainer('flac', new Uint8Array(0)), false)
})
