// TDD (tasks.md T005): парсинг cordis.patch.yml → ProviderProfile[].
// Структура fixture повторляет живой cordis.patch.yml (research-462: plugin llm-pi-ai →
// config.providers; route key → displayName/apiKeyEnv/api/baseURL/models[]).
// Значения ключей в fixture отсутствуют по построению (только имена apiKeyEnv).
'use strict';

const { test } = require('node:test');
const assert = require('node:assert/strict');
const { parseProviders } = require('../dsh-config.js');

const FIXTURE = `
plugins:
  - id: some-other-plugin
    name: "@deepseek-ai/dsh-other"
    config:
      preference: dark
  - id: llm-pi-ai
    name: "@deepseek-ai/dsh-llm-pi-ai"
    config:
      providers:
        nafanya:
          displayName: nafanya
          apiKeyEnv: NAFANYA_API_KEY
          api: openai-completions
          baseURL: https://stunnel.technokad.ru/v1
          models:
            - id: Qwen3.8-27B
              name: NAFANYA
              contextWindow: 262000
              input: [text, image]
        ollama-cloud:
          apiKeyEnv: OLLAMA_CLOUD_API_KEY
          api: openai-completions
          baseURL: https://ollama.com/v1
          models:
            - id: kimi-k2.6
              name: kimi-k2.6
              maxTokens: 262144
        minimax:
          apiKeyEnv: MINIMAX_API_KEY
          models:
            - id: MiniMax-M4
`;

test('parseProviders извлекает провайдеры из llm-pi-ai plugin', () => {
  const providers = parseProviders(FIXTURE, {});
  assert.equal(providers.length, 3);
  const nafanya = providers.find((p) => p.key === 'nafanya');
  assert.equal(nafanya.displayName, 'nafanya');
  assert.equal(nafanya.protocol, 'openai-completions');
  assert.equal(nafanya.baseURL, 'https://stunnel.technokad.ru/v1');
  assert.equal(nafanya.apiKeyEnv, 'NAFANYA_API_KEY');
  assert.equal(nafanya.models[0].id, 'Qwen3.8-27B');
  assert.equal(nafanya.models[0].contextWindow, 262000);
  assert.deepEqual(nafanya.models[0].input, ['text', 'image']);
});

test('displayName пустой/отсутствует → fallback на route key', () => {
  const providers = parseProviders(FIXTURE, {});
  const ollama = providers.find((p) => p.key === 'ollama-cloud');
  assert.equal(ollama.displayName, 'ollama-cloud', 'факт research-465: opencode-go/minimax без displayName');
});

test('провайдер без api/baseURL в конфиге → protocol из overrides или unknown', () => {
  const withOverrides = parseProviders(FIXTURE, {
    minimax: { protocol: 'anthropic', baseURL: 'https://api.minimax.io/anthropic' },
  });
  const minimax = withOverrides.find((p) => p.key === 'minimax');
  assert.equal(minimax.protocol, 'anthropic');
  assert.equal(minimax.baseURL, 'https://api.minimax.io/anthropic');

  const withoutOverrides = parseProviders(FIXTURE, {});
  const minimaxNo = withoutOverrides.find((p) => p.key === 'minimax');
  assert.equal(minimaxNo.protocol, 'unknown', 'до заполнения overrides — честный unknown → 501');
  assert.equal(minimaxNo.baseURL, undefined);
});

test('битый YAML → ошибка с диагнозом (edge case спеки)', () => {
  assert.throws(() => parseProviders('providers: [не парсится', {}), /dsh_config_parse_error|parse/i);
});

test('отсутствие секции llm-pi-ai/providers → ошибка', () => {
  assert.throws(() => parseProviders('plugins:\n  - id: other\n    config: {}\n', {}), /llm-pi-ai|providers/i);
});

test('значения ключей не попадают в результат парсинга (только имена apiKeyEnv)', () => {
  const json = JSON.stringify(parseProviders(FIXTURE, {}));
  assert.ok(!json.includes('token'), 'никаких secret-полей в ProviderProfile');
  assert.ok(json.includes('apiKeyEnv'), 'apiKeyEnv — имя переменной, не значение');
});