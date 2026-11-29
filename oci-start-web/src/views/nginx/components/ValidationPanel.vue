<script setup lang="ts">
import { computed } from 'vue'
import type { NginxValidationFailure } from '@/api/nginx'
import { useNginxText } from '../useNginx'

const props = defineProps<{ failure: NginxValidationFailure }>()
const emit = defineEmits<{ dismiss: [] }>()
const { n, copy } = useNginxText()
const location = computed(() => {
  const line = props.failure.errorLine
  if (!line) return ''
  return [line.file, line.line != null ? n('validation.line', { line: line.line }) : ''].filter(Boolean).join(' · ')
})
const outputLines = computed(() => props.failure.nginxOutput.split('\n').map(text => ({
  text, error: /\[(emerg|alert|crit|error)\]/.test(text) || (!!props.failure.errorLine?.message && text.includes(props.failure.errorLine.message)),
})))
</script>

<template>
  <section class="nginx-validation" role="alert">
    <header>
      <i class="i-mdi-alert-octagon-outline" aria-hidden="true" />
      <div>
        <strong>{{ n('validation.title') }}</strong>
        <p>{{ n('validation.hint') }}</p>
      </div>
      <button type="button" class="nginx-icon-btn" :title="n('common.copy')" :aria-label="n('common.copy')" @click="copy(failure.nginxOutput)"><i class="i-mdi-content-copy" aria-hidden="true" /></button>
      <button type="button" class="nginx-icon-btn" :title="n('common.dismiss')" :aria-label="n('common.dismiss')" @click="emit('dismiss')"><i class="i-mdi-close" aria-hidden="true" /></button>
    </header>
    <p v-if="failure.errorLine" class="nginx-validation-line"><span v-if="location" class="nginx-mono">{{ location }}</span>{{ failure.errorLine.message }}</p>
    <pre class="nginx-validation-output"><span v-for="(line, index) in outputLines" :key="index" :class="{ 'is-error': line.error }">{{ line.text }}
</span></pre>
  </section>
</template>
