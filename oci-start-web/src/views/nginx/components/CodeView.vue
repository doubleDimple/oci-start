<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import hljs from 'highlight.js/lib/core'
import nginx from 'highlight.js/lib/languages/nginx'
import { useNginxText } from '../useNginx'

hljs.registerLanguage('nginx', nginx)

const props = withDefaults(defineProps<{
  code: string
  language?: 'nginx' | 'diff' | 'plain'
  highlightLine?: number | null
  title?: string
  copyable?: boolean
  maxHeight?: string
  busy?: boolean
  emptyText?: string
}>(), { language: 'nginx', highlightLine: null, title: '', copyable: true, maxHeight: '420px', busy: false, emptyText: '' })
const { n, copy } = useNginxText()
const scroller = ref<HTMLElement | null>(null)

function escape(value: string) {
  return value.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
}
// Highlight line by line so each row stays self-contained (hljs escapes its input).
const lines = computed(() => props.code.replace(/\r\n/g, '\n').split('\n').map((line, index) => {
  let tone = ''
  let html: string
  if (props.language === 'nginx') html = line ? hljs.highlight(line, { language: 'nginx', ignoreIllegals: true }).value : ''
  else html = escape(line)
  if (props.language === 'diff') tone = line.startsWith('+') ? 'is-add' : line.startsWith('-') ? 'is-del' : ''
  return { number: index + 1, html, tone }
}))

watch(() => [props.highlightLine, props.code], async () => {
  if (!props.highlightLine) return
  await nextTick()
  scroller.value?.querySelector<HTMLElement>('.is-error')?.scrollIntoView({ block: 'center', behavior: 'smooth' })
}, { immediate: true })
</script>

<template>
  <div class="nginx-code" :aria-busy="busy || undefined">
    <div v-if="title || copyable" class="nginx-code-head">
      <span class="nginx-code-title">{{ title }}</span>
      <span v-if="busy" class="nginx-spinner" aria-hidden="true" />
      <button v-if="copyable && code" type="button" class="nginx-icon-btn" :title="n('common.copy')" :aria-label="n('common.copy')" @click="copy(code)"><i class="i-mdi-content-copy" aria-hidden="true" /></button>
    </div>
    <div ref="scroller" class="nginx-code-body" :style="{ maxHeight }" tabindex="0">
      <p v-if="!code" class="nginx-code-empty">{{ emptyText || n('common.empty') }}</p>
      <pre v-else class="hljs"><code><span v-for="line in lines" :key="line.number" class="nginx-code-line" :class="[line.tone, { 'is-error': line.number === highlightLine }]"><span class="nginx-code-gutter" aria-hidden="true">{{ line.number }}</span><span class="nginx-code-text" v-html="line.html || ' '" /></span></code></pre>
    </div>
  </div>
</template>
