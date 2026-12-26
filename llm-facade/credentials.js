// Резолв ключей провайдеров по apiKeyEnv из refs ~/.dsh/.credentials.yaml и
// launch-environment (тот же механизм, что llm-pi-ai — research-465 § 1/§ 3).
// ЗНАЧЕНИЯ ключей не покидают хост: наружу отдаётся только keyConfigured-флаг
// (boolean). Значение возвращается ТОЛЬКО для внутреннего форварда на baseURL
// провайдера. Проммах → null (loud fail паттерн llm-pi-ai: MISSING_CREDENTIAL,
// без подхватывания постороннего ambient-ключа).
'use strict';

const fs = require('node:fs');
const YAML = require('yaml');

/**
 * Читает refs из ~/.dsh/.credentials.yaml (плоский mapping KEY: ***).
 * При недоступности файла — пустой объект (фасад продолжит работать с env-ключами;
 * недоступность.diag не блокирует /models — только keyConfigured=false).
 */
function loadCredentialsRefs(credentialsPath) {
  try {
    const text = fs.readFileSync(credentialsPath, 'utf8');
    const doc = YAML.parse(text);
    const refs = doc?.refs;
    return refs && typeof refs === 'object' ? refs : {};
  } catch (_e) {
    return {};
  }
}

/** Только boolean-факт «ключ установлен» — значение НЕ раскрывается (FR-004/SC-003). */
function keyConfigured(apiKeyEnv, refs, env) {
  if (!apiKeyEnv) return false;
  if (Object.prototype.hasOwnProperty.call(refs || {}, apiKeyEnv)) return true;
  if (env && Object.prototype.hasOwnProperty.call(env, apiKeyEnv)) return true;
  return false;
}

/** Значение ключа для внутреннего форварда; null при отсутствии (loud fail). */
function resolveKey(apiKeyEnv, refs, env) {
  if (!apiKeyEnv) return null;
  if (Object.prototype.hasOwnProperty.call(refs || {}, apiKeyEnv)) return refs[apiKeyEnv];
  if (env && Object.prototype.hasOwnProperty.call(env, apiKeyEnv)) return env[apiKeyEnv];
  return null;
}

module.exports = { loadCredentialsRefs, keyConfigured, resolveKey };