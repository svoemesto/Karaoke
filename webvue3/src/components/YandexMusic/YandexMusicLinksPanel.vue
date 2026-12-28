<template>
  <div class="ym-panel">
    <div class="ym-head">
      <h5>Привязка к каталогу</h5>
      <button class="ym-btn" :disabled="busy" @click="reload">Обновить</button>
    </div>
    <div class="ym-row">
      <label>
        Автор:
        <select v-model="authorId" :disabled="busy" @change="reload">
          <option value="">— все —</option>
          <option v-for="a in authors" :key="a.id" :value="a.id">{{ a.author }}</option>
        </select>
      </label>
    </div>

    <table v-if="albums.length" class="ym-table">
      <thead>
        <tr>
          <th>Альбом Яндекса</th>
          <th>Автор</th>
          <th>Состояние в базе</th>
          <th>Треки</th>
          <th>Тип</th>
          <th />
        </tr>
      </thead>
      <tbody>
        <template v-for="album in albums" :key="album.authorId + ':' + album.albumId">
          <tr>
            <td>{{ album.albumId }} — {{ album.title }} ({{ album.year }})</td>
            <td>{{ authorName(album.authorId) }}</td>
            <td>
              <template v-if="album.localAlbumId">
                в базе: #{{ album.localAlbumId }} {{ album.localAlbumName }}
              </template>
              <template v-else-if="album.downloadedTracks > 0">скачано, не добавлено</template>
              <template v-else>не привязан</template>
            </td>
            <td>скачано {{ album.downloadedTracks }}, привязано {{ album.linkedTracks }}</td>
            <td :title="releaseDetails(album)">{{ album.typeLabel || '—' }}</td>
            <td>
              <button class="ym-btn" :disabled="busy" @click="openTracks(album)">Треки</button>
              <button
                v-if="!album.localAlbumId && album.downloadedTracks > 0"
                class="ym-btn"
                :disabled="busy"
                @click="addToCatalog(album)"
              >
                Добавить в базу
              </button>
              <button
                v-if="album.localAlbumId"
                class="ym-btn ym-btn-secondary"
                :disabled="busy"
                @click="unlinkAlbum(album)"
              >
                Отвязать
              </button>
              <button v-else class="ym-btn" :disabled="busy" @click="startLink(album)">
                Привязать
              </button>
            </td>
          </tr>
          <tr v-if="linkTarget && sameAlbum(linkTarget, album)">
            <td colspan="6">
              <div class="ym-row">
                <input
                  v-model.trim="linkQuery"
                  type="text"
                  placeholder="Название локального альбома"
                  :disabled="busy"
                  @keyup.enter="searchAlbums"
                />
                <button class="ym-btn" :disabled="busy || !linkQuery" @click="searchAlbums">
                  Найти
                </button>
              </div>
              <div v-for="opt in localAlbumOptions" :key="opt.id" class="ym-link-option">
                #{{ opt.id }} {{ opt.authorName }} — {{ opt.name }} ({{ opt.year }})
                <button class="ym-btn" :disabled="busy" @click="chooseAlbum(album, opt)">
                  Выбрать
                </button>
              </div>
              <div v-if="!localAlbumOptions.length" class="ym-hint">
                Нет найденных локальных альбомов.
              </div>
            </td>
          </tr>
        </template>
      </tbody>
    </table>
    <div v-else class="ym-hint">Известных альбомов нет.</div>

    <div v-if="selectedAlbum" class="ym-tracks">
      <h6>
        Треки альбома {{ selectedAlbum.albumId }} — {{ selectedAlbum.title }}
        <span v-if="selectedAlbum.localAlbumId"> (в базе #{{ selectedAlbum.localAlbumId }})</span>
      </h6>
      <div v-if="!tracks.length" class="ym-hint">Зарегистрированных треков нет.</div>
      <table v-else class="ym-table">
        <thead>
          <tr>
            <th>ID</th>
            <th>Название</th>
            <th>Статус</th>
            <th>Локальная песня</th>
            <th />
          </tr>
        </thead>
        <tbody>
          <template v-for="track in tracks" :key="track.trackId">
            <tr>
              <td>{{ track.trackId }}</td>
              <td>{{ track.title }}</td>
              <td>{{ track.status }}</td>
              <td>
                <template v-if="track.localSongId"
                  >#{{ track.localSongId }} {{ track.localSongName }}</template
                >
                <template v-else>—</template>
              </td>
              <td>
                <button
                  v-if="track.localSongId"
                  class="ym-btn ym-btn-secondary"
                  :disabled="busy"
                  @click="unlinkTrack(track)"
                >
                  Отвязать
                </button>
                <button
                  v-else-if="selectedAlbum.localAlbumId"
                  class="ym-btn"
                  :disabled="busy"
                  @click="startTrackLink(track)"
                >
                  Привязать
                </button>
              </td>
            </tr>
            <tr v-if="trackLinkTarget === track.trackId">
              <td colspan="5">
                <div class="ym-row">
                  <select v-model="selectedLocalSongId" :disabled="busy">
                    <option value="">— выберите песню —</option>
                    <option v-for="song in localSongOptions" :key="song.id" :value="song.id">
                      {{ song.trackNumber }}. {{ song.name }} (#{{ song.id }})
                    </option>
                  </select>
                  <button
                    class="ym-btn"
                    :disabled="busy || !selectedLocalSongId"
                    @click="chooseSong(track)"
                  >
                    Привязать
                  </button>
                </div>
              </td>
            </tr>
          </template>
        </tbody>
      </table>
      <div v-if="selectedAlbum.localAlbumId" class="ym-hint">
        Песни берутся из привязанного локального альбома #{{ selectedAlbum.localAlbumId }}.
      </div>
    </div>
  </div>
</template>

<script>
/**
 * Панель ручной привязки известных Яндекс-альбомов/треков к каталогу (спека 805).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
export default {
  name: 'YandexMusicLinksPanel',
  data() {
    return {
      authorId: '',
      linkTarget: null,
      linkQuery: '',
      trackLinkTarget: null,
      selectedLocalSongId: '',
    }
  },
  computed: {
    albums() {
      return this.$store.getters.ymLinkAlbums || []
    },
    authors() {
      return this.$store.getters.ymAuthors || []
    },
    localAlbumOptions() {
      return this.$store.getters.ymLocalAlbumOptions || []
    },
    localSongOptions() {
      return this.$store.getters.ymLocalSongOptions || []
    },
    selectedStoreAlbum() {
      return this.$store.getters.ymSelectedLinkAlbum || null
    },
    selectedAlbum() {
      return this.selectedStoreAlbum
    },
    tracks() {
      return this.$store.getters.ymLinkTracks || []
    },
    busy() {
      return this.$store.getters.ymBusy
    },
  },
  mounted() {
    this.reload()
  },
  methods: {
    reload() {
      const id = this.authorId ? Number(this.authorId) : null
      this.$store.dispatch('loadYmLinkAlbums', id)
    },
    authorName(id) {
      const a = this.authors.find((item) => item.id === id)
      return a ? a.author : ''
    },
    releaseDetails(album) {
      return [album.type, album.version].filter((v) => v).join(' / ')
    },
    sameAlbum(a, b) {
      return a.authorId === b.authorId && a.albumId === b.albumId
    },
    startLink(album) {
      this.linkTarget = album
      this.linkQuery =
        album.title
          .replace(/\([^)]*\)/g, ' ')
          .replace(/\[[^\]]*\]/g, ' ')
          .replace(/\s+/g, ' ')
          .trim() || album.title
      this.searchAlbums()
    },
    searchAlbums() {
      if (!this.linkTarget) return
      this.$store.dispatch('searchYmLocalAlbums', {
        q: this.linkQuery,
        authorId: this.linkTarget.authorId || this.authorId || null,
      })
    },
    chooseAlbum(album, option) {
      this.$store
        .dispatch('ymLinkAlbum', {
          authorId: album.authorId,
          albumId: album.albumId,
          localAlbumId: option.id,
        })
        .then((ok) => {
          if (!ok) return
          this.linkTarget = null
          this.$store.commit('setYmLocalAlbumOptions', [])
        })
    },
    unlinkAlbum(album) {
      this.$store.dispatch('ymUnlinkAlbum', { authorId: album.authorId, albumId: album.albumId })
    },
    addToCatalog(album) {
      this.$store
        .dispatch('ymAddAlbumToCatalog', {
          albumId: album.albumId,
          authorId: album.authorId || null,
        })
        .then((result) => {
          if (result) this.reload()
        })
    },
    openTracks(album) {
      this.trackLinkTarget = null
      this.$store.dispatch('loadYmAlbumTracks', {
        authorId: album.authorId,
        albumId: album.albumId,
      })
    },
    startTrackLink(track) {
      if (!this.selectedAlbum || !this.selectedAlbum.localAlbumId) return
      this.trackLinkTarget = track.trackId
      this.selectedLocalSongId = ''
      this.$store.dispatch('loadYmLocalAlbumSongs', this.selectedAlbum.localAlbumId)
    },
    chooseSong(track) {
      if (!this.selectedAlbum) return
      this.$store
        .dispatch('ymLinkTrack', {
          authorId: this.selectedAlbum.authorId,
          albumId: this.selectedAlbum.albumId,
          trackId: track.trackId,
          localSongId: Number(this.selectedLocalSongId),
        })
        .then((ok) => {
          if (ok) this.trackLinkTarget = null
        })
    },
    unlinkTrack(track) {
      if (!this.selectedAlbum) return
      this.$store.dispatch('ymUnlinkTrack', {
        authorId: this.selectedAlbum.authorId,
        albumId: this.selectedAlbum.albumId,
        trackId: track.trackId,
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
.ym-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 12px;
  margin-bottom: 8px;
}
.ym-table {
  width: 100%;
  border-collapse: collapse;
  margin-bottom: 12px;
}
.ym-table th,
.ym-table td {
  border: 1px solid #dee2e6;
  padding: 4px 8px;
  text-align: left;
  vertical-align: top;
}
.ym-btn {
  padding: 4px 12px;
  border: 1px solid #0d6efd;
  border-radius: 4px;
  background: #0d6efd;
  color: #fff;
  margin-right: 4px;
}
.ym-btn:disabled {
  opacity: 0.6;
}
.ym-btn-secondary {
  background: #fff;
  color: #0d6efd;
}
.ym-link-option {
  padding: 2px 0;
}
.ym-tracks {
  margin-top: 12px;
}
.ym-hint {
  color: #6c757d;
  font-size: 0.9em;
}
</style>
