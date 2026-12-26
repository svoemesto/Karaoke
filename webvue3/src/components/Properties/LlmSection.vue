<template>
  <div class="llm-section">
    <!-- Блок 1: «Пресет DSH» (статус фасада + выбор провайдера/модели) -->
    <div class="card mb-3">
      <div class="card-header d-flex justify-content-between align-items-center">
        <span class="fw-bold">LLM — «Пресет DSH»</span>
        <button
          class="btn btn-outline-secondary btn-sm"
          type="button"
          :disabled="isLoading"
          @click="loadProviders"
        >
          {{ isLoading ? 'Обновление…' : 'Обновить список' }}
        </button>
      </div>
      <div class="card-body">
        <!-- Статус фасада (ui-contract § 1): доступен/недоступен + сообщение при отказе -->
        <div v-if="isLoading" class="d-flex align-items-center gap-2 text-muted small mb-3">
          <span class="spinner-border spinner-border-sm text-primary" role="status" />
          Загрузка списка провайдеров…
        </div>
        <div v-else-if="facadeAvailable" class="alert alert-success py-2 small mb-3">
          Фасад DSH доступен
        </div>
        <div v-else class="alert alert-danger py-2 small mb-3" v-text="facadeError" />

        <!-- US3 AC1: при недоступном фасаде выбор из списка недоступен — понятное
             сообщение; ручной ввод — в блоке «Ручной fallback» ниже (решение 463 Q3а). -->
        <div v-if="!facadeAvailable && !isLoading" class="alert alert-warning py-2 small mb-0">
          Выбор из списка недоступен: {{ facadeError }} — введите провайдера вручную в блоке «Ручной
          fallback» ниже
        </div>

        <!-- Выбор пресета DSH (решение 463 Q5: два уровня) -->
        <template v-if="facadeAvailable && providers.length > 0">
          <div class="row g-3">
            <div class="col-md-6">
              <label for="llm-provider-select" class="form-label small fw-bold">Провайдер</label>
              <select
                id="llm-provider-select"
                v-model="selectedProviderKey"
                class="form-select form-select-sm"
                @change="onProviderChange"
              >
                <option value="">— не выбран (работает fallback) —</option>
                <option v-for="provider in providers" :key="provider.key" :value="provider.key">
                  {{ provider.displayName || provider.key }}
                </option>
              </select>
            </div>

            <div v-if="selectedProvider" class="col-md-6">
              <label for="llm-model-select" class="form-label small fw-bold">Модель</label>
              <select
                id="llm-model-select"
                v-model="selectedModelId"
                class="form-select form-select-sm"
              >
                <option value="">— не выбрана —</option>
                <option v-for="model in providerModels" :key="model.id" :value="model.id">
                  {{ model.name || model.id }}
                </option>
              </select>
            </div>
          </div>

          <!-- edge case спеки: ключ провайдера не настроен в DSH — выбор не блокируется,
               но оператор видит риск (запросы будут отклонены фасадом с 409) -->
          <div
            v-if="selectedProvider && !selectedProvider.keyConfigured"
            class="alert alert-warning py-2 small mt-3 mb-0"
          >
            Ключ провайдера не настроен в DSH — запросы через этого провайдера будут отклонены
          </div>

          <div class="d-flex align-items-center gap-3 mt-3">
            <button
              class="btn btn-primary btn-sm"
              type="button"
              :disabled="isSaving || !selectedProviderKey || !selectedModelId"
              @click="savePreset"
            >
              {{ isSaving ? 'Сохранение…' : 'Сохранить пресет' }}
            </button>
            <!-- Ключи провайдеров НЕ отображаются (FR-004): только факт «токен задан/не задан» -->
            <span class="text-muted small" v-text="facadeTokenFact" />
          </div>
          <div
            v-if="saveError"
            class="alert alert-danger py-2 small mt-2 mb-0"
            v-text="saveError"
          />
        </template>

        <!-- SC-006: обратная совместимость видна оператору — работает fallback LM Studio -->
        <div v-if="fallbackActive" class="alert alert-success py-2 small mt-2 mb-0">
          Пресет DSH не выбран — работает fallback LM Studio (lmStudioUrl)
        </div>
      </div>
    </div>

    <!-- Блок 2: ручной fallback (решение 463 Q3а / FR-007) -->
    <div class="card mb-3">
      <div class="card-header fw-bold">Ручной fallback (OpenAI-compatible)</div>
      <div class="card-body">
        <div class="row g-3">
          <div class="col-md-6">
            <label for="llm-fallback-url" class="form-label small fw-bold"
              >URL провайдера (lmStudioUrl)</label
            >
            <input
              id="llm-fallback-url"
              v-model="lmStudioUrl"
              type="text"
              class="form-control form-control-sm"
            />
          </div>
          <div class="col-md-6">
            <label for="llm-fallback-model" class="form-label small fw-bold"
              >Модель (lmStudioModel)</label
            >
            <input
              id="llm-fallback-model"
              v-model="lmStudioModel"
              type="text"
              class="form-control form-control-sm"
            />
          </div>
          <div class="col-md-6">
            <label for="llm-fallback-key" class="form-label small fw-bold"
              >Ключ (lmStudioApiKey)</label
            >
            <input
              id="llm-fallback-key"
              v-model="lmStudioApiKey"
              type="password"
              autocomplete="off"
              class="form-control form-control-sm"
            />
          </div>
          <div class="col-md-6">
            <label for="llm-fallback-timeout" class="form-label small fw-bold"
              >Таймаут, мс (lmStudioTimeoutMs)</label
            >
            <input
              id="llm-fallback-timeout"
              v-model.number="lmStudioTimeoutMs"
              type="number"
              min="1000"
              class="form-control form-control-sm"
            />
          </div>
        </div>
        <div class="mt-3">
          <button
            class="btn btn-primary btn-sm"
            type="button"
            :disabled="isSavingFallback"
            @click="saveFallback"
          >
            {{ isSavingFallback ? 'Сохранение…' : 'Сохранить fallback' }}
          </button>
        </div>
        <div
          v-if="fallbackError"
          class="alert alert-danger py-2 small mt-2 mb-0"
          v-text="fallbackError"
        />
      </div>
    </div>
  </div>
</template>

<script>
import { promisedXMLHttpRequest } from '../../lib/utils.js'

/**
 * Секция «LLM» — содержимое отдельной страницы «LLM» (/llm, LlmView.vue; specs/796-llm-provider-config,
 * KARAOKE-467; contracts/ui-contract.md): статус хост-фасада DSH-провайдеров, выбор «Пресета DSH»
 * (провайдер → модель), предупреждение о ненастроенном ключе, ручной fallback.
 *
 * Данные — GET /api/llm/providers (stateless, FR-013) при загрузке + кнопка
 * «Обновить список»; сохранение — штатный POST /api/properties/setproperty (FR-010),
 * БЕЗ перезапуска приложения (US1/SC-001). Значения ключей провайдеров не
 * отображаются (FR-004); llmFacadeToken — только факт «задан/не задан».
 *
 * @see knowledge/product/features/llm-provider-config.md
 */
export default {
  name: 'LlmSection',
  data() {
    return {
      isLoading: false,
      facadeAvailable: false,
      facadeError: '',
      providers: [],
      selectedProviderKey: '',
      selectedModelId: '',
      isSaving: false,
      saveError: '',
      facadeTokenFact: 'Токен фасада: не задан',
      fallbackConfigured: false,
      lmStudioUrl: '',
      lmStudioModel: '',
      lmStudioApiKey: '',
      lmStudioTimeoutMs: 120000,
      isSavingFallback: false,
      fallbackError: '',
    }
  },
  computed: {
    selectedProvider() {
      return this.providers.find((provider) => provider.key === this.selectedProviderKey) || null
    },
    providerModels() {
      return this.selectedProvider ? this.selectedProvider.models || [] : []
    },
    // SC-006: индикатор fallback показывается ТОЛЬКО когда пресет НЕ выбран
    // (провайдер/модель пустые) и lmStudio* настроен. При выбранном пресете и
    // упавшем фасаде — FR-009: ошибка без переключения на lmStudio*, индикатор
    // не должен выгляать как «активный fallback».
    fallbackActive() {
      return !this.selectedProviderKey && !this.selectedModelId && this.fallbackConfigured
    },
  },
  mounted() {
    this.loadProviders()
    this.loadProperties()
  },
  methods: {
    async loadProviders() {
      this.isLoading = true
      this.saveError = ''
      try {
        const response = await promisedXMLHttpRequest({
          method: 'GET',
          url: '/api/llm/providers',
          timeout: 15000,
        })
        const payload = JSON.parse(response)
        this.facadeAvailable = Boolean(payload.facade?.available)
        this.providers = payload.facade?.providers || []
        this.facadeError = payload.facade?.error || 'Фасад DSH недоступен'
        this.fallbackConfigured = Boolean(payload.fallbackConfigured)
        if (payload.current) {
          this.selectedProviderKey = payload.current.llmProvider || ''
          this.selectedModelId = payload.current.llmModel || ''
        }
      } catch (error) {
        this.facadeAvailable = false
        this.providers = []
        this.facadeError = `Не удалось загрузить список провайдеров: ${error.message}`
      } finally {
        this.isLoading = false
      }
    },

    async loadProperties() {
      // Факт «llmFacadeToken задан/не задан» — значение в UI НЕ отображается (FR-004).
      try {
        const response = await promisedXMLHttpRequest({
          method: 'POST',
          url: '/api/properties/getproperty',
          params: { key: 'llmFacadeToken' },
        })
        const property = JSON.parse(response).property
        this.facadeTokenFact =
          property && property.value ? 'Токен фасада: задан' : 'Токен фасада: не задан'
      } catch (_error) {
        this.facadeTokenFact = 'Токен фасада: неизвестно'
      }
      // Ручной fallback — существующие свойства lmStudio* (FR-007/FR-008).
      const keys = ['lmStudioUrl', 'lmStudioModel', 'lmStudioApiKey', 'lmStudioTimeoutMs']
      for (const key of keys) {
        try {
          const response = await promisedXMLHttpRequest({
            method: 'POST',
            url: '/api/properties/getproperty',
            params: { key },
          })
          const property = JSON.parse(response).property
          const value = property ? property.value : ''
          if (key === 'lmStudioUrl') this.lmStudioUrl = value
          if (key === 'lmStudioModel') this.lmStudioModel = value
          if (key === 'lmStudioApiKey') this.lmStudioApiKey = value
          if (key === 'lmStudioTimeoutMs') this.lmStudioTimeoutMs = Number(value) || 120000
        } catch (_error) {
          // Свойство отсутствует в дайджесте — оставляем дефолт секции.
        }
      }
    },

    onProviderChange() {
      this.selectedModelId = ''
      this.saveError = ''
    },

    async savePreset() {
      this.isSaving = true
      this.saveError = ''
      try {
        await promisedXMLHttpRequest({
          method: 'POST',
          url: '/api/properties/setproperty',
          params: { key: 'llmProvider', stringValue: this.selectedProviderKey },
        })
        await promisedXMLHttpRequest({
          method: 'POST',
          url: '/api/properties/setproperty',
          params: { key: 'llmModel', stringValue: this.selectedModelId },
        })
      } catch (error) {
        // BR-245-паттерн: явная причина, не тихий no-op.
        this.saveError = `Не удалось сохранить пресет: ${error.message}`
      } finally {
        this.isSaving = false
      }
    },

    async saveFallback() {
      this.isSavingFallback = true
      this.fallbackError = ''
      try {
        const fields = [
          { key: 'lmStudioUrl', value: this.lmStudioUrl },
          { key: 'lmStudioModel', value: this.lmStudioModel },
          { key: 'lmStudioApiKey', value: this.lmStudioApiKey },
          { key: 'lmStudioTimeoutMs', value: String(this.lmStudioTimeoutMs) },
        ]
        for (const field of fields) {
          await promisedXMLHttpRequest({
            method: 'POST',
            url: '/api/properties/setproperty',
            params: { key: field.key, stringValue: field.value },
          })
        }
      } catch (error) {
        this.fallbackError = `Не удалось сохранить fallback: ${error.message}`
      } finally {
        this.isSavingFallback = false
      }
    },
  },
}
</script>

<style scoped>
/* Оформление — стандартные классы Bootstrap 5 (card/form-select/btn/alert), как в остальной
   админке; локальных цветов/рамок нет. */
.llm-section {
  width: 100%;
}
</style>
