<template>
  <div class="llmview">
    <!-- Отдельная страница «LLM» (решение владельца 2026-12-26, отменяет решение 463 Q1
         «отдельный роут НЕ создаётся»): ссылка в левой панели, роут /llm. -->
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

<style scoped>
.llmview {
  display: flex;
  flex-direction: column;
  margin: 10px auto;
  width: 100%;
  max-width: 960px;
  padding: 0 16px;
}
</style>
