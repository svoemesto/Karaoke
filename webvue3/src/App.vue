<!-- webvue3/src/App.vue -->
<template>
  <BApp>
    <router-view v-if="route.path.startsWith('/player')" />
    <div v-else class="app-root">
      <!-- Основной контейнер с двумя колонками -->
      <div class="app-container">
        <!-- Левая колонка для навигации -->
        <div class="app-sidebar">
          <ul class="nav nav-pills flex-column">
            <!-- Добавлен flex-column -->
            <li class="nav-item"><router-link class="nav-link" to="/">Главная</router-link></li>
            <li class="nav-item"><router-link class="nav-link" to="/songs">Песни</router-link></li>
            <li class="nav-item">
              <router-link class="nav-link" to="/publish">Публикации</router-link>
            </li>
            <li class="nav-item">
              <router-link class="nav-link authors-nav-link" to="/authors">
                Авторы
                <span v-if="authorsWithNewAlbumCount > 0" class="authors-nav-badge">{{
                  authorsWithNewAlbumCount
                }}</span>
              </router-link>
            </li>
            <li class="nav-item">
              <router-link class="nav-link" to="/albums">Альбомы</router-link>
            </li>
            <li class="nav-item">
              <router-link class="nav-link" to="/pictures">Картинки</router-link>
            </li>
            <li class="nav-item">
              <router-link class="nav-link" to="/processes">Процессы</router-link>
            </li>
            <li class="nav-item">
              <router-link class="nav-link" to="/properties">Настройки</router-link>
            </li>
            <li class="nav-item">
              <router-link class="nav-link" to="/llm">LLM</router-link>
            </li>
            <li class="nav-item">
              <router-link class="nav-link" to="/dictionaries">Словари</router-link>
            </li>
            <li class="nav-item"><router-link class="nav-link" to="/news">Новости</router-link></li>
            <li class="nav-item">
              <router-link class="nav-link" to="/publish-templates">Шаблоны публикаций</router-link>
            </li>
            <li class="nav-item">
              <router-link class="nav-link chat-nav-link" to="/chat">
                Чат
                <span v-if="chatUnreadTotal > 0" class="chat-nav-badge">{{ chatUnreadTotal }}</span>
              </router-link>
            </li>
            <li class="nav-item">
              <router-link class="nav-link" to="/siteusers">Пользователи сайта</router-link>
            </li>
            <li class="nav-item">
              <router-link class="nav-link" to="/subscriptions">Подписки</router-link>
            </li>
            <li class="nav-item">
              <router-link class="nav-link" to="/listeninghistory"
                >История прослушиваний</router-link
              >
            </li>
            <li class="nav-item">
              <router-link class="nav-link" to="/sharelinks">Временные ссылки</router-link>
            </li>
            <li class="nav-item">
              <router-link class="nav-link" to="/stemjobs">Минусовки</router-link>
            </li>
            <li class="nav-item">
              <router-link class="nav-link" to="/yandex-music">Яндекс.Музыка</router-link>
            </li>
            <li class="nav-item">
              <router-link class="nav-link" to="/siteplaylists">Плейлисты</router-link>
            </li>
            <li class="nav-item">
              <router-link class="nav-link songeditor-nav-link" to="/songeditor">
                Задания редактора
                <span v-if="submittedAssignmentsCount > 0" class="songeditor-nav-badge">{{
                  submittedAssignmentsCount
                }}</span>
              </router-link>
            </li>
            <li class="nav-item">
              <router-link class="nav-link" to="/publicsettings">Настройки сайта</router-link>
            </li>
            <li class="nav-item">
              <router-link class="nav-link" to="/tariffs">Тарифы</router-link>
            </li>
            <li class="nav-item">
              <router-link class="nav-link" to="/promotions">Акции</router-link>
            </li>
            <li class="nav-item">
              <router-link class="nav-link" to="/sponsrsync">Sponsr-синхронизация</router-link>
            </li>
            <li class="nav-item">
              <router-link class="nav-link" to="/stats">Статистика</router-link>
            </li>
            <li class="nav-item">
              <router-link class="nav-link" to="/sync">Синхронизация БД</router-link>
            </li>
          </ul>
        </div>

        <!-- Правая колонка для основного контента -->
        <div class="app-main-content">
          <div class="app-header-right">
            <!-- Добавлен контейнер для правого верхнего угла -->
            <BackendConsole />
            <ProcessWorker :hide-button="true" :excluded-thread-id="[0]" />
            <div class="start-stop-and-limit-group">
              <ProcessWorker :hide-button="false" :included-thread-id="[0]" />
              <ResourceLimitToggle />
              <MonitorLight />
              <ChatNotifyButton />
            </div>
          </div>
          <router-view />
        </div>
      </div>
    </div>
  </BApp>
</template>

<script setup>
import { useRoute } from 'vue-router'
import ProcessWorker from './components/Common/ProcessWorker.vue'
import BackendConsole from './components/Common/BackendConsole.vue'
import ResourceLimitToggle from './components/Common/ResourceLimitToggle.vue'
import MonitorLight from './components/Common/Monitor/MonitorLight.vue'
import ChatNotifyButton from './components/Chat/ChatNotifyButton.vue'
import { BApp } from 'bootstrap-vue-next'
const route = useRoute()
</script>

<script>
import { EventSourcePolyfill } from 'event-source-polyfill'
import { useToast } from 'bootstrap-vue-next'
import { h } from 'vue'
import { getTabId } from './lib/utils.js'

const SSE_RECONNECT_DELAY_MS = 4000
// «Чат с автором проекта» живёт на PROD-БД (см. Chat/store.js) — сообщения от пользователей создаёт
// karaoke-web, а не karaoke-app, поэтому save() не шлёт SSE-уведомление и обновлять бейдж приходится
// периодическим опросом (не привязан к SSE-соединению выше).
const CHAT_UNREAD_POLL_INTERVAL_MS = 20000
// Бейдж заданий редактора «на проверке» — тот же приём, что и у чата (отдельный опрос, не завязан на
// SSE-канал MONITOR_ALERTS выше).
const SONGEDITOR_SUBMITTED_POLL_INTERVAL_MS = 20000
// Бейдж «новые альбомы» в пункте меню «Авторы» — тот же приём (отдельный опрос, 20 сек). По образцу
// чата и заданий редактора; при падении сети предыдущее значение сохраняется (FR-010).
const AUTHORS_NEW_ALBUMS_POLL_INTERVAL_MS = 20000

/**
 * Корневой компонент админ-SPA (Vue 3 + Bootstrap-vue-next + Vuex).
 *
 * Отвечает за:
 * - **Layout**: левая навигация (sidebar) + основной контейнер для `router-view`.
 * - **SSE-подключение**: `connectSse()` к `EventSourcePolyfill` (HTTP-Streaming
 *   fallback для прокси, которые не поддерживают `text/event-stream`),
 *   авто-reconnect с экспоненциальной задержкой (`SSE_RECONNECT_DELAY_MS`).
 *   Получает события типов `RECORD_CHANGE`, `RECORD_ADD`, `RECORD_DELETE`,
 *   `CRUD`, `SYNC`, `HEALTH_REPORTS`, `MONITOR_ALERTS`, `PROCESS_*`.
 * - **Навигация-гард**: для роутов `/player` используется отдельный
 *   `router-view` (полноэкранный плеер), для остальных — основной layout.
 * - **Глобальные bootstrap-данные**: подгружает `PropertiesStore`,
 *   `SiteUserStore` (авторизация), `StatsStore` (бейджи) при старте.
 *
 * Использует Vuex-модули:
 * - `auth` — текущий пользователь, логин/логаут.
 * - `chat` — непрочитанные сообщения чата.
 *
 * SSE-конфигурация: `KaraokeEventStreamer` (см. backend `SseNotificationService`).
 *
 * @see AGENTS.md
 */
export default {
  data() {
    return {
      msgServer: null,
      sseReconnectTimer: null,
      chatUnreadPollTimer: null,
      submittedAssignmentsPollTimer: null,
      authorsWithNewAlbumPollTimer: null,
    }
  },
  computed: {
    chatUnreadTotal() {
      return this.$store.getters.getChatUnreadTotal
    },
    submittedAssignmentsCount() {
      return this.$store.getters.getSubmittedAssignmentsCount
    },
    // Бейдж «новые альбомы» в пункте меню «Авторы» — по образцу chatUnreadTotal/submittedAssignmentsCount.
    // Источник: store/modules/Authors → getAuthorsWithNewAlbumCount, обновляется polling-ом
    // каждые 20 сек через action loadAuthorsWithNewAlbumCount (см. mounted/beforeUnmount ниже).
    authorsWithNewAlbumCount() {
      return this.$store.getters.getAuthorsWithNewAlbumCount
    },
  },
  async mounted() {
    console.log('APP mounted')
    const { create } = useToast()
    this.connectSse(create)

    // BR-369: polling-таймеры создаются ДО восстановления настроек. Раньше восстановление
    // шло первым и состояло из 13 последовательных `await getWebvueProp(...)` без
    // try/catch: любой отказ `/api/getwebvueprop` обрывал хук mounted ДО создания
    // таймеров — бейджи чата/заданий/новых альбомов не обновлялись до перезагрузки
    // страницы, а пользователь не видел ошибки.
    this.$store.dispatch('loadChatUnreadCount')
    this.chatUnreadPollTimer = setInterval(
      () => this.$store.dispatch('loadChatUnreadCount'),
      CHAT_UNREAD_POLL_INTERVAL_MS,
    )

    this.$store.dispatch('loadSubmittedAssignmentsCount')
    this.submittedAssignmentsPollTimer = setInterval(
      () => this.$store.dispatch('loadSubmittedAssignmentsCount'),
      SONGEDITOR_SUBMITTED_POLL_INTERVAL_MS,
    )

    this.$store.dispatch('loadAuthorsWithNewAlbumCount')
    this.authorsWithNewAlbumPollTimer = setInterval(
      () => this.$store.dispatch('loadAuthorsWithNewAlbumCount'),
      AUTHORS_NEW_ALBUMS_POLL_INTERVAL_MS,
    )

    await this.restoreLastSettings()
  },
  /**
   * BR-369 / BR-097: восстановление настроек админки при старте SPA.
   *
   * Значения читаются ПАРАЛЛЕЛЬНО (Promise.allSettled) — 13 последовательных RTT
   * на старте сменяются одним ожиданием. Отказ одного запроса не мешает остальным:
   * `allSettled` не прерывается, а значение по умолчанию остаётся в state.
   *
   * BR-097: значения кладутся в state мутацией `restoreLastSettings` — БЕЗ записи
   * на сервер. Раньше App.vue диспатчил `setLast*` для каждого значения, а те
   * мутации писали `POST /api/setwebvueprop` — 13 лишних POST-записей тех же самых
   * значений при каждой загрузке SPA.
   *
   * @returns {Promise<void>}
   */
  async restoreLastSettings() {
    const settings = [
      ['lastSettingType', 'COMMENT'],
      ['lastSettingValue', 'Комментарий'],
      ['lastPriorLyrics', '1'],
      ['lastPriorKaraoke', '0'],
      ['lastPriorChords', ''],
      ['lastPriorMelody', ''],
      ['lastPriorDemo', ''],
      ['lastThreadId', '0'],
      ['lastPriorCodeLyrics', '10'],
      ['lastPriorCodeKaraoke', '10'],
      ['lastPriorDemucs', '-1'],
      // BR-442: отдельный ключ приоритета SHEETSAGE (не переиспользуется demucs).
      ['lastPriorSheetsage', '-1'],
      ['lastPriorForcedAlign', '-1'],
      ['lastPriorSymlinks', '-1'],
      ['lastPriorSmartCopy', '-1'],
    ]
    try {
      const results = await Promise.allSettled(
        settings.map(([key, defaultValue]) => this.$store.getters.getWebvueProp(key, defaultValue)),
      )
      const values = {}
      settings.forEach(([key], index) => {
        const result = results[index]
        if (result.status === 'fulfilled') values[key] = result.value
      })
      this.$store.dispatch('restoreLastSettings', values)
    } catch (error) {
      // Настройки — не критичны: админка должна работать и без них.
      console.error('Не удалось восстановить настройки админки:', error)
    }
  },
  beforeUnmount() {
    if (this.sseReconnectTimer) {
      clearTimeout(this.sseReconnectTimer)
      this.sseReconnectTimer = null
    }
    this.msgServer?.close()
    if (this.chatUnreadPollTimer) {
      clearInterval(this.chatUnreadPollTimer)
      this.chatUnreadPollTimer = null
    }
    if (this.submittedAssignmentsPollTimer) {
      clearInterval(this.submittedAssignmentsPollTimer)
      this.submittedAssignmentsPollTimer = null
    }
    if (this.authorsWithNewAlbumPollTimer) {
      clearInterval(this.authorsWithNewAlbumPollTimer)
      this.authorsWithNewAlbumPollTimer = null
    }
  },
  methods: {
    connectSse(create) {
      // У каждой вкладки свой tabId (см. getTabId()) - сервер держит по нему отдельный SSE-канал
      // (см. TabIdFilter/SseNotificationService в karaoke-app) вместо общего на всё приложение.
      const msgServer = new EventSourcePolyfill(
        `/api/subscribe?tabId=${encodeURIComponent(getTabId())}`,
        {
          heartbeatTimeout: 30000, // > серверного heartbeat (15с), < дефолта полифилла (45с)
        },
      )
      msgServer.addEventListener(
        'user',
        (event) => {
          this.userEvent(JSON.parse(event.data).payload, create)
        },
        false,
      )
      msgServer.onerror = () => {
        if (msgServer.readyState === msgServer.CLOSED) {
          this.scheduleSseReconnect(create)
        }
      }
      this.msgServer = msgServer
    },
    scheduleSseReconnect(create) {
      if (this.sseReconnectTimer) return
      this.sseReconnectTimer = setTimeout(() => {
        this.sseReconnectTimer = null
        this.connectSse(create)
      }, SSE_RECONNECT_DELAY_MS)
    },
    userEvent(userEvent, create) {
      switch (userEvent.type) {
        case 'RECORD_CHANGE': {
          switch (userEvent.data.tableName) {
            case 'tbl_songs': {
              this.updateSongByUserEvent(userEvent.data)
              break
            }
            case 'tbl_processes': {
              this.updateProcessByUserEvent(userEvent.data)
              break
            }
            default: {
              console.log('Обновление неизвестной таблицы: ', userEvent.data.tableName)
            }
          }
          break
        }
        case 'RECORD_ADD': {
          switch (userEvent.data.tableName) {
            case 'tbl_songs': {
              this.addSongByUserEvent(userEvent.data)
              break
            }
            case 'tbl_processes': {
              this.addProcessByUserEvent(userEvent.data)
              break
            }
            default: {
              console.log('Добавление записи неизвестной таблицы: ', userEvent.data.tableName)
            }
          }
          break
        }
        case 'RECORD_DELETE': {
          switch (userEvent.data.tableName) {
            case 'tbl_songs': {
              this.deleteSongByUserEvent(userEvent.data)
              break
            }
            case 'tbl_processes': {
              this.deleteProcessByUserEvent(userEvent.data)
              break
            }
            default: {
              console.log('Удаление записи из неизвестной таблицы: ', userEvent.data.tableName)
            }
          }
          break
        }
        case 'PROCESS_WORKER_STATE': {
          this.updateProcessWorkerStateByUserEvent(userEvent.data)
          break
        }
        case 'PROCESS_COUNT_WAITING': {
          this.setCountWaiting(userEvent.data)
          break
        }
        // specs/118 #397: отдельный SSE-канал для размера cache-очереди.
        // Аналог PROCESS_COUNT_WAITING, но другая структура данных
        // (cacheQueueSize вместо countWaiting). Не смешиваем с PROCESS_COUNT_WAITING.
        case 'CACHE_QUEUE_SIZE': {
          this.setCacheQueueSize(userEvent.data)
          break
        }
        case 'MESSAGE': {
          this.showMessageByUserEvent(userEvent.data, create)
          break
        }
        case 'ERROR': {
          this.showErrorByUserEvent(userEvent.data, create)
          break
        }
        case 'DUMMY': {
          console.log('DUMMY MESSAGE')
          break
        }
        case 'LOG': {
          this.logMessageByUserEvent(userEvent.data)
          break
        }
        case 'CRUD': {
          this.crudMessageByUserEvent(userEvent.data, create)
          break
        }
        case 'SYNC': {
          this.syncMessageByUserEvent(userEvent.data, create)
          break
        }
        case 'HEALTH_REPORTS': {
          this.healthReportMessageByUserEvent(userEvent.data)
          break
        }
        // specs/129-hrpool-badge (OpenProject #129): размер пула HealthReportBatchPool.
        // Рассылается через SNS при каждом изменении queueSize (с подавлением дублей).
        case 'HEALTH_REPORT_POOL_COUNT': {
          this.setHealthReportPoolCount(userEvent.data)
          break
        }
        // specs/132-hrwaiting-pool (OpenProject #132): размер реального пула
        // WAITING-задач HealthReportBatchPool.waitingQueue (второй пул, 20 worker'ов).
        // Рассылается через SNS при каждом изменении (с подавлением дублей).
        case 'HEALTH_REPORT_WAITING_POOL_SIZE': {
          this.setHealthReportWaitingPoolSize(userEvent.data)
          break
        }
        case 'MONITOR_ALERTS': {
          this.$store.dispatch('monitorAlertsByUserEvent', userEvent.data)
          break
        }
        case 'MASS_SEARCH_SUMMARY': {
          // specs/316-search-timeout-configurable (FR-010, rev 3): сводка массового поиска текста.
          // create — toast-callback (прецедент case 'MESSAGE'); НЕ литерал (RC-3).
          this.massSearchSummaryByUserEvent(userEvent.data, create)
          break
        }
        case 'YANDEX_MUSIC_DOWNLOAD': {
          // KARAOKE-480 (спека 800, FR-022): завершение/ошибка загрузки альбома Яндекс.Музыки.
          this.yandexMusicByUserEvent(userEvent.data, create)
          break
        }
        default: {
          console.log('Неизвестный тип события: ', userEvent.type)
        }
      }
    },

    yandexMusicByUserEvent(data, create) {
      // Обновляет Vuex-стор страницы /yandex-music и показывает уведомление.
      this.$store.dispatch('ymSseUpdate', data)
      const body = `Альбом «${data.albumTitle}»: скачано ${data.downloaded}, пропущено ${data.skipped}, ошибок ${data.failed}${data.message ? ' — ' + data.message : ''}`
      this.showMessageByUserEvent(
        {
          type: data.status === 'ERROR' ? 'error' : 'info',
          head: data.status === 'ERROR' ? 'Яндекс.Музыка: ошибка' : 'Яндекс.Музыка: готово',
          body,
        },
        create,
      )
    },

    massSearchSummaryByUserEvent(data, create) {
      // specs/316-search-timeout-configurable (FR-010, rev 3): нотификация в веб после массового поиска.
      const minInterval = data.minIntervalMs != null ? `${data.minIntervalMs} мс` : '—'
      this.showMessageByUserEvent(
        {
          type: 'info',
          head: 'Массовый поиск текста завершён',
          body: `Путь ${data.path}: обработано ${data.count}, успешно ${data.successfulCount}, мин. интервал между запросами ${minInterval}.`,
        },
        create,
      )
    },

    healthReportMessageByUserEvent(userEventData) {
      // console.log('healthReportMessageByUserEvent', userEventData);
      this.$store.dispatch('healthReportMessageByUserEvent', userEventData)
    },
    // specs/129-hrpool-badge (OpenProject #129): проксирует событие SSE
    // HEALTH_REPORT_POOL_COUNT в Vuex action.
    setHealthReportPoolCount(userEventData) {
      this.$store.dispatch('setHealthReportPoolCount', userEventData)
    },
    // specs/132-hrwaiting-pool (OpenProject #132).
    setHealthReportWaitingPoolSize(userEventData) {
      this.$store.dispatch('setHealthReportWaitingPoolSize', userEventData)
    },
    updateSongByUserEvent(userEventData) {
      this.$store.dispatch('updateSongByUserEvent', userEventData)
      this.$store.dispatch('updatePublishDigestByUserEvent', userEventData)
    },
    updateProcessByUserEvent(userEventData) {
      this.$store.dispatch('updateProcessByUserEvent', userEventData)
    },
    updateProcessWorkerStateByUserEvent(userEventData) {
      this.$store.dispatch('updateProcessWorkerStateByUserEvent', userEventData)
    },
    setCountWaiting(userEventData) {
      this.$store.dispatch('setCountWaiting', userEventData)
    },
    // specs/118 #397: SSE-обработчик для отдельного канала CACHE_QUEUE_SIZE.
    setCacheQueueSize(userEventData) {
      // userEvent.data: { cacheQueueSize: N } — вытаскиваем число.
      const size = userEventData?.cacheQueueSize ?? 0
      this.$store.dispatch('setCacheQueueSize', size)
    },
    deleteSongByUserEvent(userEventData) {
      this.$store.dispatch('deleteSongByUserEvent', userEventData)
      this.$store.dispatch('deletePublishDigestByUserEvent', userEventData)
    },
    deleteProcessByUserEvent(userEventData) {
      this.$store.dispatch('deleteProcessByUserEvent', userEventData)
    },
    addSongByUserEvent(userEventData) {
      this.$store.dispatch('addSongByUserEvent', userEventData)
      this.$store.dispatch('addPublishDigestByUserEvent', userEventData)
    },
    addProcessByUserEvent(userEventData) {
      // console.log('methods addProcessByUserEvent from main.js');
      this.$store.dispatch('addProcessByUserEvent', userEventData)
    },
    logMessageByUserEvent(text) {
      this.$store.dispatch('setLogMessage', text)
    },
    showMessageByUserEvent(userEvent, create) {
      if (document.hidden) return
      const vNodesMsg = h('div', [
        h(
          'div',
          { style: { fontFamily: 'sans-serif', fontSize: 'small', textAlign: 'left' } },
          userEvent.body,
        ),
      ])
      create({
        slots: { default: () => [vNodesMsg] },
        body: userEvent.body,
        title: userEvent.head,
        autoHideDelay: 3000,
        bodyClass: 'toast-body-servermessage',
        headerClass: 'toast-header-servermessage',
        appendToast: false,
        position: 'top-end',
        // position: 'top-start',
        // noHoverPause: true,
        // noProgress: true
        // modelValue: true
      })
    },
    showErrorByUserEvent(userEvent, create) {
      if (document.hidden) return
      const vNodesMsg = h('div', [
        h(
          'div',
          { style: { fontFamily: 'sans-serif', fontSize: 'small', textAlign: 'left' } },
          userEvent.body,
        ),
      ])
      create({
        slots: { default: () => [vNodesMsg] },
        body: userEvent.body,
        title: userEvent.head,
        autoHideDelay: 3000,
        bodyClass: 'toast-body-servererror',
        headerClass: 'toast-header-servererror',
        appendToast: false,
        position: 'top-end',
      })
    },
    crudMessageByUserEvent(userEvent, create) {
      if (document.hidden) return
      const createTextWithLineBreaks = (lines) => {
        if (!Array.isArray(lines)) {
          return h(
            'div',
            {
              style: {
                fontFamily: 'monospace',
                fontSize: 'x-small',
                textAlign: 'left',
                fontWeight: 'bold',
                paddingRight: '5px',
                color: 'darkred',
              },
            },
            [String(lines)],
          ) // Если это не массив, возвращаем как одну строку
        }
        const vnodes = []
        lines.forEach((line, _index) => {
          const lineToAdd = h(
            'div',
            {
              style: {
                fontFamily: 'monospace',
                fontSize: 'x-small',
                textAlign: 'left',
                fontWeight: 'bold',
                paddingRight: '5px',
                color: 'darkred',
              },
            },
            line,
          )
          vnodes.push(lineToAdd)
          // Добавляем <br> после каждого элемента, кроме последнего
          // if (index < lines.length - 1) {
          //   vnodes.push(h('br'));
          // }
        })
        return vnodes
      }

      // Проверяем, является ли userEvent.body массивом
      let listOfLists = userEvent
      if (typeof userEvent === 'string') {
        try {
          listOfLists = JSON.parse(userEvent)
        } catch (e) {
          console.error('Error parsing userEvent as JSON:', e)
          // В случае ошибки, обрабатываем как одну строку
          listOfLists = [userEvent]
        }
      }

      let vNodesMsg = []
      if (!Array.isArray(listOfLists) || listOfLists.length !== 3) {
        console.warn('userEvent is not an array of 3 lists. Treating as plain text.')
        // Обработка как простого текста, если структура неожиданная
        vNodesMsg = h('div', [
          h(
            'div',
            { style: { fontFamily: 'sans-serif', fontSize: 'small', textAlign: 'left' } },
            String(userEvent),
          ),
        ])
        // ... остальная логика для vNodesMsg ...
      } else {
        // Обработка как массива из 3 списков
        vNodesMsg = h('div', [
          h('div', { style: { fontFamily: 'sans-serif', fontSize: 'small', textAlign: 'left' } }, [
            // Обработка первого списка
            ...(listOfLists[0] && listOfLists[0].length > 0
              ? [
                  `Создано записей: ${listOfLists[0].length}`,
                  // h('br'),
                  ...createTextWithLineBreaks(listOfLists[0]),
                  // h('br') // Разделитель после первого списка
                ]
              : []),

            // Обработка второго списка
            ...(listOfLists[1] && listOfLists[1].length > 0
              ? [
                  `Обновлено записей: ${listOfLists[1].length}`,
                  // h('br'),
                  ...createTextWithLineBreaks(listOfLists[1]),
                  // h('br') // Разделитель после второго списка
                ]
              : []),

            // Обработка третьего списка
            ...(listOfLists[2] && listOfLists[2].length > 0
              ? [
                  `Удалено записей: ${listOfLists[2].length}`,
                  // h('br'),
                  ...createTextWithLineBreaks(listOfLists[2]),
                  // Не добавляем <br> после последнего списка
                ]
              : []),
          ]),
        ])
      }

      create({
        slots: { default: () => [vNodesMsg] },
        title: 'CRUD',
        autoHideDelay: 3000,
        bodyClass: 'toast-body-crudmessage',
        headerClass: 'toast-header-crudmessage',
        appendToast: false,
        position: 'top-end',
        // position: 'top-start',
        // noHoverPause: true,
        // noProgress: true
        // modelValue: true
      })
    },
    syncMessageByUserEvent(userEvent, create) {
      if (document.hidden) return
      const createTextWithLineBreaks = (lines) => {
        if (!Array.isArray(lines)) {
          return h(
            'div',
            {
              style: {
                fontFamily: 'monospace',
                fontSize: 'x-small',
                textAlign: 'left',
                fontWeight: 'bold',
                paddingRight: '5px',
                color: 'darkred',
              },
            },
            [String(lines)],
          ) // Если это не массив, возвращаем как одну строку
        }
        const vnodes = []
        lines.forEach((line, _index) => {
          const lineToAdd = h(
            'div',
            {
              style: {
                fontFamily: 'monospace',
                fontSize: 'x-small',
                textAlign: 'left',
                fontWeight: 'bold',
                paddingRight: '5px',
                color: 'darkred',
              },
            },
            line,
          )
          vnodes.push(lineToAdd)
          // Добавляем <br> после каждого элемента, кроме последнего
          // if (index < lines.length - 1) {
          //   vnodes.push(h('br'));
          // }
        })
        return vnodes
      }

      // Проверяем, является ли userEvent.body массивом
      let listOfLists = userEvent
      if (typeof userEvent === 'string') {
        try {
          listOfLists = JSON.parse(userEvent)
        } catch (e) {
          console.error('Error parsing userEvent as JSON:', e)
          // В случае ошибки, обрабатываем как одну строку
          listOfLists = [userEvent]
        }
      }

      let vNodesMsg = []
      if (!Array.isArray(listOfLists) || listOfLists.length !== 1) {
        console.warn('userEvent is not an array of 1 lists. Treating as plain text.')
        // Обработка как простого текста, если структура неожиданная
        vNodesMsg = h('div', [
          h(
            'div',
            { style: { fontFamily: 'sans-serif', fontSize: 'small', textAlign: 'left' } },
            String(userEvent),
          ),
        ])
        // ... остальная логика для vNodesMsg ...
      } else {
        // Обработка как массива
        vNodesMsg = h('div', [
          h('div', { style: { fontFamily: 'sans-serif', fontSize: 'small', textAlign: 'left' } }, [
            // Обработка первого списка
            ...(listOfLists[0] && listOfLists[0].length > 0
              ? [
                  `Добавлено записей в SYNC-таблицу: ${listOfLists[0].length}`,
                  // h('br'),
                  ...createTextWithLineBreaks(listOfLists[0]),
                  // h('br') // Разделитель после первого списка
                ]
              : []),
          ]),
        ])
      }

      create({
        slots: { default: () => [vNodesMsg] },
        title: 'SYNC',
        autoHideDelay: 3000,
        bodyClass: 'toast-body-syncmessage',
        headerClass: 'toast-header-syncmessage',
        appendToast: false,
        position: 'top-end',
        // position: 'top-start',
        // noHoverPause: true,
        // noProgress: true
        // modelValue: true
      })
    },
  },
}
</script>

<style>
/* Эти стили в основном касаются общего оформления, тостов и таблиц */
/* Селектор класса, а не #app (Pass 199).
   В index.html есть <div id="app"> — точка монтирования Vue (app.mount('#app')).
   Раньше App.vue рисовал ВНУТРИ неё ещё один <div id="app">, и это не-scoped
   правило применялось к обоим: два flex-контейнера высотой 100vh, вложенных
   друг в друга. На живом контейнере: document.querySelectorAll('#app').length === 2.
   Правило переименовано на класс, чтобы стилизовался ровно один элемент —
   тот, что принадлежит компоненту. Точка монтирования остаётся без стилей. */
.app-root {
  font-family: Avenir, Helvetica, Arial, sans-serif !important;
  font-weight: 300 !important;
  -webkit-font-smoothing: antialiased;
  -moz-osx-font-smoothing: grayscale;
  text-align: center;
  color: #2c3e50;
  height: 100vh; /* Занимаем всю высоту экрана */
  display: flex; /* Делаем #app flex-контейнером */
  flex-direction: column; /* Распределяем содержимое по вертикали */
}

/* Контейнер для двух колонок */
.app-container {
  display: flex; /* Используем flexbox для создания двух колонок */
  flex: 1; /* Растягиваем на всю доступную высоту после возможных элементов вне .app-container */
  min-height: 0; /* Позволяет дочерним элементам с flex сжиматься */
}

/* Стили для левой колонки (сайдбар) */
.app-sidebar {
  width: 240px; /* Ширина подобрана так, чтобы все пункты меню (включая «Sponsr-синхронизация» и «История прослушиваний») и бейджи («Авторы», «Чат», «Задания редактора») полностью помещались внутри сайдбара */
  flex-shrink: 0; /* Не сжимать сайдбар — иначе пункты снова начнут переноситься */
  /* border-right: 1px solid #ccc; /* Добавьте границу, если нужно */
  padding: 10px;
  display: flex;
  flex-direction: column; /* Распределяем элементы (nav-pills) по вертикали */
  background-color: #f8f9fa; /* Цвет фона для сайдбара (по желанию) */
}

/* Стили для навигационного списка в сайдбаре */
.app-sidebar .nav-pills {
  flex-direction: column; /* Убедимся, что элементы списка идут по вертикали */
}

.app-sidebar .nav-link {
  margin-bottom: 5px; /* Отступ между ссылками */
  text-align: left; /* Выравнивание текста в ссылках */
  padding: 8px 12px; /* Внутренние отступы для ссылок */
  border-radius: 4px; /* Скругление углов ссылок */
  text-decoration: none; /* Убираем подчеркивание по умолчанию */
  color: #2c3e50; /* Цвет текста ссылки */
  white-space: nowrap; /* Пункт меню всегда в одну строку */
}

.app-sidebar .nav-link:hover {
  background-color: #e9ecef; /* Цвет фона при наведении */
  text-decoration: none; /* Убираем подчеркивание при наведении */
  color: #2c3e50; /* Цвет текста при наведении */
}

.chat-nav-link {
  display: flex !important;
  align-items: center;
  justify-content: space-between;
}
.chat-nav-badge {
  background-color: #d02c3a;
  color: #fff;
  border-radius: 10px;
  min-width: 18px;
  height: 18px;
  line-height: 18px;
  text-align: center;
  font-size: 11px;
  padding: 0 5px;
}

.songeditor-nav-link {
  display: flex !important;
  align-items: center;
  justify-content: space-between;
}
.songeditor-nav-badge {
  background-color: #d02c3a;
  color: #fff;
  border-radius: 10px;
  min-width: 18px;
  height: 18px;
  line-height: 18px;
  text-align: center;
  font-size: 11px;
  padding: 0 5px;
}

.authors-nav-link {
  display: flex !important;
  align-items: center;
  justify-content: space-between;
}
.authors-nav-badge {
  background-color: #d02c3a;
  color: #fff;
  border-radius: 10px;
  min-width: 18px;
  height: 18px;
  line-height: 18px;
  text-align: center;
  font-size: 11px;
  padding: 0 5px;
}

.app-sidebar .nav-link.router-link-active,
.app-sidebar .nav-link.router-link-exact-active {
  background-color: #4aae9b; /* Цвет фона активной ссылки */
  color: white; /* Цвет текста активной ссылки */
  font-weight: bold; /* Жирный шрифт для активной ссылки */
}

/* Стили для правой колонки (основной контент) */
.app-main-content {
  flex: 1; /* Занимает оставшееся пространство */
  display: flex;
  flex-direction: column; /* Распределяем содержимое по вертикали */
  padding: 10px;
  overflow: auto; /* Добавляем прокрутку, если содержимое велико */
}

/* Контейнер для элементов в правом верхнем углу */
.app-header-right {
  display: flex;
  justify-content: space-between; /* Выравнивание элементов по правому краю */
  gap: 10px; /* Расстояние между элементами (BackendConsole, ProcessWorker) */
  margin-bottom: 10px; /* Отступ снизу перед router-view */
  /* border-bottom: 1px solid #ccc; /* Граница под заголовком (по желанию) */
}
.start-stop-and-limit-group {
  display: flex;
  align-items: center;
}
/* Кнопка старт/стоп должна быть вплотную к кнопке переключения лимита CPU справа от неё */
.start-stop-and-limit-group :deep(.process_worker) {
  margin-right: 0;
}

.app-header {
  display: flex;
  flex-direction: row;
  justify-content: flex-start;
  align-items: center;
}

/*.nav-item:hover {*/
/*  text-decoration: none;*/
/*  background-color: #4AAE9B;*/
/*}*/

.nav {
  display: flex;
  justify-content: center;
}

/*nav a {*/
/*  font-weight: bold;*/
/*  color: #2c3e50;*/
/*}*/

li a {
  background: grey;
  color: white;
  text-decoration: none;
  border-radius: 15px;
  padding: 10px;
  margin: 0 2px 0 2px;
  font-weight: bold;
}

li a:hover {
  background: blue;
  color: white;
  text-decoration: none;
  border-radius: 15px;
  padding: 10px;
  margin: 0 2px 0 2px;
  font-weight: bold;
}

.router-link-active {
  padding: 0 5px 0 5px;
}

.router-link-exact-active {
  background: #535bf2;
  color: white;
  text-decoration: none;
  border-radius: 15px;
  padding: 10px;
  margin: 0 2px 0 2px;
  font-weight: bold;
}

.table-sm th {
  font-size: small !important;
}
.table-sm td,
.table-sm th {
  padding: 0 !important;
}
.table-sm tr:hover {
  font-weight: bold !important;
}

.d-flex {
  display: flex !important;
  flex-direction: column !important;
}
.toast-header-copytoclipboard {
  color: #fff !important;
  background-color: rgb(50 50 255 / 85%) !important;
}
.toast-body-copytoclipboard {
  padding: 0.75rem !important;
  color: #000 !important;
  background-color: rgb(200 200 255 / 85%) !important;
}
.toast-header-servermessage {
  color: #fff !important;
  background-color: rgb(10 100 10 / 85%) !important;
}
.toast-body-servermessage {
  padding: 0.75rem !important;
  color: #000 !important;
  background-color: rgb(200 255 200 / 85%) !important;
}
.toast-header-servererror {
  color: #fff !important;
  background-color: rgb(0 0 0 / 85%) !important;
}
.toast-body-servererror {
  padding: 0.75rem !important;
  color: #fff !important;
  background-color: rgb(255 50 50 / 85%) !important;
}
.toast-header-crudmessage {
  color: #fff !important;
  background-color: rgb(100 10 10 / 85%) !important;
}
.toast-body-crudmessage {
  padding: 0.75rem !important;
  color: #000 !important;
  background-color: rgb(255 200 200 / 85%) !important;
}
.toast-header-syncmessage {
  color: #fff !important;
  background-color: rgb(100 10 10 / 85%) !important;
}
.toast-body-syncmessage {
  padding: 0.75rem !important;
  color: #000 !important;
  background-color: rgb(255 200 200 / 85%) !important;
}
</style>
