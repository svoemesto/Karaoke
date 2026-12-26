// Адаптер протокола anthropic → OpenAI chat/completions и обратно (minimax).
// Граница Karaoke — OpenAI-compatible (решение 4a + Q1а тикета 466): адаптация живёт
// ВНУТРИ фасада, Karaoke о не-OpenAI-протоколах не знает. Контракт: facade-api.md § 2.
'use strict';

const DEFAULT_MAX_TOKENS = 4096;

/**
 * Конвертирует OpenAI chat/completions тело в anthropic messages API тело.
 * system-сообщения выносятся в поле `system` (anthropic-спека), остальные — в `messages`.
 */
function toAnthropicRequest(openaiBody) {
  const messages = Array.isArray(openaiBody?.messages) ? openaiBody.messages : [];
  const systemParts = messages
    .filter((m) => m?.role === 'system')
    .map((m) => (typeof m?.content === 'string' ? m.content : ''))
    .filter(Boolean);
  const chatMessages = messages
    .filter((m) => m?.role !== 'system')
    .map((m) => ({ role: m?.role === 'assistant' ? 'assistant' : 'user', content: String(m?.content ?? '') }));
  const request = {
    model: openaiBody?.model,
    messages: chatMessages,
    max_tokens: openaiBody?.max_tokens ?? DEFAULT_MAX_TOKENS,
  };
  if (systemParts.length > 0) request.system = systemParts.join('\n');
  if (typeof openaiBody?.temperature === 'number') request.temperature = openaiBody.temperature;
  return request;
}

/**
 * Конвертирует ответ anthropic в OpenAI chat/completions форму.
 * Пустой/битый ответ → loud fail (anthropic_response), без тихих пустот.
 */
function fromAnthropicResponse(anthropicBody) {
  const blocks = Array.isArray(anthropicBody?.content) ? anthropicBody.content : [];
  const text = blocks
    .filter((b) => b?.type === 'text' && typeof b?.text === 'string')
    .map((b) => b.text)
    .join('');
  if (!text) {
    throw new Error('anthropic_response: пустой или некорректный ответ провайдера (anthropic)');
  }
  return {
    choices: [
      {
        message: {
          role: 'assistant',
          content: text.trim(),
        },
      },
    ],
  };
}

module.exports = { toAnthropicRequest, fromAnthropicResponse };