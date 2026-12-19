<script setup lang="ts">
defineProps<{
  icon: string
  title: string
  description: string
  guideTitle: string
  success?: boolean
}>()
</script>

<template>
  <div class="migration-workspace">
    <section class="migration-card migration-main">
      <header class="migration-panel-title">
        <i :class="[icon, { 'is-success': success }]" aria-hidden="true" />
        <h2 tabindex="-1">{{ title }}</h2>
      </header>
      <div class="migration-content">
        <p class="migration-intro">{{ description }}</p>
        <slot />
      </div>
      <footer class="migration-actions"><slot name="actions" /></footer>
    </section>

    <aside class="migration-card migration-guide" :aria-label="guideTitle">
      <header class="migration-panel-title">
        <i class="i-mdi-book-open-outline" aria-hidden="true" />
        <h3>{{ guideTitle }}</h3>
      </header>
      <div class="migration-guide-body"><slot name="guide" /></div>
    </aside>
  </div>
</template>
