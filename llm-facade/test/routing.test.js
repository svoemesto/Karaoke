// TDD (tasks.md T005): маршрутизация прокси и карта ошибок (facade-api.md § 2).
'use strict';

const { test } = require('node:test');
const assert = require('node:assert/strict');
const { routeProvider, validateChatRequest, mapUpstreamError } = require('../server.js');

const openaiProfile = {
  key: 'nafanya',
  protocol: 'openai-completions',
  baseURL: 'https://stunnel.technokad.ru/v1',
};
const litellmProfile = {
  key: 'lmstudio',
  protocol: 'openai-completions',
  baseURL: 'http://127.0.0.1:4001/v1',
};
const anthropicProfile = {
  key: 'minimax',
  protocol: 'anthropic',
  baseURL: 'https://api.minimax.io/anthropic',
};
const unknownProfile = { key: 'opencode-go', protocol: 'unknown', baseURL: undefined };

test('openai-completions с baseURL → прямой форвард (FR-005/FR-012)', () => {
  assert.deepEqual(routeProvider(openaiProfile), { kind: 'forward', baseURL: openaiProfile.baseURL });
});

test('lmstudio → форвард на LiteLLM-бэкенд (baseURL из конфига; FR-012)', () => {
  const route = routeProvider(litellmProfile);
  assert.equal(route.kind, 'forward');
  assert.equal(route.baseURL, 'http://127.0.0.1:4001/v1', 'LiteLLM — бэкенд, конфиг не расширяется');
});

test('anthropic-протокол → адаптер', () => {
  assert.deepEqual(routeProvider(anthropicProfile), { kind: 'anthropic', baseURL: anthropicProfile.baseURL });
});

test('unknown-протокол/без baseURL → честный 501, НЕ молчный fallback', () => {
  assert.equal(routeProvider(unknownProfile).kind, 'unsupported');
});

test('validateChatRequest: stream=true → 400 (честная граница scope)', () => {
  const result = validateChatRequest({ model: 'm', messages: [], stream: true });
  assert.equal(result.ok, false);
  assert.equal(result.status, 400);
});

test('validateChatRequest: битое тело (нет messages/model) → 400', () => {
  assert.equal(validateChatRequest({}).ok, false);
  assert.equal(validateChatRequest({ model: 'm' }).status, 400);
  assert.equal(validateChatRequest({ messages: 'not-a-list' }).status, 400);
});

test('validateChatRequest: корректное тело → ok', () => {
  const result = validateChatRequest({
    model: 'Qwen3.8-27B',
    messages: [{ role: 'user', content: 'привет' }],
    stream: false,
  });
  assert.equal(result.ok, true);
});

test('mapUpstreamError: провайдер недоступен → 502 с указанием провайдера', () => {
  const mapped = mapUpstreamError('ECONNREFUSED', 'nafanya');
  assert.equal(mapped.status, 502);
  assert.equal(mapped.error, 'provider_unavailable');
  assert.equal(mapped.provider, 'nafanya');
});

test('mapUpstreamError: ключ провайдера отсутствует → 409 (решение analyze I3)', () => {
  const mapped = mapUpstreamError('MISSING_CREDENTIAL', 'minimax');
  assert.equal(mapped.status, 409);
  assert.equal(mapped.error, 'provider_credential_missing');
  assert.equal(mapped.provider, 'minimax');
});