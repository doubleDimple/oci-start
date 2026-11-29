<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { applyRuntime, nginxErrorMessage, nginxValidationFailure } from '@/api/nginx'
import { useNginx, useNginxText } from '../useNginx'

const emit = defineEmits<{ jump: [target: 'sites' | 'certs' | 'expiring' | 'service'] }>()
const { n, text } = useNginxText()
const store = useNginx()
const status = computed(() => store.status.value)
const applying = ref(false)
const state = computed(() => !status.value ? 'unknown' : !status.value.installed ? 'missing' : status.value.running ? 'running' : 'stopped')

async function apply() {
  if (applying.value) return
  applying.value = true
  try {
    const result = await applyRuntime({ silent: true })
    ElMessage.success(n(result.offline ? 'status.appliedOffline' : 'status.applied'))
    await Promise.all([store.refreshStatus(), store.reloadSites(), store.reloadStreams()])
  } catch (cause) {
    const failure = nginxValidationFailure(cause)
    ElMessage.error(failure ? `${n('validation.title')}: ${failure.errorLine?.message || failure.nginxOutput.split('\n')[0]}` : nginxErrorMessage(cause, n('common.failed')))
  } finally { applying.value = false }
}
</script>

<template>
  <div class="nginx-strip" :aria-busy="store.statusLoading.value || undefined">
    <template v-if="status">
      <button
        type="button"
        class="nginx-runtime-chip"
        :class="`is-${state}`"
        :title="n('tabs.service')"
        @click="emit('jump', 'service')"
      >
        <span class="nginx-dot" aria-hidden="true" />
        <strong>{{ n(`status.state.${state}`) }}</strong>
        <span class="nginx-runtime-sep" aria-hidden="true">·</span>
        <span class="nginx-runtime-meta">
          {{ status.version ? `${status.flavor || 'nginx'} ${status.version}` : n(`status.mode.${status.mode}`) }}
        </span>
      </button>

      <button
        v-if="status.expiringCertificates > 0"
        type="button"
        class="nginx-strip-metric is-warning"
        @click="emit('jump', 'expiring')"
      >
        <i class="i-mdi-clock-alert-outline" aria-hidden="true" />
        {{ n('status.expiring', { count: status.expiringCertificates }) }}
      </button>

      <div v-if="status.pendingChanges || status.lastApplyError" class="nginx-strip-alerts">
        <span v-if="status.lastApplyError" class="nginx-strip-alert is-error" :title="status.lastApplyError">
          <i class="i-mdi-alert-circle-outline" aria-hidden="true" />
          {{ n('status.lastApplyError') }}: {{ text(status.lastApplyError) }}
        </span>
        <span v-else class="nginx-strip-alert is-warning">
          <i class="i-mdi-progress-alert" aria-hidden="true" />
          {{ n('status.pending') }}
        </span>
        <button type="button" class="nginx-strip-apply" :disabled="applying" @click="apply">
          <span v-if="applying" class="nginx-spinner" aria-hidden="true" />
          <i v-else class="i-mdi-flash-outline" aria-hidden="true" />
          {{ n('status.apply') }}
        </button>
      </div>
    </template>

    <span v-else-if="store.statusError.value" class="nginx-strip-error">{{ n('status.loadFailed') }}</span>
    <span v-else class="nginx-skeleton is-inline" aria-hidden="true" />
  </div>
</template>
