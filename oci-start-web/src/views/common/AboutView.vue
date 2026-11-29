<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import HeaderVersion from '@/components/header/HeaderVersion.vue'
import { headerVersionSnapshot } from '@/api/headerVersion'
const { t } = useI18n()
const details = ref<InstanceType<typeof HeaderVersion>>()
onMounted(() => details.value?.open())
</script>

<template>
  <section class="about-page">
    <p>{{ t('headerVersion.author') }}</p>
    <dl><dt>{{ t('headerVersion.currentVersion') }}</dt><dd>{{ headerVersionSnapshot?.currentVersion || t('headerVersion.unavailable') }}</dd></dl>
    <button type="button" class="about-open" @click="details?.open()">{{ t('headerVersion.about') }}</button>
    <HeaderVersion ref="details"/>
  </section>
</template>

<style scoped>
.about-page { padding: 20px; border-radius: var(--r-card); background: var(--bg-card); color: var(--text-primary); box-shadow: var(--shadow-card); }
dl { display: flex; align-items: baseline; justify-content: space-between; gap: 12px; margin: 14px 0; padding: 10px 12px; border-radius: 10px; background: var(--bg-search); }
dt { color: var(--text-secondary); font-size: var(--font-size-secondary); }
dd { margin: 0; font-weight: 600; font-variant-numeric: tabular-nums; }
.about-open { min-block-size: var(--mobile-btn-h, 34px); border: 1px solid var(--border); border-radius: var(--r-btn); padding: 6px 14px; background: var(--bg-card); color: var(--text-primary); font: 500 var(--font-size-secondary)/1.4 var(--sans); cursor: pointer; }
</style>
