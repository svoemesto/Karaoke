<template>
  <div class="container-fluid llm-view">
    <h2 class="mb-2">LLM</h2>
    <p class="text-muted small mb-3">
      Настройка LLM-провайдера: пресет DSH-фасада (провайдер → модель) или ручной fallback
      (OpenAI-compatible). Изменения применяются без перезапуска приложения.
    </p>
    <LlmSection />
  </div>
</template>

<script>
import LlmSection from '../components/Properties/LlmSection.vue'

/**
 * View-страница «LLM» — настройка LLM-провайдера (пресет DSH + ручной fallback).
 *
 * @see knowledge/product/features/llm-provider-config.md
 */
export default {
  name: 'LlmView',
  components: {
    LlmSection,
  },
}
</script>
