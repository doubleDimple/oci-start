<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { applyRuntime, installRuntime, runRuntimeAction, nginxErrorMessage, type RuntimeStatus, type Task } from '@/api/nginx'
import PrimaryBtn from '@/components/PrimaryBtn.vue'
import TaskTimeline from './TaskTimeline.vue'
import { useNginx, useNginxText } from '../useNginx'

/** Compact full-bleed runtime notice / 1-click installer banner inside the workspace card. */
const props = defineProps<{ status: RuntimeStatus }>()
const { n, copy } = useNginxText()
const store = useNginx()
const taskId = ref<string | null>(null)
const busy = ref(false)
const done = ref(false)
const output = ref<{ ok: boolean; text: string } | null>(null)

const problem = computed(() => props.status.problem)
const headline = computed(() => problem.value ? n(`problems.${problem.value}.title`) : n('setup.notInstalled'))
const summary = computed(() => problem.value ? n(`problems.${problem.value}.body`) : n(`setup.mode.${props.status.mode}`))

const action = computed<'install' | 'start' | 'apply' | null>(() => {
  if (problem.value === 'CONTAINER_EXITED') return 'start'
  if (problem.value === 'INCLUDE_MISSING') return 'apply'
  if (!props.status.installed && props.status.canInstall) return 'install'
  return null
})

/** Show a copyable command chip only when an actual CLI command/flag is actionable. */
const copyableCommand = computed(() => {
  if (problem.value === 'DOCKER_CLI_MISSING') {
    return '-v /var/run/docker.sock:/var/run/docker.sock -v /usr/bin/docker:/usr/bin/docker'
  }
  const detail = props.status.problemDetail?.trim() || ''
  if (detail && /(?:^|\s)(?:-v\s|--[a-z]|docker\s|systemctl\s|apt(?:-get)?\s|dnf\s|yum\s)/i.test(detail)) {
    return detail
  }
  return ''
})

const tone = computed(() => {
  if (done.value) return 'is-done'
  if (action.value === 'install') return 'is-brand'
  if (problem.value === 'NOT_LINUX') return 'is-info'
  return 'is-warning'
})

const icon = computed(() => {
  if (done.value) return 'i-mdi-check-circle-outline'
  if (action.value === 'install') return 'i-mdi-rocket-launch-outline'
  if (problem.value === 'NOT_LINUX') return 'i-mdi-information-outline'
  return 'i-mdi-alert-circle-outline'
})

async function run() {
  if (busy.value || !action.value) return
  busy.value = true
  output.value = null
  try {
    if (action.value === 'install') {
      taskId.value = (await installRuntime({ silent: true })).taskId
      return
    }
    if (action.value === 'start') {
      const result = await runRuntimeAction('start', { silent: true })
      output.value = { ok: result.ok, text: result.output }
      if (result.ok) await succeed()
    } else {
      const result = await applyRuntime({ silent: true })
      output.value = { ok: true, text: result.output || n('setup.applied') }
      await succeed()
    }
  } catch (cause) {
    output.value = { ok: false, text: nginxErrorMessage(cause, n('common.failed')) }
  } finally {
    if (!taskId.value) busy.value = false
  }
}

async function succeed() {
  done.value = true
  ElMessage.success(n('setup.success'))
  await Promise.all([store.refreshStatus(), store.reloadSites()])
}

function finished(task: Task) {
  busy.value = false
  if (task.status === 'SUCCESS') void succeed()
}
</script>

<template>
  <section class="nginx-runtime-banner" :class="tone" role="status">
    <div class="nginx-runtime-banner-row">
      <span class="nginx-runtime-banner-icon" aria-hidden="true"><i :class="icon" /></span>
      <div class="nginx-runtime-banner-copy">
        <div class="nginx-runtime-banner-line">
          <strong>{{ headline }}</strong>
          <span v-if="!problem" class="nginx-pill">{{ n(`status.mode.${status.mode}`) }}</span>
          <span class="nginx-runtime-banner-text">{{ summary }}</span>
        </div>
        <div v-if="copyableCommand" class="nginx-runtime-banner-cmd">
          <code class="nginx-mono">{{ copyableCommand }}</code>
          <button type="button" class="nginx-icon-btn is-ghost" :title="n('common.copy')" :aria-label="n('common.copy')" @click="copy(copyableCommand)">
            <i class="i-mdi-content-copy" aria-hidden="true" />
          </button>
        </div>
      </div>
      <div class="nginx-runtime-banner-actions">
        <PrimaryBtn v-if="action && !taskId" :loading="busy" @click="run">
          <i :class="action === 'install' ? 'i-mdi-download' : action === 'start' ? 'i-mdi-play' : 'i-mdi-auto-fix'" aria-hidden="true" />
          {{ n(`setup.action.${action}`) }}
        </PrimaryBtn>
        <button type="button" class="nginx-text-btn" :disabled="store.statusLoading.value" @click="store.refreshStatus()">
          <span v-if="store.statusLoading.value" class="nginx-spinner" aria-hidden="true" />
          <i v-else class="i-mdi-refresh" aria-hidden="true" />
          {{ n('setup.recheck') }}
        </button>
      </div>
    </div>

    <p v-if="output" class="nginx-inline-note nginx-runtime-banner-extra" :class="output.ok ? 'is-success' : 'is-error'">
      <span class="nginx-pre">{{ output.text }}</span>
    </p>
    <Transition name="nginx-fade">
      <div v-if="taskId" class="nginx-runtime-banner-extra">
        <TaskTimeline :task-id="taskId" show-logs @finished="finished" />
      </div>
    </Transition>
  </section>
</template>
