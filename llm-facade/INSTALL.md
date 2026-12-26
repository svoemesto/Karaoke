# INSTALL: хост-фасад DSH-провайдеров для Karaoke (llm-facade)

**Статус установки — действие владельца** (прецедент `deploy/admin-ip-allowlist.service`,
ADR local-0015). Агент пишет код/юнит; установка на nsa-i9 — по этому чеклисту.
Контракт: `specs/796-llm-provider-config/contracts/facade-api.md`.

## 1. Предварительные требования

- Хост nsa-i9, OS-пользователь `nsa` (фасад читает `~/.dsh/profiles/web/cordis.patch.yml`
  и `~/.dsh/.credentials.yaml` — только чтение refs; значения ключей НЕ копируются и НЕ
  логируются);
- Node.js >= 22 на хосте (проверено: v24.24.0, 2026-12-26);
- Порт 8096 свободен (проверено лидом: слушаются только 4000/4001/4002/40001);
- Bridge-адрес docker-сети Karaoke существует (интерфейс `br-1a4da22e080c`, 172.18.0.1/16 —
  проверено лидом).

## 2. Установка кода

```bash
sudo install -m 755 -d /usr/local/lib/llm-facade
sudo rsync -a --exclude node_modules --exclude config.yaml llm-facade/ /usr/local/lib/llm-facade/
cd /usr/local/lib/llm-facade && sudo npm install --omit=dev
```

## 3. Конфиг и токен (файл 600, секреты НЕ в репозитории)

```bash
sudo install -m 755 -d /etc/llm-facade
sudo cp /usr/local/lib/llm-facade/config.example.yaml /etc/llm-facade/config.yaml
sudo chmod 600 /etc/llm-facade/config.yaml
# Заполнить: bindAddress (bridge-адрес хоста), port (8096), token (сгенерировать:
# openssl rand -hex 32), пути dshConfigPath/credentialsPath.
# Токен также можно задать через /etc/llm-facade.env (LLM_FACADE_TOKEN=…, файл 600) —
# юнит читает его через EnvironmentFile; config.token приоритетнее env.
# Тот же токен указать в Karaoke: свойство llmFacadeToken (админка → /api/properties/setproperty,
# хранится в Karaoke.properties файл 600, BR-247).
sudo install -m 600 /dev/null /etc/llm-facade.env
```

## 4. ШАГ ПРИЁМКИ ВЛАДЕЛЬЦА: providerOverrides для opencode-go/minimax

В `/etc/llm-facade/config.yaml` секция `providerOverrides` — для провайдеров без
baseURL/протокола в cordis.patch.yml (каталог pi-ai, research-465 § 1):
- `minimax`: protocol `anthropic`, baseURL `https://api.minimax.io/anthropic` (пример уже
  в config.example.yaml — проверить против каталога pi-ai);
- `opencode-go`: protocol/baseURL — из каталога pi-ai (installed provider); заполнить.
**До заполнения** соответствующие провайдеры честно отдают `501 «протокол не
поддерживается»` — НЕ молчный fallback (FR-005, edge case спеки).

## 5. Юнит и запуск

```bash
sudo cp /usr/local/lib/llm-facade/llm-facade.service /etc/systemd/system/llm-facade.service
sudo systemctl daemon-reload
sudo systemctl enable --now llm-facade
systemctl status llm-facade
```

## 6. Проверка (acceptance)

```bash
# health (без токена):
curl -s http://127.0.0.1:8096/health
# список провайдеров (токен из /etc/llm-facade.env; значение НЕ выводить в общий журнал):
curl -s -H "X-Facade-Token: $LLM_FACADE_TOKEN" http://127.0.0.1:8096/models | python3 -m json.tool
# из контейнера Karaoke (bridge-адрес):
docker exec karaoke-app curl -s -H "X-Facade-Token: …" http://172.18.0.1:8096/health
# прокси-вызов (см. quickstart.md сценарий 3):
curl -s -X POST http://127.0.0.1:8096/v1/chat/completions \
  -H "X-Facade-Token: $LLM_FACADE_TOKEN" -H "X-Facade-Provider: lmstudio" \
  -H 'Content-Type: application/json' \
  -d '{"model":"<strata-model-id>","messages":[{"role":"user","content":"привет"}],"stream":false}'
```

Ожидаемый результат: `/health` → 200; `/models` → providers[] совпадает с DSH-конфиг
(6 провайдеров), `keyConfigured` — булевы факты, значения ключей отсутствуют; прокси →
OpenAI-форма ответа (FR-012 для lmstudio/nsa-server — LiteLLM-бэкенд).

## 7. Откат

```bash
sudo systemctl disable --now llm-facade
sudo rm /etc/systemd/system/llm-facade.service
sudo systemctl daemon-reload
# /etc/llm-facade и /usr/local/lib/llm-facade — по усмотрению владельца (содержат токен).
```