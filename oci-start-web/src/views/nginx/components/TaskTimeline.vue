<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import type { Task, TaskStep } from '@/api/nginx'
import { useTaskPoller } from '@/composables/useTaskPoller'
import { formatDuration, parseTime, useNginxText } from '../useNginx'

/** Live step timeline for INSTALL / CERTIFICATE / PROVISION tasks. Pass taskId to poll, or a task object. */
const props = withDefaults(defineProps<{ taskId?: string | null; task?: Task | null; showLogs?: boolean }>(), { taskId: null, task: null, showLogs: false })
const emit = defineEmits<{ finished: [task: Task]; update: [task: Task] }>()
const { n, has } = useNginxText()
const poller = useTaskPoller(task => emit('finished', task))
const current = computed(() => props.task ?? poller.task.value)
const logsOpen = ref(props.showLogs)
const logBox = ref<HTMLElement | null>(null)
const now = ref(Date.now())
let clock: ReturnType<typeof setInterval> | undefined

watch(() => props.taskId, id => { if (id) poller.start(id); else poller.stop() }, { immediate: true })
watch(() => poller.task.value, task => { if (task) emit('update', task) })
watch(() => current.value?.status, value => {
  if (value === 'RUNNING' && !clock) clock = setInterval(() => { now.value = Date.now() }, 1000)
  if (value !== 'RUNNING' && clock) { clearInterval(clock); clock = undefined }
}, { immediate: true })
onBeforeUnmount(() => { if (clock) clearInterval(clock) })

function stepLabel(step: TaskStep) {
  const type = current.value?.type
  const path = `task.steps.${type}.${step.key}`
  return type && has(path) ? n(path) : step.label || step.key
}
function stepElapsed(step: TaskStep) {
  const start = parseTime(step.startedAt)
  if (start == null || step.status === 'PENDING' || step.status === 'SKIPPED') return ''
  const finish = parseTime(step.finishedAt) ?? (step.status === 'RUNNING' ? now.value : null)
  return finish == null ? '' : formatDuration(finish - start)
}
const totalElapsed = computed(() => {
  const task = current.value
  const start = parseTime(task?.createdAt)
  if (!task || start == null) return ''
  return formatDuration((parseTime(task.finishedAt) ?? now.value) - start)
})
const icon: Record<TaskStep['status'], string> = {
  PENDING: 'i-mdi-circle-outline', RUNNING: '', SUCCESS: 'i-mdi-check-circle', FAILED: 'i-mdi-close-circle',
  SKIPPED: 'i-mdi-minus-circle-outline', WARNING: 'i-mdi-alert-circle',
}

// Follow the log tail unless the reader scrolled up.
watch(() => current.value?.logs.length, async () => {
  const box = logBox.value
  if (!box) return
  const atBottom = box.scrollHeight - box.scrollTop - box.clientHeight < 40
  await nextTick()
  if (atBottom) box.scrollTop = box.scrollHeight
})
watch(logsOpen, async open => { if (open) { await nextTick(); if (logBox.value) logBox.value.scrollTop = logBox.value.scrollHeight } })
</script>

<template>
  <section class="nginx-timeline" :aria-busy="current?.status === 'RUNNING' || undefined">
    <header v-if="current" class="nginx-timeline-head" :class="`is-${current.status.toLowerCase()}`">
      <span v-if="current.status === 'RUNNING'" class="nginx-spinner" aria-hidden="true" />
      <i v-else :class="current.status === 'SUCCESS' ? 'i-mdi-check-decagram' : 'i-mdi-alert-octagon'" aria-hidden="true" />
      <strong>{{ current.title || n(`task.type.${current.type}`) }}</strong>
      <span class="nginx-timeline-state">{{ n(`task.status.${current.status}`) }}</span>
      <span v-if="totalElapsed" class="nginx-timeline-time">{{ totalElapsed }}</span>
    </header>
    <p v-else-if="poller.error.value" class="nginx-inline-note is-error" role="alert">{{ n('task.lost') }}</p>
    <div v-else class="nginx-timeline-waiting"><span class="nginx-spinner" aria-hidden="true" />{{ n('task.starting') }}</div>

    <ol v-if="current" class="nginx-steps">
      <TransitionGroup name="nginx-step">
        <li v-for="step in current.steps" :key="step.key" class="nginx-step" :class="`is-${step.status.toLowerCase()}`">
          <span class="nginx-step-marker" aria-hidden="true">
            <span v-if="step.status === 'RUNNING'" class="nginx-spinner" />
            <i v-else :class="icon[step.status]" />
          </span>
          <div class="nginx-step-body">
            <div class="nginx-step-title">
              <span>{{ stepLabel(step) }}</span>
              <small class="nginx-step-state">{{ n(`task.stepStatus.${step.status}`) }}</small>
              <small v-if="stepElapsed(step)" class="nginx-step-time">{{ stepElapsed(step) }}</small>
            </div>
            <p v-if="step.detail" class="nginx-step-detail">{{ step.detail }}</p>
          </div>
        </li>
      </TransitionGroup>
    </ol>

    <p v-if="current?.error" class="nginx-inline-note is-error" role="alert">{{ current.error }}</p>
    <p v-if="current && poller.error.value && current.status === 'RUNNING'" class="nginx-inline-note is-warning" role="status">{{ n('task.lost') }}</p>

    <div v-if="current" class="nginx-timeline-logs">
      <button type="button" class="nginx-link-btn" :aria-expanded="logsOpen" @click="logsOpen = !logsOpen">
        <i :class="logsOpen ? 'i-mdi-chevron-down' : 'i-mdi-chevron-right'" aria-hidden="true" />{{ n(logsOpen ? 'task.hideLogs' : 'task.showLogs') }}
        <small>({{ current.logs.length }})</small>
      </button>
      <Transition name="nginx-collapse">
        <pre v-if="logsOpen" ref="logBox" class="nginx-console" tabindex="0" :aria-label="n('task.logs')">{{ current.logs.length ? current.logs.join('\n') : n('task.noLogs') }}</pre>
      </Transition>
    </div>
  </section>
</template>
