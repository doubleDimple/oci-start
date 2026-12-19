<script setup lang="ts">
import './settings-layout.scss'

defineProps<{
  title: string
  icon?: string
  titleId?: string
  error?: string
}>()
</script>

<template>
  <section class="settings-panel" :aria-label="title">
    <header class="settings-panel-head">
      <slot name="heading">
        <h3 :id="titleId">
          <i v-if="icon" :class="icon" aria-hidden="true" />
          {{ title }}
        </h3>
      </slot>
      <slot name="status" />
    </header>
    <div class="settings-panel-body">
      <slot />
      <p v-if="error" class="settings-inline-error" role="alert">{{ error }}</p>
    </div>
    <footer v-if="$slots.footer" class="settings-panel-footer">
      <slot name="footer" />
    </footer>
  </section>
</template>
