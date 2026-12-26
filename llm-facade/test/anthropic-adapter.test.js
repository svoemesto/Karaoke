// TDD (tasks.md T005): адаптер протокола anthropic → OpenAI chat/completions и обратно
// (minimax; FR-005, решение 4a+Q1а: граница Karaoke — OpenAI-compatible).
'use strict';

const { test } = require('node:test');
const assert = require('node:assert/strict');
const { toAnthropicRequest, fromAnthropicResponse } = require('../adapters/anthropic.js');

test('toAnthropicRequest: system-сообщение выносится в поле system', () => {
  const anthropic = toAnthropicRequest({
    model: 'MiniMax-M4',
    messages: [
      { role: 'system', content: 'ты корректор' },
      { role: 'user', content: 'правь текст' },
    ],
    temperature: 0.1,
  });
  assert.equal(anthropic.model, 'MiniMax-M4');
  assert.equal(anthropic.system, 'ты корректор');
  assert.equal(anthropic.messages.length, 1);
  assert.equal(anthropic.messages[0].role, 'user');
  assert.equal(anthropic.messages[0].content, 'правь текст');
  assert.equal(anthropic.max_tokens, 4096, 'дефолтный max_tokens для anthropic');
});

test('toAnthropicRequest: assistant-история сохраняется', () => {
  const anthropic = toAnthropicRequest({
    model: 'm',
    messages: [
      { role: 'user', content: 'a' },
      { role: 'assistant', content: 'b' },
      { role: 'user', content: 'c' },
    ],
  });
  assert.deepEqual(anthropic.messages, [
    { role: 'user', content: 'a' },
    { role: 'assistant', content: 'b' },
    { role: 'user', content: 'c' },
  ]);
});

test('fromAnthropicResponse: ответ anthropic → OpenAI-форма', () => {
  const openai = fromAnthropicResponse({
    content: [{ type: 'text', text: '  исправленный текст  ' }],
    role: 'assistant',
  });
  assert.deepEqual(openai, {
    choices: [{ message: { role: 'assistant', content: 'исправленный текст' } }],
  });
});

test('fromAnthropicResponse: несколько text-блоков склеиваются', () => {
  const openai = fromAnthropicResponse({
    content: [
      { type: 'text', text: 'часть1' },
      { type: 'text', text: 'часть2' },
    ],
  });
  assert.equal(openai.choices[0].message.content, 'часть1часть2');
});

test('fromAnthropicResponse: пустой/битый ответ → ошибка (loud fail)', () => {
  assert.throws(() => fromAnthropicResponse({}), /anthropic_response/i);
  assert.throws(() => fromAnthropicResponse({ content: [] }), /anthropic_response/i);
});