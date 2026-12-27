<template>
  <div class="yandex-music-view">
    <h4>Яндекс.Музыка</h4>

    <div v-if="error" class="ym-alert ym-alert-error" role="alert">{{ error }}</div>
    <div v-if="notice" class="ym-alert ym-alert-info" role="status">{{ notice }}</div>

    <YandexMusicSettingsPanel />
    <YandexMusicManualPanel />
    <YandexMusicLinksPanel />
    <YandexMusicDownloadsPanel />

    <div class="ym-hint">
      Задачи загрузки видны в общей очереди <router-link to="/processes">«Процессы»</router-link>
      (тип YANDEX_MUSIC_DOWNLOAD).
    </div>
  </div>
</template>

<script>
import YandexMusicSettingsPanel from '../components/YandexMusic/YandexMusicSettingsPanel.vue'
import YandexMusicManualPanel from '../components/YandexMusic/YandexMusicManualPanel.vue'
import YandexMusicDownloadsPanel from '../components/YandexMusic/YandexMusicDownloadsPanel.vue'
import YandexMusicLinksPanel from '../components/YandexMusic/YandexMusicLinksPanel.vue'

/**
 * Страница админки «Яндекс.Музыка» (`/yandex-music`, спека 800, FR-027/FR-028).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
export default {
  name: 'YandexMusicView',
  components: {
    YandexMusicSettingsPanel,
    YandexMusicManualPanel,
    YandexMusicDownloadsPanel,
    YandexMusicLinksPanel,
  },
  computed: {
    error() {
      return this.$store.getters.ymError
    },
    notice() {
      return this.$store.getters.ymNotice
    },
  },
  mounted() {
    this.$store.dispatch('loadYmState')
    this.$store.dispatch('loadYmAuthors')
    this.$store.dispatch('loadYmDownloads')
  },
}
</script>

<style scoped>
.yandex-music-view {
  max-width: 1200px;
  margin: 10px auto;
  padding: 0 16px;
}
.ym-alert {
  padding: 8px 12px;
  border-radius: 4px;
  margin-bottom: 12px;
}
.ym-alert-error {
  background: #f8d7da;
  color: #842029;
}
.ym-alert-info {
  background: #cff4fc;
}
.ym-hint {
  color: #6c757d;
  font-size: 0.9em;
}
</style>
