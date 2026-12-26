// TDD (tasks.md T005): резолв ключей по apiKeyEnv из ~/.dsh/.credentials.yaml / env
// (research-465 § 1/§ 3: тот же механизм, что llm-pi-ai; значения НЕ покидают хост).
'use strict';

const { test } = require('node:test');
const assert = require('node:assert/strict');
const { keyConfigured, resolveKey } = require('../credentials.js');

const REFS = {
  NAFANYA_API_KEY: '***',
  LMSTUDIO_API_KEY: '***',
};

test('presence ref в credentials → keyConfigured true', () => {
  assert.equal(keyConfigured('NAFANYA_API_KEY', REFS, {}), true);
  assert.equal(keyConfigured('LMSTUDIO_API_KEY', REFS, {}), true);
});

test('presence ref в launch-environment → keyConfigured true', () => {
  assert.equal(keyConfigured('OLLAMA_CLOUD_API_KEY', {}, { OLLAMA_CLOUD_API_KEY: 'env-value' }), true);
});

test('отсутствие ref и env → keyConfigured false', () => {
  assert.equal(keyConfigured('MISSING_KEY', REFS, {}), false);
});

test('resolveKey возвращает значение ТОЛЬКО для внутреннего форварда', () => {
  assert.equal(resolveKey('NAFANYA_API_KEY', REFS, {}), '***');
  assert.equal(resolveKey('MISSING_KEY', REFS, {}), null, 'промах → null (loud fail паттерн llm-pi-ai)');
});

test('keyConfigured НЕ раскрывает значение (boolean-факт только)', () => {
  const result = keyConfigured('NAFANYA_API_KEY', REFS, {});
  assert.equal(typeof result, 'boolean');
  assert.notEqual(result, REFS.NAFANYA_API_KEY);
});

test('ambient-ключ посторонней переменной НЕ подхватывается при отсутствии своего ref', () => {
  // Паттерн llm-pi-ai: MISSING_CREDENTIAL, а не посторонний ambient-ключ (research-465 § 1).
  assert.equal(resolveKey('OPENCODE_GO_API_KEY', REFS, { OTHER_KEY: '***' }), null);
});