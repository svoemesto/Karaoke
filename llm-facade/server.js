// Хост-фасад DSH-провайдеров для Karaoke — HTTP-сервис.
// Контракт: specs/796-llm-provider-config/contracts/facade-api.md.
//   GET  /health              — без токена (мониторинг/приёмка)
//   GET  /models              — X-Facade-Token; парсинг cordis.patch.yml НАЖИВУ (FR-002/FR-013)
//   POST /v1/chat/completions — X-Facade-Token + X-Facade-Provider; форвард/адаптер (FR-005/FR-012)
// Auth: shared secret X-Facade-Token, constant-time сверка (FR-006, решение 466 Q2а).
// Bind: bridge-адрес docker-сети Karaoke (127.0.0.1 хоста контейнеру недостижим — research-462).
// Значения ключей не попадают ни в ответы, ни в журнал (FR-004; паттерн llm-pi-ai loud fail).
'use strict';

const http = require('node:http');
const crypto = require('node:crypto');
const fs = require('node:fs');
const YAML = require('yaml');
const { parseProviders } = require('./dsh-config.js');
const { loadCredentialsRefs, keyConfigured, resolveKey } = require('./credentials.js');
const { toAnthropicRequest, fromAnthropicResponse } = require('./adapters/anthropic.js');

// ---------------------------------------------------------------------------
// Чистые функции (export для node --test; TDD tasks.md T005)
// ---------------------------------------------------------------------------

/** Constant-time сверка токена; fail loud при незаданном токене фасада. */
function verifyToken(provided, expected) {
  if (typeof expected !== 'string' || expected.length === 0) return false;
  if (typeof provided !== 'string' || provided.length === 0) return false;
  if (provided.length !== expected.length) return false;
  try {
    return crypto.timingSafeEqual(Buffer.from(provided), Buffer.from(expected));
  } catch (_e) {
    return false;
  }
}

/** Маршрутизация провайдера: forward (openai-completions, вкл. LiteLLM-бэкенд lmstudio/nsa-server),
 *  anthropic (адаптер), unsupported (честный 501 — НЕ молчный fallback). */
function routeProvider(profile) {
  if (profile?.protocol === 'anthropic' && profile?.baseURL) {
    return { kind: 'anthropic', baseURL: profile.baseURL };
  }
  if (profile?.protocol === 'openai-completions' && profile?.baseURL) {
    return { kind: 'forward', baseURL: profile.baseURL };
  }
  return { kind: 'unsupported' };
}

/** Валидация тела запроса: stream=true — честная граница scope (клиент шлёт stream=false). */
function validateChatRequest(body) {
  if (!body || typeof body !== 'object') return { ok: false, status: 400, error: 'invalid body' };
  if (typeof body.model !== 'string' || body.model.length === 0) {
    return { ok: false, status: 400, error: 'invalid body: model обязателен' };
  }
  if (!Array.isArray(body.messages) || body.messages.length === 0) {
    return { ok: false, status: 400, error: 'invalid body: messages обязателен и не пуст' };
  }
  if (body.stream === true) {
    return { ok: false, status: 400, error: 'stream=true не поддерживается фасадом (scope фичи: stream=false)' };
  }
  return { ok: true };
}

/** Карта ошибок апстрима: MISSING_CREDENTIAL → 409; прочее (сеть/таймаут/5xx) → 502. */
function mapUpstreamError(code, provider) {
  if (code === 'MISSING_CREDENTIAL') {
    return { status: 409, error: 'provider_credential_missing', provider };
  }
  return { status: 502, error: 'provider_unavailable', provider };
}

// ---------------------------------------------------------------------------
// Конфиг фасада
// ---------------------------------------------------------------------------

function loadConfig() {
  const configPath = process.env.LLM_FACADE_CONFIG || 'config.yaml';
  let config = {};
  try {
    config = YAML.parse(fs.readFileSync(configPath, 'utf8')) || {};
  } catch (_e) {
    config = {};
  }
  // Токен: config.token приоритетнее env LLM_FACADE_TOKEN (юнит читает EnvironmentFile).
  const token = (typeof config.token === 'string' && config.token.length > 0 ? config.token : process.env.LLM_FACADE_TOKEN) || '';
  return {
    bindAddress: config.bindAddress || '127.0.0.1',
    port: Number(config.port) || 8096,
    token,
    dshConfigPath: config.dshConfigPath || '~/.dsh/profiles/web/cordis.patch.yml',
    credentialsPath: config.credentialsPath || '~/.dsh/.credentials.yaml',
    defaultTimeoutMs: Number(config.defaultTimeoutMs) || 120000,
    providerOverrides: config.providerOverrides || {},
  };
}

function expandHome(p) {
  if (typeof p === 'string' && p.startsWith('~')) {
    return p.replace(/^~/, process.env.HOME || '');
  }
  return p;
}

// ---------------------------------------------------------------------------
// HTTP-сервер
// ---------------------------------------------------------------------------

function sendJson(res, status, payload) {
  const body = JSON.stringify(payload);
  res.writeHead(status, { 'Content-Type': 'application/json' });
  res.end(body);
}

function authenticate(req, config) {
  return verifyToken(req.headers['x-facade-token'], config.token);
}

function createServer(config) {
  return http.createServer(async (req, res) => {
    const url = new URL(req.url, `http://${req.headers.host || 'localhost'}`);

    // GET /health — без токена (мониторинг/приёмка).
    if (req.method === 'GET' && url.pathname === '/health') {
      return sendJson(res, 200, { status: 'ok' });
    }

    if (!authenticate(req, config)) {
      return sendJson(res, 401, { error: 'unauthorized', detail: 'требуется X-Facade-Token' });
    }

    // GET /models — парсинг cordis.patch.yml НАЖИВУ (stateless, FR-013).
    if (req.method === 'GET' && url.pathname === '/models') {
      try {
        const text = fs.readFileSync(expandHome(config.dshConfigPath), 'utf8');
        const providers = parseProviders(text, config.providerOverrides);
        const refs = loadCredentialsRefs(expandHome(config.credentialsPath));
        const payload = {
          providers: providers.map((p) => ({
            key: p.key,
            displayName: p.displayName,
            protocol: p.protocol,
            baseURL: p.baseURL ?? null,
            keyConfigured: keyConfigured(p.apiKeyEnv, refs, process.env),
            models: p.models,
          })),
        };
        return sendJson(res, 200, payload);
      } catch (e) {
        if (/dsh_config_parse_error/.test(e.message)) {
          return sendJson(res, 500, { error: 'dsh_config_parse_error', detail: e.message });
        }
        return sendJson(res, 503, { error: 'dsh_config_unavailable', detail: e.message });
      }
    }

    // POST /v1/chat/completions — прокси с X-Facade-Provider.
    if (req.method === 'POST' && url.pathname === '/v1/chat/completions') {
      let body;
      try {
        const chunks = [];
        for await (const chunk of req) chunks.push(chunk);
        body = JSON.parse(Buffer.concat(chunks).toString('utf8'));
      } catch (_e) {
        return sendJson(res, 400, { error: 'invalid body' });
      }
      const validation = validateChatRequest(body);
      if (!validation.ok) return sendJson(res, validation.status, { error: validation.error });

      let providers;
      try {
        const text = fs.readFileSync(expandHome(config.dshConfigPath), 'utf8');
        providers = parseProviders(text, config.providerOverrides);
      } catch (e) {
        return sendJson(res, /dsh_config_parse_error/.test(e.message) ? 500 : 503, {
          error: /dsh_config_parse_error/.test(e.message) ? 'dsh_config_parse_error' : 'dsh_config_unavailable',
          detail: e.message,
        });
      }

      const providerKey = req.headers['x-facade-provider'];
      const profile = providers.find((p) => p.key === providerKey);
      if (!profile) {
        return sendJson(res, 404, { error: 'provider_not_found', provider: providerKey });
      }

      const refs = loadCredentialsRefs(expandHome(config.credentialsPath));
      const apiKey = resolveKey(profile.apiKeyEnv, refs, process.env);
      if (!apiKey) {
        return sendJson(res, 409, {
          error: 'provider_credential_missing',
          provider: profile.key,
          detail: 'ключ провайдера отсутствует в DSH-credentials (apiKeyEnv не резолвится)',
        });
      }

      const route = routeProvider(profile);
      if (route.kind === 'unsupported') {
        return sendJson(res, 501, {
          error: 'protocol_not_supported',
          provider: profile.key,
          detail: 'протокол/baseURL провайдера не объявлены (providerOverrides не заполнены) — честная ошибка, не fallback',
        });
      }

      const timeoutMs = profile.timeoutMs || config.defaultTimeoutMs;
      const controller = new AbortController();
      const timer = setTimeout(() => controller.abort(), timeoutMs);
      try {
        if (route.kind === 'anthropic') {
          const anthropicRequest = toAnthropicRequest(body);
          const upstream = await fetch(`${route.baseURL.replace(/\/$/, '')}/v1/messages`, {
            method: 'POST',
            headers: {
              'Content-Type': 'application/json',
              'x-api-key': apiKey,
              'anthropic-version': '2023-06-01',
            },
            body: JSON.stringify(anthropicRequest),
            signal: controller.signal,
          });
          if (!upstream.ok) {
            const mapped = mapUpstreamError('UPSTREAM_' + upstream.status, profile.key);
            return sendJson(res, mapped.status, { ...mapped, detail: `upstream ${upstream.status}` });
          }
          const anthropicBody = await upstream.json();
          const openaiBody = fromAnthropicResponse(anthropicBody);
          return sendJson(res, 200, openaiBody);
        }
        // forward: openai-completions (вкл. lmstudio/nsa-server → LiteLLM-бэкенд, FR-012)
        const upstream = await fetch(`${route.baseURL.replace(/\/$/, '')}/chat/completions`, {
          method: 'POST',
          headers: {
            'Content-Type': 'application/json',
            Authorization: `Bearer ${apiKey}`,
          },
          body: JSON.stringify(body),
          signal: controller.signal,
        });
        if (!upstream.ok) {
          const mapped = mapUpstreamError('UPSTREAM_' + upstream.status, profile.key);
          return sendJson(res, mapped.status, { ...mapped, detail: `upstream ${upstream.status}` });
        }
        const text = await upstream.text();
        res.writeHead(200, { 'Content-Type': 'application/json' });
        return res.end(text);
      } catch (e) {
        const mapped = mapUpstreamError(e.name === 'AbortError' ? 'TIMEOUT' : 'NETWORK', profile.key);
        return sendJson(res, mapped.status, { ...mapped, detail: e.message });
      } finally {
        clearTimeout(timer);
      }
    }

    return sendJson(res, 404, { error: 'not_found' });
  });
}

function start() {
  const config = loadConfig();
  if (!config.token) {
    console.error('llm-facade: токен не задан (config.token или LLM_FACADE_TOKEN) — фасад не аутентифицирует запросы');
  }
  const server = createServer(config);
  server.listen(config.port, config.bindAddress, () => {
    console.log(`llm-facade: слушает ${config.bindAddress}:${config.port}`);
  });
}

module.exports = { verifyToken, routeProvider, validateChatRequest, mapUpstreamError, createServer, loadConfig };

if (require.main === module) {
  start();
}