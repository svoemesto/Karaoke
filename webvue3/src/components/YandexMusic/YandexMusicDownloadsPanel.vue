<template>
  <div class="ym-panel">
    <div class="ym-head">
      <h5>Сводка загрузок</h5>
      <button class="ym-btn" :disabled="busy" @click="reload">Обновить</button>
    </div>
    <table v-if="downloads.length" class="ym-table">
      <thead>
        <tr>
          <th>Альбом</th>
          <th>Автор</th>
          <th>Год</th>
          <th>Тип</th>
          <th>Статус</th>
          <th>Прогресс</th>
          <th>Скачано</th>
          <th>Пропущено</th>
          <th>Ошибок</th>
          <th>Последняя ошибка</th>
          <th />
        </tr>
      </thead>
      <tbody>
        <tr v-for="item in downloads" :key="item.albumId">
          <td>
            {{ item.albumId }} — {{ item.title }}
            <span v-if="item.processId"> · задача #{{ item.processId }}</span>
          </td>
          <td>{{ item.authorName }}</td>
          <td>{{ item.year }}</td>
          <td :title="releaseDetails(item)">{{ item.typeLabel || '—' }}</td>
          <td>{{ statusText(item.status) }}</td>
          <td>{{ item.percentage != null ? Math.round(item.percentage) + '%' : '—' }}</td>
          <td>{{ item.downloaded }}</td>
          <td>{{ item.skipped }}</td>
          <td>{{ item.failed }}</td>
          <td class="ym-error-cell">{{ item.lastError }}</td>
          <td>
            <template v-if="item.localAlbumId">в базе #{{ item.localAlbumId }}</template>
            <button
              v-else-if="item.downloaded > 0"
              class="ym-btn"
              :disabled="busy"
              @click="addToCatalog(item)"
            >
              Добавить в базу
            </button>
          </td>
        </tr>
      </tbody>
    </table>
    <div v-else class="ym-hint">Данных пока нет.</div>
  </div>
</template>

<script>
/**
 * Панель сводки загрузок с автообновлением по SSE и опросом при активных задачах
 * (FR-026/FR-028/SC-007).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
export default {
  name: 'YandexMusicDownloadsPanel',
  data() {
    return {
      pollTimer: null,
    }
  },
  computed: {
    downloads() {
      return this.$store.getters.ymDownloads || []
    },
    busy() {
      return this.$store.getters.ymBusy
    },
    hasActive() {
      return this.downloads.some((d) => d.status === 'WORKING' || d.status === 'QUEUED')
    },
  },
  watch: {
    hasActive(value) {
      if (value) this.startPolling()
      else this.stopPolling()
    },
  },
  mounted() {
    this.reload()
    if (this.hasActive) this.startPolling()
  },
  beforeUnmount() {
    this.stopPolling()
  },
  methods: {
    reload() {
      this.$store.dispatch('loadYmDownloads')
    },
    startPolling() {
      if (this.pollTimer) return
      this.pollTimer = setInterval(() => {
        this.$store.dispatch('loadYmDownloads').then(() => {
          if (!this.hasActive) this.stopPolling()
        })
      }, 5000)
    },
    stopPolling() {
      if (this.pollTimer) {
        clearInterval(this.pollTimer)
        this.pollTimer = null
      }
    },
    statusText(status) {
      switch (status) {
        case 'QUEUED':
          return 'в очереди'
        case 'WORKING':
          return 'работает'
        case 'DONE':
          return 'готово'
        case 'PARTIAL':
          return 'частично'
        case 'ERROR':
          return 'ошибка'
        default:
          return 'нет загрузок'
      }
    },
    releaseDetails(item) {
      return [item.type, item.version].filter((v) => v).join(' / ')
    },
    addToCatalog(item) {
      this.$store.dispatch('ymAddAlbumToCatalog', {
        albumId: item.albumId,
        authorId: item.authorId || null,
      })
    },
  },
}
</script>

<style scoped>
.ym-panel {
  border: 1px solid #dee2e6;
  border-radius: 6px;
  padding: 12px 16px;
  margin-bottom: 16px;
  overflow-x: auto;
}
.ym-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}
.ym-table {
  width: 100%;
  border-collapse: collapse;
}
.ym-table th,
.ym-table td {
  border: 1px solid #dee2e6;
  padding: 4px 8px;
  text-align: left;
}
.ym-error-cell {
  color: #b02a37;
  max-width: 260px;
  word-break: break-word;
}
.ym-btn {
  padding: 4px 12px;
  border: 1px solid #0d6efd;
  border-radius: 4px;
  background: #0d6efd;
  color: #fff;
}
.ym-hint {
  color: #6c757d;
  font-size: 0.9em;
}
</style>
