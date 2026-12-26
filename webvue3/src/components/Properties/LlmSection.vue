<template>
  <div class="llm-section">
    <h5>LLM — «Пресет DSH»</h5>

    <!-- Статус фасада (ui-contract § 1): доступен/недоступен + сообщение при отказе -->
    <div v-if="isLoading" class="llm-status">Загрузка списка провайдеров…</div>
    <div v-else-if="facadeAvailable" class="llm-status llm-status-ok">Фасад DSH доступен</div>
    <div v-else class="llm-status llm-status-down" v-text="facadeError" />

    <button
      class="llm-refresh"
      type="button"
      :disabled="isLoading"
      @click="loadProviders"
      v-text="isLoading ? 'Обновление…' : 'Обновить список'"
    />

    <!-- US3 AC1: при недоступном фасаде выбор из списка недоступен — понятное
         сообщение; ручной ввод — в блоке ниже (решение 463 Q3а). -->
    <div v-if="!facadeAvailable && !isLoading" class="llm-fallback-note">
      Выбор из списка недоступен: {{ facadeError }} — введите провайдера вручную в блоке «Ручной
      fallback» ниже
    </div>

    <!-- Выбор пресета DSH (решение 463 Q5: два уровня) -->
    <div v-if="facadeAvailable && providers.length > 0" class="llm-preset">
      <div class="llm-field">
        <label for="llm-provider-select">Провайдер</label>
        <select id="llm-provider-select" v-model="selectedProviderKey" @change="onProviderChange">
          <option value="">— не выбран (работает fallback) —</option>
          <option v-for="provider in providers" :key="provider.key" :value="provider.key">
            {{ provider.displayName || provider.key }}
          </option>
        </select>
      </div>

      <!-- edge case спеки: ключ провайдера не настроен в DSH — выбор не блокируется,
           но оператор видит риск (запросы будут отклонены фасадом с 409) -->
      <div v-if="selectedProvider && !selectedProvider.keyConfigured" class="llm-warning">
        Ключ провайдера не настроен в DSH — запросы через этого провайдера будут отклонены
      </div>

      <div v-if="selectedProvider" class="llm-field">
        <label for="llm-model-select">Модель</label>
        <select id="llm-model-select" v-model="selectedModelId">
          <option value="">— не выбрана —</option>
          <option v-for="model in providerModels" :key="model.id" :value="model.id">
            {{ model.name || model.id }}
          </option>
        </select>
      </div>

      <button
        class="llm-save"
        type="button"
        :disabled="isSaving || !selectedProviderKey || !selectedModelId"
        @click="savePreset"
        v-text="isSaving ? 'Сохранение…' : 'Сохранить пресет'"
      />

      <!-- Ключи провайдеров НЕ отображаются (FR-004): только факт «токен фасада задан/не задан» -->
      <div class="llm-token-fact" v-text="facadeTokenFact" />

      <div v-if="saveError" class="llm-error" v-text="saveError" />
    </div>

    <!-- SC-006: обратная совместимость видна оператору — работает fallback LM Studio -->
    <div v-if="fallbackActive" class="llm-fallback-active">
      Пресет DSH не выбран — работает fallback LM Studio (lmStudioUrl)
    </div>

    <!-- Ручной fallback (решение 463 Q3а / FR-007): отдельный блок всегда -->
    <div class="llm-fallback">
      <h6>Ручной fallback (OpenAI-compatible)</h6>
      <div class="llm-field">
        <label for="llm-fallback-url">URL провайдера (lmStudioUrl)</label>
        <input id="llm-fallback-url" v-model="lmStudioUrl" type="text" />
      </div>
      <div class="llm-field">
        <label for="llm-fallback-model">Модель (lmStudioModel)</label>
        <input id="llm-fallback-model" v-model="lmStudioModel" type="text" />
      </div>
      <div class="llm-field">
        <label for="llm-fallback-key">Ключ (lmStudioApiKey)</label>
        <input id="llm-fallback-key" v-model="lmStudioApiKey" type="password" autocomplete="off" />
      </div>
      <div class="llm-field">
        <label for="llm-fallback-timeout">Таймаут, мс (lmStudioTimeoutMs)</label>
        <input
          id="llm-fallback-timeout"
          v-model.number="lmStudioTimeoutMs"
          type="number"
          min="1000"
        />
      </div>
      <button
        class="llm-save"
        type="button"
        :disabled="isSavingFallback"
        @click="saveFallback"
        v-text="isSavingFallback ? 'Сохранение…' : 'Сохранить fallback'"
      />
      <div v-if="fallbackError" class="llm-error" v-text="fallbackError" />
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
.llm-section {
  margin: 10px 0 20px 0;
  padding: 12px 16px;
  border: 1px solid #d0d0d0;
  border-radius: 8px;
  background: #fafafa;
  max-width: 900px;
  width: 100%;
}

.llm-section h5 {
  margin-top: 0;
}

.llm-section h6 {
  margin: 8px 0;
}

.llm-status {
  margin: 8px 0;
}

.llm-status-ok {
  color: #1a7f37;
}

.llm-status-down {
  color: #b42318;
}

.llm-refresh,
.llm-save {
  margin: 8px 0;
  padding: 4px 12px;
}

.llm-field {
  display: flex;
  flex-direction: column;
  gap: 4px;
  margin: 8px 0;
  max-width: 500px;
}

.llm-warning {
  color: #b45309;
  margin: 6px 0;
}

.llm-error {
  color: #b42318;
  margin: 6px 0;
}

.llm-token-fact {
  color: #555;
  font-size: 0.85rem;
  margin: 6px 0;
}

.llm-fallback-active {
  color: #1a7f37;
  margin: 8px 0;
}

.llm-fallback-note {
  color: #b45309;
  margin: 8px 0;
}

.llm-fallback {
  border-top: 1px solid #d0d0d0;
  margin-top: 12px;
  padding-top: 8px;
}
</style>
