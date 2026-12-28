<template>
  <div class="authors-bv-table">
    <PictureEditModal v-if="isPictureEditVisible" @close="closePictureEdit" />
    <AuthorsFilter v-if="isAuthorsFilterVisible" @close="closeAuthorsFilter" />
    <custom-confirm
      v-if="isCustomConfirmVisible"
      :params="customConfirmParams"
      @close="closeCustomConfirm"
    />
    <AuthorAliasesModal
      v-if="isAuthorAliasesVisible"
      :author-id="aliasesAuthorId"
      @close="closeAuthorAliases"
    />
    <AuthorAlbumsModal
      v-if="isAuthorAlbumsVisible"
      :author-id="albumsAuthorId"
      @close="closeAuthorAlbums"
    />
    <!-- BR-376: отказ сохранения виден в таблице — раньше модалка закрывалась как при
         успехе, и админ считал изменение сохранённым. -->
    <div v-if="authorError" class="authors-error-message" v-text="authorError" />
    <div class="authors-bv-table-header">
      <b-form-input
        :id="`rows-per-page-authors`"
        type="number"
        min="1"
        max="1000"
        size="sm"
        style="width: 65px"
        :model-value="perPage"
        :disabled="isSavingRowsPerPage"
        @change="onPerPageChange($event)"
      />
      <b-spinner v-if="isSavingRowsPerPage" small />
      <b-pagination
        v-model="currentPage"
        :total-rows="countRows"
        :per-page="perPage"
        :limit="30"
        size="sm"
        pills
      />
    </div>
    <div class="authors-bv-table-body">
      <b-table
        v-model:sort-by="sortBy"
        :items="authorsDigests"
        :busy="isBusy"
        :fields="authorDigestFields"
        :per-page="perPage"
        :current-page="currentPage"
        small
        bordered
        hover
        @row-clicked="onRowClicked"
      >
        <template #table-busy>
          <div class="text-center text-danger my-2">
            <b-spinner class="align-middle" />
            <strong>Loading...</strong>
          </div>
        </template>
        <template #table-colgroup="scope">
          <col v-for="field in scope.fields" :key="field.key" :style="field.style" />
        </template>

        <template #cell(picturePreview)="data">
          <div
            class="fld-picture-preview"
            :style="{ color: currentAuthorId === data.item.id ? 'blue' : 'black' }"
            @click.left="editPicture(data.item)"
          >
            <img
              v-if="data.item.picturePreviewUrl"
              :src="data.item.picturePreviewUrl"
              alt="Preview"
              class="preview-image"
            />
            <div v-else class="no-image-placeholder">Нет изображения</div>
          </div>
        </template>

        <template #cell(id)="data">
          <div
            class="fld-author-id"
            :style="{ color: currentAuthorId === data.item.id ? 'blue' : 'black' }"
            @click.left="changeValue(data.item)"
            v-text="data.value"
          />
        </template>

        <template #cell(author)="data">
          <div
            class="fld-author"
            :style="{ color: currentAuthorId === data.item.id ? 'blue' : 'black' }"
            @click.left="changeValue(data.item)"
            v-text="data.value"
          />
        </template>

        <template #cell(ymId)="data">
          <div
            class="fld-ymId"
            :style="{ color: currentAuthorId === data.item.id ? 'blue' : 'black' }"
            @click.left="openYandexMusicAuthor(data.item)"
            v-text="data.value"
          />
        </template>

        <template #cell(lastAlbumYm)="data">
          <div
            class="fld-lastAlbumYm"
            :style="{ color: currentAuthorId === data.item.id ? 'blue' : 'black' }"
            v-text="data.value"
          />
        </template>

        <template #cell(vkId)="data">
          <div
            class="fld-vkId"
            :style="{ color: currentAuthorId === data.item.id ? 'blue' : 'black' }"
            @click.left="openVKMusicAuthor(data.item)"
            v-text="data.value"
          />
        </template>

        <template #cell(lastAlbumVk)="data">
          <div
            class="fld-lastAlbumVk"
            :style="{ color: currentAuthorId === data.item.id ? 'blue' : 'black' }"
            v-text="data.value"
          />
        </template>

        <template #cell(lastAlbumProcessed)="data">
          <div
            class="fld-lastAlbumProcessed"
            :style="{ color: currentAuthorId === data.item.id ? 'blue' : 'black' }"
            v-text="data.value"
          />
        </template>

        <template #cell(watched)="data">
          <div
            class="fld-watched"
            :style="{ color: currentAuthorId === data.item.id ? 'blue' : 'black' }"
            v-text="data.value"
          />
        </template>

        <template #cell(skip)="data">
          <div
            class="fld-skip"
            :style="{ color: currentAuthorId === data.item.id ? 'blue' : 'black' }"
            v-text="data.value"
          />
        </template>

        <template #cell(haveNewAlbum)="data">
          <div
            class="fld-haveNewAlbum"
            :style="{ color: currentAuthorId === data.item.id ? 'blue' : 'black' }"
            v-text="data.value"
          />
        </template>

        <template #cell(isSpecialOrder)="data">
          <div
            class="fld-isSpecialOrder"
            :style="{ color: currentAuthorId === data.item.id ? 'blue' : 'black' }"
            v-text="data.value ? '🪙' : ''"
          />
        </template>

        <template #cell(sortOrder)="data">
          <!-- specs/307-special-authors-zakroma-order: редактируемая ячейка sort_order.
               input type=number, валидация на отрицательные значения (см. US3 acceptance 3).
               Подсветка: blue если редактируется сейчас, black если просто отображается. -->
          <input
            type="number"
            class="fld-sortOrder"
            :class="{ 'fld-sortOrder-editing': currentAuthorId === data.item.id }"
            :value="data.value"
            :style="{ color: currentAuthorId === data.item.id ? 'blue' : 'black' }"
            @click.left="editSortOrder(data.item)"
            @change="onSortOrderChange(data.item, $event)"
          />
        </template>

        <template #cell(aliases)="data">
          <div
            class="fld-aliases"
            @click.left="editAliases(data.item)"
            v-text="aliasesSummary(data.value)"
          />
        </template>

        <template #cell(albums)="data">
          <button class="fld-albums-btn" @click.left="editAlbums(data.item)">Альбомы автора</button>
        </template>
      </b-table>
    </div>
    <div class="authors-bv-table-footer">
      <button class="btn-round-double" title="Фильтр" @click="isAuthorsFilterVisible = true">
        <img alt="filter" class="icon-40" src="../../assets/svg/icon_filter.svg" />
      </button>
    </div>
  </div>
</template>

<script>
import { buildAuthorUpdatePayload } from '../../lib/author-payload.js'
import { BPagination, BSpinner, BTable, BFormInput } from 'bootstrap-vue-next'
import AuthorsFilter from '../../components/Authors/filter/AuthorsFilterModal.vue'
import CustomConfirm from '../Common/CustomConfirm.vue'
import PictureEditModal from '../../components/Pictures/edit/PictureEditModal.vue'
import AuthorAliasesModal from './AuthorAliasesModal.vue'
import AuthorAlbumsModal from './AuthorAlbumsModal.vue'

/**
 * Таблица со списком authors с пагинацией, фильтрами и сортировкой.
 *
 * @see archive/docs/features/dual-db-sync.md
 */

export default {
  name: 'AuthorsTable',
  components: {
    AuthorsFilter,
    PictureEditModal,
    AuthorAliasesModal,
    AuthorAlbumsModal,
    CustomConfirm,
    BPagination,
    BSpinner,
    BTable,
    BFormInput,
  },
  data() {
    return {
      perPage: 30,
      // Восстанавливаем последнюю страницу из store, чтобы при уходе с компонента и возврате таблица
      // открывалась на той же странице.
      currentPage: this.$store.getters.getAuthorsTableCurrentPage || 1,
      sortBy: [],
      isAuthorEditVisible: false,
      isPictureEditVisible: false,
      isAuthorsFilterVisible: false,
      isCustomConfirmVisible: false,
      isAuthorAliasesVisible: false,
      aliasesAuthorId: null,
      isAuthorAlbumsVisible: false,
      albumsAuthorId: null,
      customConfirmParams: undefined,
      isBusy: false,
      currentAuthorId: '',
      currentAuthor: undefined,
      // BR-377: снимок автора на момент открытия модалки — по нему считается
      // diff изменённых полей (в payload уходит только то, что реально изменилось).
      authorEditSnapshot: undefined,
      // BR-376: текст ошибки сохранения автора ('' — ошибки нет).
      authorError: '',
    }
  },
  computed: {
    authorsDigestIsLoading() {
      return this.$store.getters.getAuthorsDigestIsLoading
    },
    authorsDigests() {
      return this.$store.getters.getAuthorsDigest
    },
    // specs/358-rows-per-page: состояние saving для индикатора loading.
    isSavingRowsPerPage() {
      return this.$store.getters.isSavingRowsPerPage('authors')
    },
    countRows() {
      return this.authorsDigests ? this.authorsDigests.length : 0
    },
    authorDigestFields() {
      return [
        {
          key: 'picturePreview',
          label: '(picture)',
          style: {
            minWidth: '125px',
            maxWidth: '125px',
            textAlign: 'left',
            fontSize: 'small',
          },
        },
        {
          key: 'id',
          sortable: true,
          label: 'ID',
          style: {
            minWidth: '50px',
            maxWidth: '50px',
            textAlign: 'center',
            fontSize: 'small',
          },
        },
        {
          key: 'author',
          sortable: true,
          label: 'Автор',
          style: {
            minWidth: '300px',
            maxWidth: '300px',
            textAlign: 'left',
            fontSize: 'small',
          },
        },
        {
          key: 'ymId',
          sortable: true,
          label: 'Yandex ID',
          style: {
            minWidth: '100px',
            maxWidth: '100px',
            textAlign: 'left',
            fontSize: 'small',
          },
        },
        {
          key: 'lastAlbumYm',
          sortable: true,
          label: 'Последний альбом (Yandex)',
          style: {
            minWidth: '300px',
            maxWidth: '300px',
            textAlign: 'left',
            fontSize: 'small',
          },
        },
        {
          key: 'vkId',
          sortable: true,
          label: 'VK ID',
          style: {
            minWidth: '100px',
            maxWidth: '100px',
            textAlign: 'left',
            fontSize: 'small',
          },
        },
        {
          key: 'lastAlbumVk',
          sortable: true,
          label: 'Последний альбом (VK)',
          style: {
            minWidth: '300px',
            maxWidth: '300px',
            textAlign: 'left',
            fontSize: 'small',
          },
        },
        {
          key: 'lastAlbumProcessed',
          sortable: true,
          label: 'Последний альбом (DB)',
          style: {
            minWidth: '300px',
            maxWidth: '300px',
            textAlign: 'left',
            fontSize: 'small',
          },
        },
        {
          key: 'watched',
          sortable: true,
          label: 'Watch',
          style: {
            minWidth: '50px',
            maxWidth: '50px',
            textAlign: 'left',
            fontSize: 'small',
          },
        },
        {
          key: 'skip',
          sortable: true,
          label: 'Skip',
          style: {
            minWidth: '50px',
            maxWidth: '50px',
            textAlign: 'left',
            fontSize: 'small',
          },
        },
        {
          key: 'haveNewAlbum',
          sortable: true,
          label: 'New Album',
          style: {
            minWidth: '50px',
            maxWidth: '50px',
            textAlign: 'left',
            fontSize: 'small',
          },
        },
        {
          key: 'isSpecialOrder',
          sortable: true,
          label: 'Спец',
          style: {
            minWidth: '50px',
            maxWidth: '50px',
            textAlign: 'left',
            fontSize: 'small',
          },
        },
        {
          // specs/307-special-authors-zakroma-order: редактируемая колонка `sort_order`.
          // Значение 0 — дефолт (алфавитный порядок). Ненулевые значения — принудительный
          // порядок плашки автора в публичной сетке Закромов.
          key: 'sortOrder',
          sortable: true,
          label: 'Sort',
          style: {
            minWidth: '70px',
            maxWidth: '70px',
            textAlign: 'left',
            fontSize: 'small',
          },
        },
        {
          key: 'aliases',
          sortable: true,
          label: 'Алиасы',
          style: {
            minWidth: '250px',
            maxWidth: '250px',
            textAlign: 'left',
            fontSize: 'small',
          },
        },
        {
          key: 'albums',
          label: '',
          style: {
            minWidth: '140px',
            maxWidth: '140px',
            textAlign: 'center',
            fontSize: 'small',
          },
        },
      ]
    },
  },
  watch: {
    authorsDigestIsLoading: {
      handler() {
        this.isBusy = this.authorsDigestIsLoading
      },
    },
    // Сбрасываем currentPage на 1, если текущая страница вышла за пределы новой выборки
    // (например, после применения фильтра, сужающего число страниц). Без этого watcher
    // <b-table :current-page> остаётся прежним и показывает пустую страницу, хотя
    // <b-pagination :total-rows> уже отображает «Page 1 of N» — типичный баг admin SPA
    // (см. OpenProject #50). Эталон правильной реализации — Songs/SongsTable.vue:998-1009.
    // @see knowledge/product/features/pagination-filter-admin-tables.md (FR-006)
    countRows: {
      handler(newCount) {
        const totalPages = Math.max(1, Math.ceil(newCount / this.perPage))
        if (this.currentPage > totalPages) {
          this.currentPage = 1
        }
      },
    },
    currentPage: {
      handler(newPage) {
        // Сохраняем страницу в store, чтобы она восстановилась после переключения на другой компонент.
        this.$store.commit('setAuthorsTableCurrentPage', newPage)
      },
    },
  },
  async mounted() {
    // specs/358-rows-per-page: загрузить настройки таблиц (один раз при старте SPA,
    // защищён флагом `loaded` в store `tableSettings`). Важно: ждём завершения
    // ДО любых действий с perPage, чтобы данные загружались с правильным значением.
    await this.$store.dispatch('loadTableSettings')
    this.perPage = this.$store.getters.getRowsPerPage('authors')
    // this.$store.dispatch('loadAuthorsDigests', { filterAuthor: 'Павел Кашин'} )
  },
  methods: {
    /**
     * specs/358-rows-per-page: обработчик изменения поля «Строк на странице».
     * Парсит значение, валидирует диапазон, отправляет в backend, обновляет UI
     * только после успешного ответа (без оптимистичного обновления — см.
     * Clarifications Q3 spec.md).
     *
     * @param {string|number} newValue
     */
    async onPerPageChange(e) {
      // Bootstrap-vue-next `<b-form-input>` в нативном режиме передаёт в @change Event,
      // а не значение. Извлекаем value из target.
      const rawValue = e && e.target ? e.target.value : e
      const parsed = parseInt(rawValue, 10)
      if (isNaN(parsed) || parsed < 1 || parsed > 1000) {
        // eslint-disable-next-line no-console
        console.warn('[AuthorsTable.onPerPageChange] invalid value', rawValue)
        return
      }
      if (parsed === this.perPage) return
      this.currentPage = 1 // ADR-0004: page reset
      if (this.$store.getters.getAuthorsTableCurrentPage !== undefined) {
        this.$store.commit('setAuthorsTableCurrentPage', 1)
      }
      const ok = await this.$store.dispatch('setRowsPerPage', {
        tableKey: 'authors',
        value: parsed,
      })
      if (ok) {
        this.perPage = this.$store.getters.getRowsPerPage('authors')
        await this.$store.dispatch('loadAuthorsDigests', {
          page: this.currentPage,
          perPage: this.perPage,
          ...this.$store.getters.getAuthorsFilter,
        })
      }
    },
    async editPicture(item) {
      let pictureId = Number(item.pictureId) || 0
      if (pictureId <= 0) {
        try {
          const result = await this.$store.dispatch('ensureAuthorPicture', item.id)
          pictureId = Number(result && result.pictureId) || 0
          if (pictureId > 0) {
            this.$store.dispatch('loadOneRecord', item.id)
          }
        } catch (error) {
          this.showPictureError(
            error && error.message ? error.message : 'Не удалось создать картинку автора.',
          )
          return
        }
      }
      if (pictureId <= 0) {
        this.showPictureError('У автора нет картинки в базе.')
        return
      }
      this.$store.commit('setPictureCurrentId', pictureId)
      this.isPictureEditVisible = true
    },
    showPictureError(message) {
      this.customConfirmParams = {
        isAlert: true,
        alertType: 'error',
        header: 'Картинка автора',
        body: message,
        timeout: 15,
      }
      this.isCustomConfirmVisible = true
    },

    openYandexMusicAuthor(item) {
      if (item.ymId) {
        const yandexMusicAuthorLink = 'https://music.yandex.ru/artist/' + item.ymId + '/albums'
        window.open(yandexMusicAuthorLink, '_blank')
      }
    },

    openVKMusicAuthor(item) {
      // BR-375: проверяется ИМЕННО vkId. Прежде стояло `if (item.ymId)`: автор с
      // заполненным VK ID и пустым Yandex ID не открывался вовсе, а автор с ymId и
      // пустым vkId открывал страницу «https://vk.ru/artist//releases».
      if (item.vkId) {
        const vkMusicAuthorLink = 'https://vk.ru/artist/' + item.vkId + '/releases'
        window.open(vkMusicAuthorLink, '_blank')
      }
    },

    changeValue(item) {
      // BR-377: запоминаем снимок — по нему в `doChangeValue` считается diff.
      this.authorEditSnapshot = { ...item }
      this.customConfirmParams = {
        allowHtml: true,
        header: 'Изменение Автора',
        body: `Автор ID = <strong>${item.id}</strong>`,
        callback: this.doChangeValue,
        fields: [
          {
            fldName: 'id',
            fldLabel: 'ID:',
            fldValue: item.id,
            disabled: true,
            fldLabelStyle: { width: '300px', textAlign: 'right', paddingRight: '5px' },
            fldValueStyle: { width: '300px', textAlign: 'left', borderRadius: '5px' },
          },
          {
            fldName: 'author',
            fldLabel: 'Автор:',
            fldValue: item.author,
            fldLabelStyle: { width: '300px', textAlign: 'right', paddingRight: '5px' },
            fldValueStyle: { width: '300px', textAlign: 'left', borderRadius: '5px' },
          },
          {
            fldName: 'ymId',
            fldLabel: 'Yandex ID:',
            fldValue: item.ymId,
            fldLabelStyle: { width: '300px', textAlign: 'right', paddingRight: '5px' },
            fldValueStyle: { width: '300px', textAlign: 'left', borderRadius: '5px' },
          },
          {
            fldName: 'lastAlbumYm',
            fldLabel: 'Последний альбом (Yandex):',
            fldValue: item.lastAlbumYm,
            fldLabelStyle: { width: '300px', textAlign: 'right', paddingRight: '5px' },
            fldValueStyle: { width: '300px', textAlign: 'left', borderRadius: '5px' },
          },
          {
            fldName: 'vkId',
            fldLabel: 'VK ID:',
            fldValue: item.vkId,
            fldLabelStyle: { width: '300px', textAlign: 'right', paddingRight: '5px' },
            fldValueStyle: { width: '300px', textAlign: 'left', borderRadius: '5px' },
          },
          {
            fldName: 'lastAlbumVk',
            fldLabel: 'Последний альбом (VK):',
            fldValue: item.lastAlbumVk,
            fldLabelStyle: { width: '300px', textAlign: 'right', paddingRight: '5px' },
            fldValueStyle: { width: '300px', textAlign: 'left', borderRadius: '5px' },
          },
          {
            fldName: 'lastAlbumProcessed',
            fldLabel: 'Последний альбом (DB):',
            fldValue: item.lastAlbumProcessed,
            fldLabelStyle: { width: '300px', textAlign: 'right', paddingRight: '5px' },
            fldValueStyle: { width: '300px', textAlign: 'left', borderRadius: '5px' },
          },
          {
            fldName: 'watched',
            fldLabel: 'Следить?:',
            fldValue: item.watched,
            fldIsBoolean: true,
            fldLabelStyle: { width: '300px', textAlign: 'right', paddingRight: '5px' },
            fldValueStyle: { width: '300px', textAlign: 'center', borderRadius: '5px' },
          },
          {
            fldName: 'skip',
            fldLabel: 'Пропустить?:',
            fldValue: item.skip,
            fldIsBoolean: true,
            fldLabelStyle: { width: '300px', textAlign: 'right', paddingRight: '5px' },
            fldValueStyle: { width: '300px', textAlign: 'center', borderRadius: '5px' },
          },
          {
            fldName: 'haveNewAlbum',
            fldLabel: 'Новый альбом?:',
            // BR-374: показывается ИМЕННО haveNewAlbum. Прежде здесь стоял
            // `item.watched` — под видом «есть новый альбом» админ видел признак
            // «слежу» и принимал решение по неверному значению.
            fldValue: item.haveNewAlbum,
            fldIsBoolean: true,
            disabled: true,
            fldLabelStyle: { width: '300px', textAlign: 'right', paddingRight: '5px' },
            fldValueStyle: { width: '300px', textAlign: 'center', borderRadius: '5px' },
          },
          {
            fldName: 'isSpecialOrder',
            fldLabel: 'По спецзаказу?:',
            fldValue: item.isSpecialOrder || false,
            fldIsBoolean: true,
            fldLabelStyle: { width: '300px', textAlign: 'right', paddingRight: '5px' },
            fldValueStyle: { width: '300px', textAlign: 'center', borderRadius: '5px' },
          },
          {
            // specs/307-special-authors-zakroma-order: редактируемое поле sortOrder.
            // Целое число, опционально отрицательное. По аналогии с другими текстовыми полями —
            // используется существующий generic-saver.
            fldName: 'sortOrder',
            fldLabel: 'Порядок в Закромах (sort_order):',
            fldValue: item.sortOrder != null ? item.sortOrder : 0,
            fldLabelStyle: { width: '300px', textAlign: 'right', paddingRight: '5px' },
            fldValueStyle: { width: '300px', textAlign: 'left', borderRadius: '5px' },
          },
          {
            fldName: 'shortDescription',
            fldLabel: 'Короткое описание:',
            fldValue: item.shortDescription || '',
            fldLabelStyle: { width: '300px', textAlign: 'right', paddingRight: '5px' },
            fldValueStyle: { width: '300px', textAlign: 'left', borderRadius: '5px' },
          },
          {
            fldName: 'warning',
            fldLabel: 'Предупреждение:',
            fldValue: item.warning || '',
            fldLabelStyle: { width: '300px', textAlign: 'right', paddingRight: '5px' },
            fldValueStyle: { width: '300px', textAlign: 'left', borderRadius: '5px' },
          },
          {
            fldName: 'description',
            fldLabel: 'Описание:',
            fldValue: item.description || '',
            fldIsTextarea: true,
            fldLabelStyle: { width: '300px', textAlign: 'right', paddingRight: '5px' },
            fldValueStyle: { width: '300px', textAlign: 'left', borderRadius: '5px' },
          },
        ],
      }
      this.isCustomConfirmVisible = true
    },

    /**
     * BR-376 / BR-377 (аудит #336, пакет PKG-S3-31, OpenProject #403).
     *
     * BR-377. `POST /api/authors/updateauthor` — НЕ patch: перезаписывает все
     * переданные поля. Модалка слала полный снимок 15 полей, поэтому правки,
     * сделанные другим админом/синхронизацией, пока модалка была открыта, молча
     * откатывались (lost update). Теперь в payload уходят только ИЗМЕНЁННЫЕ поля
     * (diff со снимком), а `id` — обязательный идентификатор.
     *
     * BR-376. Результат сохранения проверяется: `promisedXMLHttpRequest` резолвит
     * строкой (`xhr.response`), поэтому `result !== 0` было истинно ВСЕГДА. Бэкенд
     * отдаёт `0`, если автор не найден (HTTP 200) — такой ответ раньше считался
     * успехом. Теперь сравнение строковое, а отказ показывается пользователю.
     *
     * @param {object} author — значения полей модалки.
     */
    doChangeValue(author) {
      const snapshot = this.authorEditSnapshot || {}
      const payload = { id: author.id }
      for (const key of Object.keys(author)) {
        if (key === 'id' || key === 'confirmed') continue
        if (author[key] !== snapshot[key]) payload[key] = author[key]
      }
      this.$store
        .dispatch('setAuthorValuePromise', payload)
        .then((result) => {
          // result — строка ответа сервера (id автора) либо '0', если автор не найден.
          if (String(result) !== '0' && Number(result) > 0) {
            this.$store.dispatch('loadOneRecord', result)
          } else {
            this.showAuthorError('Автор не найден на сервере — изменения не сохранены.')
          }
        })
        .catch((error) => {
          console.error('Ошибка при выполнении setAuthorValuePromise:', error)
          this.showAuthorError((error && error.message) || 'Не удалось сохранить автора.')
        })
    },
    /**
     * BR-376: показ ошибки сохранения пользователю (а не только в консоли).
     *
     * @param {string} message — текст ошибки.
     */
    showAuthorError(message) {
      this.authorError = message || 'Не удалось сохранить автора.'
    },

    closeCustomConfirm() {
      this.isCustomConfirmVisible = false
      // BR-377: снимок больше не нужен — сброс, чтобы следующая правка не
      // сравнивалась с чужим снимком.
      this.authorEditSnapshot = undefined
    },

    aliasesSummary(aliases) {
      if (!aliases) return '—'
      return (
        aliases
          .split(';')
          .map((a) => a.trim())
          .filter((a) => a.length > 0)
          .join(', ') || '—'
      )
    },

    editAliases(item) {
      this.aliasesAuthorId = item.id
      this.isAuthorAliasesVisible = true
    },

    closeAuthorAliases() {
      this.isAuthorAliasesVisible = false
    },

    editAlbums(item) {
      this.albumsAuthorId = item.id
      this.isAuthorAlbumsVisible = true
    },

    closeAuthorAlbums() {
      this.isAuthorAlbumsVisible = false
    },

    /**
     * specs/307-special-authors-zakroma-order: inline-редактирование sort_order.
     * Вызывается при клике на input — подсвечивает ячейку как редактируемую.
     */
    editSortOrder(item) {
      this.currentAuthorId = item.id
    },

    /**
     * specs/307-special-authors-zakroma-order: сохранение нового sort_order.
     *
     * Валидация (US3 acceptance 3):
     *  - пустое значение → трактуется как 0 (дефолт);
     *  - нечисловое → откат к предыдущему значению (браузер сам блокирует type=number, но
     *    защищаемся на всякий случай);
     *  - дробное → округление к ближайшему целому (Math.round);
     *  - вне диапазона INTEGER → clamp в [-2147483648, 2147483647].
     *
     * @param {Object} item — элемент строки таблицы (Author DTO).
     * @param {Event} event — change-event на input.
     */
    onSortOrderChange(item, event) {
      const raw = event.target.value
      let value = Number.parseInt(raw, 10)
      if (Number.isNaN(value)) {
        value = item.sortOrder != null ? item.sortOrder : 0
      } else {
        value = Math.round(value)
        const MIN_INT = -2147483648
        const MAX_INT = 2147483647
        if (value < MIN_INT) value = MIN_INT
        if (value > MAX_INT) value = MAX_INT
      }
      if (value === item.sortOrder) {
        // Ничего не изменилось — не дёргаем backend.
        event.target.value = String(value)
        return
      }
      // BR-370: apisUpdateAuthor — не generic-saver. Он требует author/ymId/vkId/
      // lastAlbum*/watched/skip, а `sortOrder` в прежнем payload отсутствовал вовсе:
      // каждое изменение колонки Sort давало HTTP 400 и откат значения. Собираем тот же
      // полный payload, что и модалка «Изменение автора» (AuthorAliasesModal.save).
      this.$store
        .dispatch('setAuthorValuePromise', buildAuthorUpdatePayload(item, { sortOrder: value }))
        .then(() => {
          // Оптимистично обновляем локальное значение в строке (без полного refetch).
          item.sortOrder = value
          event.target.value = String(value)
        })
        .catch((error) => {
          console.error('Ошибка при сохранении sortOrder:', error)
          // Откатываем UI к серверному значению.
          event.target.value = String(item.sortOrder != null ? item.sortOrder : 0)
        })
    },

    editAuthor(key) {
      this.$store.commit('setCurrentAuthorKey', key)
      this.isAuthorEditVisible = true
    },
    closeAuthorEdit() {
      this.isAuthorEditVisible = false
    },
    closeAuthorsFilter() {
      this.isAuthorsFilterVisible = false
    },
    closePictureEdit() {
      this.isPictureEditVisible = false
    },
    onRowClicked(item, index) {
      this.currentAuthor = item
      this.currentAuthorId = item.id
      console.log(`Row '${index}' clicked: `, item.id)
    },
    getCellStyle(data) {
      return {
        backgroundColor: data.item.color,
      }
    },
  },
}
</script>

<style>
/* BR-376: баннер ошибки сохранения автора. */
.authors-error-message {
  margin: 6px 0;
  padding: 6px 10px;
  border: 1px solid #a10000;
  border-radius: 4px;
  color: #a10000;
  background-color: #fff2f2;
  font-size: small;
}
.authors-bv-table {
  padding: 0;
  margin: 0;
  width: 100%;
  height: 100%;
  display: flex;
  flex-direction: column;
  align-items: center;
  font-family: Avenir, Helvetica, Arial, sans-serif;
}

.authors-bv-table-header {
  width: fit-content;
  display: flex;
  align-items: center;
  gap: 10px;
}

.authors-bv-table-body {
  width: fit-content;
}
.authors-bv-table-body th {
  position: relative;
}
.authors-bv-table-body th svg.bi {
  position: absolute;
  right: 2px;
  top: 50%;
  transform: translateY(-50%);
  opacity: 0 !important;
  transition: opacity 0.15s ease;
  pointer-events: none;
}
.authors-bv-table-body th:hover svg.bi {
  opacity: 0.6 !important;
}

.authors-bv-table-footer {
  margin-top: auto;
  display: flex;
  flex-direction: row;
  align-items: center;
}

.fld-author-id {
  min-width: 50px;
  max-width: 50px;
  text-align: center;
  font-size: small;
  white-space: nowrap;
  overflow: hidden;
}

.fld-author-id:hover {
  text-decoration: underline;
  cursor: pointer;
}
.fld-author {
  min-width: 300px;
  max-width: 300px;
  text-align: center;
  font-size: small;
  white-space: nowrap;
  overflow: hidden;
}
.fld-author:hover {
  text-decoration: underline;
  cursor: pointer;
}

.fld-ymId {
  min-width: 100px;
  max-width: 100px;
  text-align: center;
  font-size: small;
  white-space: nowrap;
  overflow: hidden;
}
.fld-ymId:hover {
  text-decoration: underline;
  cursor: pointer;
}

.fld-vkId {
  min-width: 100px;
  max-width: 100px;
  text-align: center;
  font-size: small;
  white-space: nowrap;
  overflow: hidden;
}
.fld-vkId:hover {
  text-decoration: underline;
  cursor: pointer;
}

.fld-lastAlbumYm {
  min-width: 300px;
  max-width: 300px;
  text-align: left;
  font-size: small;
  white-space: nowrap;
  overflow: hidden;
}

.fld-lastAlbumVk {
  min-width: 300px;
  max-width: 300px;
  text-align: left;
  font-size: small;
  white-space: nowrap;
  overflow: hidden;
}

.fld-lastAlbumProcessed {
  min-width: 300px;
  max-width: 300px;
  text-align: left;
  font-size: small;
  white-space: nowrap;
  overflow: hidden;
}

.fld-watched {
  min-width: 50px;
  max-width: 50px;
  text-align: center;
  font-size: small;
  white-space: nowrap;
  overflow: hidden;
}

.fld-skip {
  min-width: 50px;
  max-width: 50px;
  text-align: center;
  font-size: small;
  white-space: nowrap;
  overflow: hidden;
}
.fld-haveNewAlbum {
  min-width: 50px;
  max-width: 50px;
  text-align: center;
  font-size: small;
  white-space: nowrap;
  overflow: hidden;
}

.fld-aliases {
  min-width: 250px;
  max-width: 250px;
  text-align: left;
  font-size: small;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.fld-aliases:hover {
  text-decoration: underline;
  cursor: pointer;
}

/* specs/307-special-authors-zakroma-order: input для редактирования sort_order. */
.fld-sortOrder {
  min-width: 60px;
  max-width: 65px;
  text-align: center;
  font-size: small;
  padding: 2px 4px;
  border: 1px solid transparent;
  border-radius: 4px;
  background-color: transparent;
  cursor: text;
}
.fld-sortOrder:hover {
  border-color: var(--bs-border-color, #ced4da);
}
.fld-sortOrder:focus,
.fld-sortOrder-editing {
  border-color: var(--bs-primary, #0d6efd);
  background-color: var(--bs-white, #fff);
  outline: none;
}

.fld-albums-btn {
  border: solid 1px black;
  border-radius: 6px;
  padding: 3px 8px;
  font-size: small;
  background-color: antiquewhite;
  cursor: pointer;
}
.fld-albums-btn:hover {
  background-color: lightpink;
}

.fld-picture-preview {
  min-width: 50px;
  max-width: 125px;
  text-align: center;
  font-size: small;
  display: flex;
  align-items: center;
  justify-content: center;
  height: 54px; /* Примерная высота под изображение + отступы */
  overflow: hidden;
  background-color: black;
}
.fld-picture-preview:hover {
  cursor: pointer;
}

.btn-round-double {
  border: solid 1px black;
  border-radius: 6px;
  width: 50px;
  height: 50px;
  margin-left: 2px;
  background-color: antiquewhite;
}
.btn-round-double:hover {
  background-color: lightpink;
}
.btn-round-double:focus {
  background-color: darksalmon;
}
.btn-round-double[disabled] {
  background-color: lightgray;
}
.icon-40 {
  width: 40px;
  height: 40px;
}

/* specs/358-rows-per-page: поле ввода «Строк на странице» — выровнено по центру
   с кнопками пагинации. Bootstrap .form-control имеет min-height через padding
   + font-size, что смещает baseline относительно .btn-sm кнопок. */
#rows-per-page-authors {
  padding: 0.25rem 0.5rem !important;
  line-height: 1.5 !important;
  height: 31px !important;
  font-size: 0.875rem !important;
  text-align: center;
  align-self: center;
}

/* specs/358-rows-per-page: убрать дефолтный margin-bottom у <b-pagination>
   внутри header-div, чтобы pagination был выровнен по центральной оси
   с input (без смещения baseline вниз). */
.authors-bv-table-header .pagination,
.authors-bv-table-header ul.pagination {
  margin-bottom: 0 !important;
}
</style>
