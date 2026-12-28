<template>
  <div class="ym-panel">
    <h5>Ручная проверка и скачивание</h5>

    <div class="ym-row">
      <label>
        Наблюдаемый автор:
        <select v-model="selectedAuthorId" :disabled="busy" @change="onAuthorChange">
          <option value="">— выберите автора —</option>
          <option v-for="a in authors" :key="a.id" :value="a.id">{{ a.author }}</option>
        </select>
      </label>
      <button class="ym-btn" :disabled="busy || !selectedAuthorId" @click="checkAuthor">
        Проверить новые альбомы
      </button>
    </div>

    <div v-if="albums.length" class="ym-albums">
      <table class="ym-table">
        <thead>
          <tr>
            <th>ID</th>
            <th>Название</th>
            <th>Год</th>
            <th>Треков</th>
            <th>Тип</th>
            <th>Статус</th>
            <th />
          </tr>
        </thead>
        <tbody>
          <tr v-for="album in albums" :key="album.albumId">
            <td>{{ album.albumId }}</td>
            <td>{{ album.title }}</td>
            <td>{{ album.year }}</td>
            <td>{{ album.trackCount }}</td>
            <td :title="releaseDetails(album)">{{ album.typeLabel || '—' }}</td>
            <td :title="album.message">
              {{ downloadStateText(album.downloadState) }}
              <span v-if="album.baseline">(baseline)</span>
              <span v-if="album.localAlbumId"> · в базе #{{ album.localAlbumId }}</span>
              <span v-if="album.processId"> · задача #{{ album.processId }}</span>
            </td>
            <td>
              <template v-if="album.localAlbumId">
                <button class="ym-btn" disabled>Есть в базе #{{ album.localAlbumId }}</button>
              </template>
              <template v-else>
                <button class="ym-btn" :disabled="busy" @click="downloadAlbum(album, false)">
                  Скачать
                </button>
                <button
                  v-if="isDownloaded(album)"
                  class="ym-btn"
                  :disabled="busy"
                  @click="addToCatalog(album)"
                >
                  Добавить в базу
                </button>
                <button
                  class="ym-btn ym-btn-secondary"
                  :disabled="busy"
                  @click="downloadAlbum(album, true)"
                >
                  Скачать и добавить в базу
                </button>
              </template>
            </td>
          </tr>
        </tbody>
      </table>
    </div>

    <div class="ym-row ym-resolve">
      <label>
        ID альбома или ссылка:
        <input
          v-model.trim="albumRef"
          type="text"
          placeholder="123456 или https://music.yandex.ru/album/123456"
          :disabled="busy"
        />
      </label>
      <button class="ym-btn" :disabled="busy || !albumRef" @click="resolveDownload">
        Скачать по id/ссылке
      </button>
      <label>
        <input v-model="resolveAddToCatalog" type="checkbox" :disabled="busy" />
        добавить в базу
      </label>
    </div>
    <div class="ym-hint">
      Ретро-альбомы скачиваются вручную. Альбом без музыкальных треков задачу не создаёт.
    </div>
  </div>
</template>

<script>
/**
 * Панель ручной проверки и скачивания альбомов (FR-012/FR-028).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
export default {
  name: 'YandexMusicManualPanel',
  data() {
    return {
      selectedAuthorId: '',
      albumRef: '',
      resolveAddToCatalog: false,
    }
  },
  computed: {
    authors() {
      return this.$store.getters.ymAuthors || []
    },
    albums() {
      return this.$store.getters.ymAlbums || []
    },
    busy() {
      return this.$store.getters.ymBusy
    },
  },
  methods: {
    onAuthorChange() {
      this.$store.commit('setYmAlbums', [])
    },
    checkAuthor() {
      const id = Number(this.selectedAuthorId)
      if (!id) return
      this.$store.dispatch('checkYmAuthor', id)
    },
    downloadAlbum(album, addToCatalog) {
      const authorId = Number(this.selectedAuthorId) || null
      this.$store.dispatch('ymDownloadAlbum', { albumId: album.albumId, authorId, addToCatalog })
    },
    addToCatalog(album) {
      const authorId = Number(this.selectedAuthorId) || null
      this.$store.dispatch('ymAddAlbumToCatalog', { albumId: album.albumId, authorId })
    },
    isDownloaded(album) {
      return album.downloadState === 'downloaded'
    },
    resolveDownload() {
      const authorId = Number(this.selectedAuthorId) || null
      this.$store.dispatch('ymResolveDownload', {
        ref: this.albumRef,
        authorId,
        addToCatalog: this.resolveAddToCatalog,
      })
    },
    downloadStateText(state) {
      switch (state) {
        case 'active':
          return 'загружается'
        case 'downloaded':
          return 'скачан'
        case 'error':
          return 'ошибка'
        default:
          return 'не загружен'
      }
    },
    releaseDetails(album) {
      return [album.type, album.version].filter((v) => v).join(' / ')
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
.ym-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 12px;
  margin-bottom: 8px;
}
.ym-albums {
  margin-bottom: 12px;
  overflow-x: auto;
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
.ym-btn {
  padding: 4px 12px;
  border: 1px solid #0d6efd;
  border-radius: 4px;
  background: #0d6efd;
  color: #fff;
}
.ym-btn:disabled {
  opacity: 0.6;
}
.ym-btn-secondary {
  background: #fff;
  color: #0d6efd;
}
.ym-hint {
  color: #6c757d;
  font-size: 0.9em;
}
</style>
