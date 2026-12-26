// TDD (tasks.md T005): аутентификация X-Facade-Token (FR-006, контракт facade-api.md § 1).
'use strict';

const { test } = require('node:test');
const assert = require('node:assert/strict');
const { verifyToken } = require('../server.js');

test('верный токен → true', () => {
  assert.equal(verifyToken('secret-abc', 'secret-abc'), true);
});

test('неверный токен → false', () => {
  assert.equal(verifyToken('wrong-token', 'secret-abc'), false);
});

test('отсутствующий токен (undefined/пустой) → false', () => {
  assert.equal(verifyToken(undefined, 'secret-abc'), false);
  assert.equal(verifyToken('', 'secret-abc'), false);
});

test('токен фасада не задан (config без token) → fail loud, false', () => {
  assert.equal(verifyToken('anything', ''), false, 'без настроенного токена фасад не аутентифицирует');
  assert.equal(verifyToken('anything', undefined), false);
});

test('разная длина токенов → false, без утечки через timing-артефакты в ответах', () => {
  assert.equal(verifyToken('short', 'much-longer-secret-token'), false);
});