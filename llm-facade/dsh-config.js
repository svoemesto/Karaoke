// Парсинг ~/.dsh/profiles/web/cordis.patch.yml (плагин llm-pi-ai, секция config.providers)
// → ProviderProfile[] (specs/796-llm-provider-config/data-model.md § 1–2).
// Stateless: перечитывается на каждый запрос (FR-013 — один источник, дрейфа нет,
// решение 466 Q3а). YAML-парсер — пакет `yaml` (НЕ grep; research-464 § 5).
// Значения ключей НИКОГДА не извлекаются: только имена apiKeyEnv (FR-004).
'use strict';

const YAML = require('yaml');

const PLUGIN_ID = 'llm-pi-ai';
const PLUGIN_NAME = '@deepseek-ai/dsh-llm-pi-ai';

/**
 * Разбирает YAML-текст cordis.patch.yml в список ProviderProfile.
 * @param {string} yamlText содержимое cordis.patch.yml
 * @param {object} overrides providerOverrides из конфига фасада: {key: {protocol, baseURL}}
 * @returns {Array<{key, displayName, protocol, baseURL, apiKeyEnv, models, timeoutMs, streamIdleTimeoutMs}>}
 * @throws {Error} dsh_config_parse_error при битом YAML; при отсутствии секции llm-pi-ai/providers
 */
function parseProviders(yamlText, overrides = {}) {
  let doc;
  try {
    doc = YAML.parse(yamlText);
  } catch (e) {
    throw new Error(`dsh_config_parse_error: битый YAML — ${e.message}`);
  }
  // Фактическая структура cordis.patch.yml (research-462/465 + живой конфиг): верхний
  // уровень — СПИСОК патч-записей (не dict с ключом plugins). Запись плагина — элемент
  // списка с id/name (+ config.providers); плагин также может быть вложен в `insert:`
  // список записи. Dict-форма { plugins: [...] } поддерживается для совместимости.
  const candidates = Array.isArray(doc)
    ? doc
    : Array.isArray(doc?.plugins)
      ? doc.plugins
      : [];
  const plugin =
    candidates.find((p) => p && (p.id === PLUGIN_ID || p.name === PLUGIN_NAME)) ??
    candidates
      .flatMap((p) => (Array.isArray(p?.insert) ? p.insert : []))
      .find((p) => p && (p.id === PLUGIN_ID || p.name === PLUGIN_NAME));
  if (!plugin) {
    throw new Error('dsh_config_parse_error: плагин llm-pi-ai (@deepseek-ai/dsh-llm-pi-ai) не найден в конфиге');
  }
  const providers = plugin?.config?.providers;
  if (!providers || typeof providers !== 'object') {
    throw new Error('dsh_config_parse_error: секция config.providers плагина llm-pi-ai не найдена');
  }
  return Object.entries(providers).map(([key, entry]) => {
    const override = overrides[key] || {};
    const models = Array.isArray(entry?.models)
      ? entry.models.map((m) => ({
          id: m?.id,
          name: m?.name ?? m?.id,
          contextWindow: m?.contextWindow ?? null,
          maxTokens: m?.maxTokens ?? null,
          input: Array.isArray(m?.input) ? m.input : null,
        }))
      : [];
    return {
      key,
      displayName: entry?.displayName || key,
      protocol: entry?.api || override.protocol || 'unknown',
      baseURL: entry?.baseURL || override.baseURL || undefined,
      apiKeyEnv: entry?.apiKeyEnv || undefined,
      models,
      timeoutMs: entry?.timeoutMs ?? null,
      streamIdleTimeoutMs: entry?.streamIdleTimeoutMs ?? null,
    };
  });
}

module.exports = { parseProviders };