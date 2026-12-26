<template>
  <div class="propertiestable">
    <!-- specs/796-llm-provider-config (KARAOKE-467): секция «LLM» — отдельная карточка
         рядом с PropertiesTable (решение 463 Q1; отдельный роут НЕ создаётся). -->
    <LlmSection />
    <PropertiesTable />
  </div>
</template>

<script>
import PropertiesTable from '../components/Properties/PropertiesTable.vue'
import LlmSection from '../components/Properties/LlmSection.vue'

/**
 * View-страница «Properties» — основной layout и data-fetching.
 *
 * @see AGENTS.md
 */
export default {
  name: 'PropertiesView',
  components: {
    PropertiesTable,
    LlmSection,
  },
}
</script>

<style scoped>
.propertiestable {
  display: flex;
  flex-direction: column;
  margin: 10px auto;
  justify-content: center;
  align-items: center;
}
</style>
