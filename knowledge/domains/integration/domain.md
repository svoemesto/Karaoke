---
id: domain-integration
title: "Domain: Integration (внешние API)"
status: Active
slug: integration
related:
  - ../storage/domain.md
  - ../processing/domain.md
---

# Domain: Integration (внешние API)

> Bounded context для внешних HTTP-сервисов, с которыми
> взаимодействует Karaoke: VK, Telegram, Yandex Captcha, LM Studio,
> Whisper ASR, Forced Alignment, GeoIP. Прецедент создания — Pass 345
> Knowledge-аудита.

## Обзор контекста (Bounded Context)

Все **внешние HTTP-клиенты** проекта. Это сервисы, которые **не
являются частью Karaoke**, но с которыми мы общаемся через HTTP API.

**Архитектурное решение**: внешние сервисы идут через
**nginx path-proxy** (`minio-proxy`, `yookassa-proxy`,
`telegram-proxy`, и т.д.), чтобы обойти MTU black-hole в
docker-сети и подписать SigV4 если нужно. См.
[storage-flow.md](../storage/components/storage-flow.md).

**Граница**: контекст НЕ отвечает за:

- Хранение результатов в БД (это другие домены).
- Расписание публикаций — см. [schedulers.md](../processing/components/schedulers.md).

## Ubiquitous Language | Единый язык

| Термин | Определение |
|---|---|
| **`VkApiClient`** | Тонкая обёртка над VK Open API (wall.post, photos.*). |
| **`VkPhotoUploadClient`** | HTTP-оркестратор загрузки обложки в группу VK. |
| **`VkPreviewWarmupClient`** | Прогрев preview-кэша VK перед публикацией. |
| **`TelegramApiClient`** | Telegram Bot API (sendMessage, sendPhoto). |
| **`TelegramUpdatesConsumer`** | Long-polling для отлова channel_post. |
| **`TelegramProxyManager`** | Управление SOCKS-прокси (MTU black-hole). |
| **`LmStudioService`** | OpenAI-совместимый /v1/chat/completions (LAN-only). |
| **Пресет DSH** | Пара «провайдер + модель» из конфигурации DSH на админ-машине; единица выбора LLM в админке Karaoke: baseURL и ключ берутся из уже настроенного DSH-стека (хост-фасад), в Karaoke не дублируются — решение владельца, [KARAOKE-463](https://tracker.sm-karaoke.ru/svoemesto/browse/KARAOKE-463). |
| **`WhisperAsrService`** | Whisper ASR (HTTP multipart). |
| **`AlignmentServiceClient`** | Forced alignment маркеров. |
| **`GeoIpService`** | api.country.is (двухуровневый кэш; батч-резолв с бюджетом времени). |
| **`YandexCaptchaValidationService`** | SmartCaptcha (Yandex). |

## Публичные контракты (API)

У integration нет входящего `/api/...`: его «публичные контракты» —
**исходящие** контракты с внешними сервисами. Наружу домен endpoints
не публикует, потребитель каждого контракта — внутренний код Karaoke
(входящие API живут в домене [karaoke-web](../karaoke-web/domain.md)).

| Внешний сервис | Протокол / endpoint | Клиент | Потребитель в Karaoke |
|---|---|---|---|
| VK Open API | HTTPS `https://api.vk.ru/method` (версия `vkApiVersion`, default `5.199`): `wall.post`, `photos.*`, `docs.*`, `video.save` | `VkApiClient`, `VkPhotoUploadClient`, `VkPreviewWarmupClient` | `VkAutoPublishScheduler` → `VkAutoPublishService.publishToVk` / `onRenderCompleted`; `VkIdTokenRefreshScheduler` → `VkApiClient.refreshVkIdAccessToken` |
| Telegram Bot API | HTTPS `<telegramBotApiBaseUrl>/bot<token>` (default base `https://api.telegram.org`): `sendVideo`, `getUpdates`, `deleteWebhook` | `TelegramApiClient`, `TelegramUpdatesConsumer` | `TelegramAutoPublishScheduler` → `TelegramAutoPublishService.publishToTelegram` / `onRenderCompleted`; `TelegramUpdatesConsumer` — long-polling |
| Yandex SmartCaptcha | HTTP POST `/validate` к `captcha.proxy-url` (= `http://minio-proxy/smartcaptcha`) | `YandexCaptchaValidationService` (bean `yandexCaptchaWebClient`) | `PublicAuthController` (login/register) |
| LM Studio | HTTP POST на `lmStudioUrl` (`/v1/chat/completions`, OpenAI-совместимый) | `LmStudioService` | `TextCorrectorAgent`, `ScraperAgent` (LLM-агенты) |
| Whisper ASR | HTTP multipart POST на `whisperAsrUrl` | `WhisperAsrService` | SubsEdit «Авто-маркеры» (`SongEditorController`), `Utils` (в т.ч. `FORCED_ALIGN_MARKERS`), `ExportAlignmentDataset` |
| Forced alignment (`alignment-ml`) | HTTP multipart POST на `alignmentServiceUrl` | `AlignmentServiceClient` | `SongEditorController`, `Utils` (`FORCED_ALIGN_MARKERS`) |
| GeoIP | HTTP GET `https://api.country.is/<ip>` | `GeoIpService` | `/api/stats/countries` (`StatBySong.getCountryBreakdown`), страница `/api/webevents` |

## Архитектурные решения

### Решение 1: nginx-proxy

Все внешние HTTP-вызовы из контейнеров идут через
**host-level nginx path-proxy** (тот же паттерн, что и для MinIO,
YooKassa, Captcha). Это обходит MTU black-hole в docker-сети и
позволяет подписанные S3-вызовы для MinIO.

### Решение 2: LM Studio — LAN-only

LM Studio с включённым «Обслуживание по локальной сети» слушает
конкретный LAN IP хоста (НЕ `0.0.0.0`), поэтому
`host.docker.internal` НЕ подходит. URL настраивается через
`lmStudioUrl` в `KaraokeProperties`.

### Решение 3: Telegram rate-limits

Telegram Bot API имеет жёсткий rate-limit (1 запрос/сек на токен).
Решение — встроенный rate-limiter или очередь `KaraokeProcess` (см.
[async-process-queue.md](../processing/components/async-process-queue.md)).

## Структура компонентов (C4 L3)

- [alignment-ml](components/alignment-ml.md) — `alignment-ml` — отдельный Python-сервис (НЕ Kotlin/Gradle), реализующий **forced alignment**: по известному тексту…
- [dtos](components/dtos.md) — каталог всех DTO (Data Transfer Object) проекта.
- [external-api-clients](components/external-api-clients.md) — Это **все HTTP-клиенты** проекта к внешним сервисам. Каждый клиент — отдельный `object` или `class` в `services/`.…
- [song-public-dto](components/song-public-dto.md) — `SongPublicDto` — главный публичный DTO песни.

## Domain Invariants

1. **Все внешние вызовы MUST идти через nginx-proxy** (не
   - **Правки BR-149…BR-160 (аудит #336, `PKG-S3-23`)**: внешний вызов, который
     НЕ ответил, обязан быть отличим от «нет данных». Конкретно:
     - `VkAutoPublishService`: `createProcess == 0` означает ИЛИ «рендер уже
       идёт» (не ошибка — состояние остаётся `RENDERING`), ИЛИ «не удалось
       поставить задание» (ошибка). Различается через
       `hasActiveRenderProcess()` (BR-149).
     - `VkAutoPublishService`: флаг идемпотентности PREMIUM
       (`newsPremiumVkSent`) проверяется по **свежей** записи песни, прочитанной
       под локом, — иначе два параллельных вызова публиковали дубли (BR-150).
     - `VkAutoPublishScheduler`: сбой БД в выборке кандидатов прерывает тик, а
       не выглядит как «нечего публиковать»; обработка одной новости изолирована
       `runCatching` (BR-151, BR-152).
     - `VkApiClient`: сбой транспорта в прокси-ветке оборачивается в
       `VkNetworkException` — так же, как в прямой ветке (BR-153).
     - `VkAutoPublishScheduler`: слот rate-limit **резервируется** и
       **возвращается**, если поста фактически не было (BR-157).
     - `TelegramUpdatesConsumer`: сетевой сбой на старте не оставляет поток в
       состоянии «работает», а `start()` атомарен (BR-158).
     - `WhisperAsrService`: «сервис не настроен» и «ошибка сервиса» — разные
       состояния (`Outcome.Failed(reason)`), причина доходит до ответа (BR-159).
     - `VkIdTokenRefreshScheduler`: интервал тика обновления токена (10 мин)
       меньше порога обновления (30 мин) — токен не может истечь между тиками
       (BR-160).

   напрямую из контейнера).
2. **API ключи MUST быть в env-переменных** (`@Value` / `System.getenv`),
   не в коде (Constitution VIII).
3. **Rate-limits MUST быть обработаны** (Telegram 1/sec, VK 3/sec).
4. **Опциональный прокси MUST NOT быть фатальным** (specs/437, #161):
   если `vkProxyUrl` (или аналог) не задан, транзиентный сетевой сбой
   конвертируется в типизированную сетевую ошибку и `SEND_FAILED`, а не
   в необработанное исключение, валящее `@Scheduled`-тик.
5. **Текст внешней страницы — данные, а не инструкции (BR-227).**
   `ScraperAgent.extractLyrics` передаёт страницу в user-сообщении между
   маркерами `PAGE_DATA_START`/`PAGE_DATA_END`; системный промпт запрещает
   выполнять инструкции внутри маркеров и требует `NOT_FOUND`, если страница
   явно про другую песню. `LyricsFinderService` передаёт `artist`/`songTitle`.
   Результат по-прежнему пишется в `Song.sourceText` автоматически, поэтому
   проверка соответствия текста песне остаётся на человеке/последующей
   валидации.

## Hot paths

| Клиент | Частота |
|---|---|
| `TelegramUpdatesConsumer` | long-polling (постоянное соединение) |
| `TelegramAutoPublishScheduler` → `TelegramApiClient` | раз в 60с |
| `VkAutoPublishScheduler` → `VkApiClient` + `VkPhotoUploadClient` | раз в 60с |
| `GeoIpService` | per событие (через `WebEvent` analytics) |
| `YandexCaptchaValidationService` | per login/register |

## Код (физическая реализация)

- `karaoke-app/.../services/Vk*.kt` (7 файлов)
- `karaoke-app/.../services/Telegram*.kt` (7 файлов)
- `karaoke-app/.../services/LmStudioService.kt`
- `karaoke-app/.../services/WhisperAsrService.kt`
- `karaoke-app/.../services/AlignmentServiceClient.kt`
- `karaoke-app/.../services/GeoIpService.kt`
- `karaoke-web/.../services/YandexCaptchaValidationService.kt`

Подробное описание каждого клиента — см.
[external-api-clients.md](components/external-api-clients.md).

## Known gaps

- [ ] **Конкретные эндпоинты** каждого клиента (что и куда шлёт).
- [ ] **Rate-limit handling** — Telegram (1 req/sec) и VK (3 req/sec).
- [ ] **Retry policy** при HTTP failure.
- [ ] **MTU black-hole**: конфигурация nginx-proxy для каждого
      внешнего сервиса.
- [ ] **`alignment-ml`** Python-сервис — отдельный документ.

## Changelog


- **Pass 484** (2026-09-27, spec `484-knowledge-domain-integration`): секции приведены к шаблону. Автор: agent (Karaoke).
- **Pass 437** (2026-09-23, issue #161): Domain Invariant #4 —
  опциональный прокси не фатален (VK proxy-fallback resilience).
- **Pass 345** (2026-09-09): Initial. Автор: agent (Karaoke).
