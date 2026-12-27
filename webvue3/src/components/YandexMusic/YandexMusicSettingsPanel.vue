<template>
  <div class="ym-panel">
    <h5>Яндекс.Музыка — токен и настройки</h5>

    <div v-if="token.status !== 'OK'" class="ym-token ym-token-warn" role="alert">
      <div>
        <strong>Статус токена: {{ tokenLabel }}</strong>
        <div>{{ token.message }}</div>
        <div class="ym-hint">{{ token.instruction }}</div>
      </div>
    </div>
    <div v-else class="ym-token ym-token-ok">Токен прочитан</div>

    <div class="ym-form">
      <label class="ym-check">
        <input v-model="form.autoDownload" type="checkbox" :disabled="busy" />
        Авто-скачивание новых альбомов наблюдаемых авторов
      </label>
      <label class="ym-check">
        <input v-model="form.periodicCheck" type="checkbox" :disabled="busy" />
        Отдельная периодическая проверка новых альбомов
      </label>
      <label class="ym-field">
        Интервал периодической проверки, минут:
        <input
          v-model.number="form.intervalMinutes"
          type="number"
          min="1"
          max="10080"
          :disabled="busy"
        />
      </label>
      <button class="ym-btn" :disabled="busy" @click="save">Сохранить</button>
    </div>
    <div class="ym-hint">
      Качество — всегда lossless (FLAC), параллельность — не более 2 одновременных загрузок; эти
      параметры не настраиваются.
    </div>
  </div>
</template>

<script>
/**
 * Панель статуса токена и настроек Яндекс.Музыки (FR-002/FR-011/FR-027/FR-029).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
export default {
  name: 'YandexMusicSettingsPanel',
  data() {
    return {
      form: {
        autoDownload: false,
        periodicCheck: false,
        intervalMinutes: 60,
      },
    }
  },
  computed: {
    token() {
      return this.$store.state.ymState.token || { status: 'MISSING', message: '', instruction: '' }
    },
    settings() {
      return this.$store.state.ymState.settings || {}
    },
    busy() {
      return this.$store.state.ymBusy
    },
    tokenLabel() {
      switch (this.token.status) {
        case 'OK':
          return 'OK'
        case 'MISSING':
          return 'нет файла'
        case 'INVALID':
          return 'некорректный токен'
        case 'UNAUTHORIZED':
          return 'требуется переавторизация (401)'
        default:
          return this.token.status
      }
    },
  },
  watch: {
    settings: {
      immediate: true,
      handler(value) {
        if (!value) return
        this.form.autoDownload = !!value.autoDownload
        this.form.periodicCheck = !!value.periodicCheck
        this.form.intervalMinutes = Number(value.intervalMinutes || 60)
      },
    },
  },
  methods: {
    save() {
      const interval = Number(this.form.intervalMinutes)
      if (!Number.isInteger(interval) || interval < 1 || interval > 10080) {
        this.$store.commit('setYmError', 'Интервал должен быть целым числом от 1 до 10080 минут')
        return
      }
      this.$store.dispatch('saveYmSettings', {
        autoDownload: !!this.form.autoDownload,
        periodicCheck: !!this.form.periodicCheck,
        intervalMinutes: interval,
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
}
.ym-token {
  padding: 8px 12px;
  border-radius: 4px;
  margin-bottom: 12px;
}
.ym-token-ok {
  background: #d1e7dd;
}
.ym-token-warn {
  background: #fff3cd;
}
.ym-form {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin-bottom: 8px;
}
.ym-check {
  display: flex;
  align-items: center;
  gap: 8px;
}
.ym-field input {
  width: 120px;
  margin-left: 6px;
}
.ym-btn {
  align-self: flex-start;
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
