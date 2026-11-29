<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { fetchGlobalLogs, fetchSiteLogs, isAbort, nginxErrorMessage, type LogResult, type LogType } from '@/api/nginx'
import GhostBtn from '@/components/GhostBtn.vue'
import { useNginxText } from '../useNginx'

/** Tail viewer for global logs or a single site's logs (siteId). */
const props = withDefaults(defineProps<{ siteId?: number | null; height?: string }>(), { siteId: null, height: '360px' })
const { n } = useNginxText()
const type = ref<LogType>('access')
const lines = ref(200)
const auto = ref(false)
const follow = ref(true)
const query = ref('')
const result = ref<LogResult | null>(null)
const loading = ref(false)
const error = ref('')
const box = ref<HTMLElement | null>(null)
let controller: AbortController | undefined
let timer: ReturnType<typeof setInterval> | undefined

async function load() {
  controller?.abort()
  const active = new AbortController()
  controller = active
  loading.value = true
  try {
    result.value = props.siteId != null
      ? await fetchSiteLogs(props.siteId, type.value, lines.value, { signal: active.signal })
      : await fetchGlobalLogs(type.value, lines.value, { signal: active.signal })
    error.value = ''
    if (follow.value) { await nextTick(); if (box.value) box.value.scrollTop = box.value.scrollHeight }
  } catch (cause) {
    if (!isAbort(cause)) error.value = nginxErrorMessage(cause, n('logs.loadFailed'))
  } finally {
    if (controller === active) { loading.value = false; controller = undefined }
  }
}
watch([type, lines, () => props.siteId], load)
watch(auto, on => {
  if (timer) clearInterval(timer)
  timer = on ? setInterval(() => { if (document.visibilityState === 'visible' && !loading.value) void load() }, 5000) : undefined
})
onMounted(load)
onBeforeUnmount(() => { controller?.abort(); if (timer) clearInterval(timer) })

function escape(value: string) {
  return value.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
}
const rendered = computed(() => {
  const rows = result.value?.lines ?? []
  const needle = query.value.trim()
  if (!needle) return rows.map(row => ({ html: escape(row), hit: false }))
  const pattern = new RegExp(needle.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'), 'gi')
  return rows.map(row => {
    const hit = pattern.test(row)
    pattern.lastIndex = 0
    return { html: hit ? escape(row).replace(new RegExp(escape(needle).replace(/[.*+?^${}()|[\]\\]/g, '\\$&'), 'gi'), match => `<mark>${match}</mark>`) : escape(row), hit }
  })
})
const hits = computed(() => rendered.value.filter(row => row.hit).length)
</script>

<template>
  <div class="nginx-logs">
    <div class="nginx-logs-bar">
      <el-segmented v-model="type" :options="[{ label: n('logs.access'), value: 'access' }, { label: n('logs.error'), value: 'error' }]" :aria-label="n('logs.type')" />
      <el-select v-model="lines" class="nginx-logs-lines" :aria-label="n('logs.lines')">
        <el-option v-for="count in [100, 200, 500]" :key="count" :value="count" :label="n('logs.lineCount', { count })" />
      </el-select>
      <label class="nginx-search nginx-logs-search">
        <i class="i-mdi-magnify" aria-hidden="true" />
        <input v-model="query" type="search" :placeholder="n('logs.search')" :aria-label="n('logs.search')" autocomplete="off" spellcheck="false">
        <small v-if="query.trim()">{{ n('logs.hits', { count: hits }) }}</small>
      </label>
      <label class="nginx-check"><el-switch v-model="auto" size="small" />{{ n('logs.auto') }}</label>
      <label class="nginx-check"><el-switch v-model="follow" size="small" />{{ n('logs.follow') }}</label>
      <GhostBtn :loading="loading" :aria-label="n('common.refresh')" :title="n('common.refresh')" @click="load"><i class="i-mdi-refresh" aria-hidden="true" /></GhostBtn>
    </div>
    <p v-if="result?.file" class="nginx-logs-file nginx-mono">{{ result.file }}</p>
    <p v-if="error" class="nginx-inline-note is-error" role="alert">{{ error }}</p>
    <div ref="box" class="nginx-console nginx-logs-console" :style="{ height }" tabindex="0" :aria-busy="loading || undefined" :aria-label="n('logs.title')">
      <p v-if="!rendered.length" class="nginx-logs-empty">{{ loading ? n('common.loading') : n('logs.empty') }}</p>
      <div v-for="(row, index) in rendered" v-else :key="index" class="nginx-log-line" :class="{ 'is-hit': row.hit }" v-html="row.html" />
    </div>
  </div>
</template>
