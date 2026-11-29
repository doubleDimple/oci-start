<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  deleteCertificate, downloadCertificate, fetchCertificate, fetchTask, isAbort, nginxErrorMessage, renewCertificate,
  setCertificateAutoRenew, type Certificate, type Task,
} from '@/api/nginx'
import { exportErrorMessage } from '@/api/exportVerification'
import { requestExportVerification } from '@/composables/useExportVerification'
import GhostBtn from '@/components/GhostBtn.vue'
import MobileRecordCard from '@/components/MobileRecordCard.vue'
import MobileRecordList from '@/components/MobileRecordList.vue'
import TaskTimeline from './TaskTimeline.vue'
import { mobileTone, parseTime, useNginx, useNginxText } from '../useNginx'

const props = defineProps<{ items: Certificate[]; loading: boolean; loaded: boolean; filtered: boolean; compact: boolean }>()
const { n, has, text, certTone, daysTone, daysLabel, enumLabel } = useNginxText()
const store = useNginx()
const busy = reactive<Record<number, 'renew' | 'download' | 'delete' | 'auto' | undefined>>({})
const progress = reactive<Record<number, string>>({})
const taskView = ref<Certificate | null>(null)
const controller = new AbortController()

function lifetime(cert: Certificate) {
  if (cert.daysLeft == null) return 0
  const issued = parseTime(cert.issueDate)
  const expires = parseTime(cert.expireDate)
  const total = issued != null && expires != null ? Math.max(1, (expires - issued) / 86400000) : 90
  return Math.max(0, Math.min(100, cert.daysLeft / total * 100))
}
function splitWildcard(domain: string) { return domain.startsWith('*.') ? { wild: '*.', rest: domain.slice(2) } : { wild: '', rest: domain } }
function statusLabel(cert: Certificate) { return enumLabel('certStatus', cert.status) }
function expireDay(cert: Certificate) { return cert.expireDate ? cert.expireDate.slice(0, 10) : '—' }

// ---- Pending rows: poll their tasks and patch in place ---------------------------------
const pending = computed(() => props.items.filter(cert => cert.status === 'PENDING' && cert.taskId))
let pollTimer: ReturnType<typeof setTimeout> | undefined
async function pollPending() {
  pollTimer = undefined
  if (controller.signal.aborted) return
  if (document.visibilityState === 'visible') {
    await Promise.all(pending.value.map(async cert => {
      try {
        const task = await fetchTask(cert.taskId!, { signal: controller.signal })
        if (task.status === 'RUNNING') {
          const step = task.steps.find(entry => entry.status === 'RUNNING')
          progress[cert.id] = step ? [stepName(task, step.key, step.label), step.detail].filter(Boolean).join(' · ') : ''
        } else await refreshOne(cert.id)
      } catch (cause) {
        if (isAbort(cause)) return
        // Expired/unknown task: reread the certificate so the row settles.
        if (/不存在|过期|not found|expired/i.test(nginxErrorMessage(cause, ''))) await refreshOne(cert.id)
      }
    }))
  }
  schedulePoll()
}
function schedulePoll() {
  if (!pollTimer && pending.value.length && !controller.signal.aborted) pollTimer = setTimeout(pollPending, 1500)
}
watch(() => pending.value.map(cert => cert.id).join(','), schedulePoll, { immediate: true })
onBeforeUnmount(() => { controller.abort(); if (pollTimer) clearTimeout(pollTimer) })

function stepName(task: Task, key: string, fallback: string) {
  const path = `task.steps.${task.type}.${key}`
  return has(path) ? n(path) : fallback
}
async function refreshOne(id: number) {
  const before = store.certificates.value.find(cert => cert.id === id)
  if (before && before.status !== 'PENDING') return // already settled by another poll
  try {
    const cert = await fetchCertificate(id, { signal: controller.signal })
    delete progress[id]
    store.upsertCertificate(cert)
    if (cert.status === 'ERROR') ElMessage.error(n('certs.issueFailed', { domain: cert.domain }))
    else if (cert.status !== 'PENDING') ElMessage.success(n('certs.issued', { domain: cert.domain }))
  } catch { /* the next list refresh settles it */ }
}

// ---- Row actions -------------------------------------------------------------------------
async function renew(cert: Certificate) {
  busy[cert.id] = 'renew'
  try {
    const { taskId } = await renewCertificate(cert.id, { silent: true })
    store.upsertCertificate({ ...cert, status: 'PENDING', taskId, lastError: null })
    ElMessage.success(n('certs.renewStarted', { domain: cert.domain }))
  } catch (cause) {
    ElMessage.error(nginxErrorMessage(cause, n('common.failed')))
  } finally { busy[cert.id] = undefined }
}
async function toggleAuto(cert: Certificate, enabled: boolean) {
  busy[cert.id] = 'auto'
  store.upsertCertificate({ ...cert, autoRenew: enabled })
  try {
    await setCertificateAutoRenew(cert.id, enabled, { silent: true })
  } catch (cause) {
    store.upsertCertificate({ ...cert })
    ElMessage.error(nginxErrorMessage(cause, n('common.failed')))
  } finally { busy[cert.id] = undefined }
}
async function download(cert: Certificate) {
  busy[cert.id] = 'download'
  try {
    const code = await requestExportVerification(controller.signal)
    if (!code) return
    const file = await downloadCertificate(cert.id, code, controller.signal)
    if (!(file instanceof Blob) || !file.size) throw new Error(n('certs.downloadFailed'))
    const link = document.createElement('a')
    link.href = URL.createObjectURL(file)
    link.download = `${cert.domain.replace(/^\*\./, 'wildcard.')}-certificate.zip`
    document.body.append(link)
    link.click()
    link.remove()
    setTimeout(() => URL.revokeObjectURL(link.href), 1000)
  } catch (cause) {
    if (isAbort(cause)) return
    ElMessage.error((await exportErrorMessage(cause)) || nginxErrorMessage(cause, n('certs.downloadFailed')))
  } finally { busy[cert.id] = undefined }
}
function showError(cert: Certificate) {
  void ElMessageBox.alert(cert.lastError || '—', n('certs.errorTitle', { domain: cert.domain }), {
    confirmButtonText: n('common.close'), customClass: 'nginx-message-pre',
  }).catch(() => undefined)
}
async function remove(cert: Certificate) {
  try {
    await ElMessageBox.confirm(n('certs.deleteConfirm', { domain: cert.domain }), n('certs.deleteTitle'), {
      type: 'warning', confirmButtonText: n('common.delete'), cancelButtonText: n('common.cancel'), confirmButtonClass: 'el-button--danger',
    })
  } catch { return }
  busy[cert.id] = 'delete'
  try {
    await deleteCertificate(cert.id, { silent: true })
    store.removeCertificate(cert.id)
    ElMessage.success(n('certs.deleted', { domain: cert.domain }))
  } catch (cause) {
    ElMessage.error(nginxErrorMessage(cause, n('common.failed')))
  } finally { busy[cert.id] = undefined }
}
function openTask(cert: Certificate) {
  if (cert.status === 'PENDING' && cert.taskId) { taskView.value = cert; store.extraOverlays.value += 1 }
}
function closeTask() { if (taskView.value) { taskView.value = null; store.extraOverlays.value -= 1 } }
function taskFinished() {
  if (taskView.value) void refreshOne(taskView.value.id)
}
</script>

<template>
  <div class="nginx-panel">
    <div v-if="loaded && !items.length" class="nginx-empty" role="status">
      <div class="nginx-empty-art" aria-hidden="true"><i class="i-mdi-certificate-outline" /></div>
      <p>{{ n(filtered ? 'certs.noMatches' : 'certs.empty') }}</p>
      <small v-if="!filtered">{{ n('certs.emptyHint') }}</small>
      <div v-if="!filtered" class="nginx-empty-actions">
        <GhostBtn @click="store.openCertificate({ domains: [], provider: 'LETS_ENCRYPT' })"><i class="i-mdi-shield-check-outline" aria-hidden="true" />{{ n('toolbar.issueCert') }}</GhostBtn>
        <GhostBtn @click="store.openCertificate({ domains: [], provider: 'UPLOAD' })"><i class="i-mdi-upload-outline" aria-hidden="true" />{{ n('certType.UPLOADED') }}</GhostBtn>
      </div>
    </div>

    <MobileRecordList v-else-if="compact" drilldown list-id="nginx-certs" :record-keys="items.map(cert => cert.id)" :loading="loading">
      <MobileRecordCard v-for="cert in items" :key="cert.id" :record-key="cert.id" :summary-title="cert.domain"
        :summary-meta="`${enumLabel('certType', cert.type)} · ${daysLabel(cert.daysLeft)}`" :summary-status="statusLabel(cert)" :summary-tone="mobileTone(certTone(cert.status))">
        <template #identity><h3 class="mobile-record-title">{{ cert.domain }}</h3></template>
        <dl class="mobile-record-fields">
          <div class="mobile-record-wide"><dt>{{ n('certs.domains') }}</dt><dd>{{ cert.domains.join(', ') }}</dd></div>
          <div><dt>{{ n('certs.type') }}</dt><dd>{{ enumLabel('certType', cert.type) }}</dd></div>
          <div><dt>{{ n('certs.status') }}</dt><dd><span class="nginx-status" :class="`is-${certTone(cert.status)}`">{{ statusLabel(cert) }}</span></dd></div>
          <div v-if="progress[cert.id]" class="mobile-record-wide"><dt>{{ n('certs.progress') }}</dt><dd>{{ progress[cert.id] }}</dd></div>
          <div><dt>{{ n('certs.expires') }}</dt><dd>{{ expireDay(cert) }} · {{ daysLabel(cert.daysLeft) }}</dd></div>
          <div v-if="cert.type === 'LETS_ENCRYPT'"><dt>{{ n('certs.autoRenew') }}</dt><dd><el-switch :model-value="cert.autoRenew" :loading="busy[cert.id] === 'auto'" :aria-label="n('certs.autoRenew')" @update:model-value="value => toggleAuto(cert, !!value)" /></dd></div>
          <div class="mobile-record-wide"><dt>{{ n('certs.usedBy') }}</dt><dd>{{ cert.usedBy.length ? cert.usedBy.map(site => site.domain).join(', ') : '—' }}</dd></div>
          <div v-if="cert.issuer" class="mobile-record-wide"><dt>{{ n('certs.issuer') }}</dt><dd>{{ cert.issuer }}</dd></div>
          <div v-if="cert.lastError" class="mobile-record-wide"><dt>{{ n('certs.lastError') }}</dt><dd class="nginx-pre">{{ cert.lastError }}</dd></div>
        </dl>
        <template #footer>
          <div class="nginx-row-actions is-wrap">
            <GhostBtn v-if="cert.status === 'PENDING' && cert.taskId" @click="openTask(cert)"><i class="i-mdi-timeline-clock-outline" aria-hidden="true" />{{ n('certs.viewTask') }}</GhostBtn>
            <GhostBtn v-if="cert.type === 'LETS_ENCRYPT'" :disabled="cert.status === 'PENDING'" :loading="busy[cert.id] === 'renew'" @click="renew(cert)"><i class="i-mdi-autorenew" aria-hidden="true" />{{ n('certs.renew') }}</GhostBtn>
            <GhostBtn :disabled="cert.status === 'PENDING'" :loading="busy[cert.id] === 'download'" @click="download(cert)"><i class="i-mdi-download" aria-hidden="true" />{{ n('certs.download') }}</GhostBtn>
            <GhostBtn danger :disabled="cert.usedBy.length > 0" :loading="busy[cert.id] === 'delete'" @click="remove(cert)"><i class="i-mdi-trash-can-outline" aria-hidden="true" />{{ n('common.delete') }}</GhostBtn>
          </div>
        </template>
      </MobileRecordCard>
    </MobileRecordList>

    <div v-else class="nginx-table-wrap">
      <table class="nginx-table is-certs" :aria-label="n('tabs.certs')">
        <thead><tr>
          <th scope="col">{{ n('certs.domains') }}</th><th scope="col">{{ n('certs.type') }}</th><th scope="col">{{ n('certs.status') }}</th>
          <th scope="col">{{ n('certs.expires') }}</th><th scope="col">{{ n('certs.autoRenew') }}</th><th scope="col">{{ n('certs.usedBy') }}</th><th scope="col">{{ n('common.actions') }}</th>
        </tr></thead>
        <tbody v-if="!loaded && loading">
          <tr v-for="row in 4" :key="row" class="is-skeleton" aria-hidden="true"><td v-for="cell in 7" :key="cell"><span class="nginx-skeleton" /></td></tr>
        </tbody>
        <TransitionGroup v-else tag="tbody" name="nginx-row">
          <tr v-for="cert in items" :key="cert.id" data-motion-row>
            <td>
              <div class="nginx-domain">
                <span class="nginx-truncate" :title="cert.domains.join('\n')"><span v-if="splitWildcard(cert.domain).wild" class="nginx-wild">*.</span>{{ splitWildcard(cert.domain).rest }}</span>
                <span v-if="cert.domains.length > 1" class="nginx-count" :title="cert.domains.slice(1).join('\n')">+{{ cert.domains.length - 1 }}</span>
              </div>
              <small v-if="cert.issuer" class="nginx-sub nginx-truncate" :title="cert.issuer">{{ cert.issuer }}</small>
            </td>
            <td>{{ enumLabel('certType', cert.type) }}<small v-if="cert.keyType" class="nginx-sub">{{ cert.keyType === 'EC256' ? 'ECDSA P-256' : 'RSA 2048' }}</small></td>
            <td>
              <button v-if="cert.status === 'PENDING' && cert.taskId" type="button" class="nginx-status is-info is-button" :title="n('certs.viewTask')" @click="openTask(cert)">
                <span class="nginx-spinner" aria-hidden="true" />{{ statusLabel(cert) }}
              </button>
              <span v-else class="nginx-status" :class="`is-${certTone(cert.status)}`">{{ statusLabel(cert) }}</span>
              <small v-if="progress[cert.id]" class="nginx-sub nginx-truncate" :title="progress[cert.id]">{{ progress[cert.id] }}</small>
            </td>
            <td>
              <div class="nginx-expiry">
                <span>{{ expireDay(cert) }}</span>
                <span class="nginx-meter" :class="`is-${daysTone(cert.daysLeft)}`" role="img" :aria-label="daysLabel(cert.daysLeft)"><span :style="{ width: `${lifetime(cert)}%` }" /></span>
                <small>{{ daysLabel(cert.daysLeft) }}</small>
              </div>
            </td>
            <td>
              <el-switch v-if="cert.type === 'LETS_ENCRYPT'" :model-value="cert.autoRenew" :loading="busy[cert.id] === 'auto'" :aria-label="`${n('certs.autoRenew')} ${cert.domain}`" @update:model-value="value => toggleAuto(cert, !!value)" />
              <span v-else class="nginx-muted">—</span>
            </td>
            <td>
              <div class="nginx-chips is-tight">
                <span v-for="site in cert.usedBy.slice(0, 2)" :key="site.id" class="nginx-chip is-static">{{ site.domain }}</span>
                <span v-if="cert.usedBy.length > 2" class="nginx-count" :title="cert.usedBy.slice(2).map(site => site.domain).join('\n')">+{{ cert.usedBy.length - 2 }}</span>
                <span v-if="!cert.usedBy.length" class="nginx-muted">—</span>
              </div>
            </td>
            <td>
              <div class="nginx-row-actions">
                <button v-if="cert.lastError" type="button" class="nginx-text-btn is-danger" @click="showError(cert)">{{ n('certs.viewError') }}</button>
                <button v-if="cert.type === 'LETS_ENCRYPT'" type="button" class="nginx-text-btn" :disabled="cert.status === 'PENDING' || !!busy[cert.id]" @click="renew(cert)"><span v-if="busy[cert.id] === 'renew'" class="nginx-spinner" aria-hidden="true" />{{ n('certs.renew') }}</button>
                <button type="button" class="nginx-text-btn" :disabled="cert.status === 'PENDING' || !!busy[cert.id]" @click="download(cert)"><span v-if="busy[cert.id] === 'download'" class="nginx-spinner" aria-hidden="true" />{{ n('certs.download') }}</button>
                <el-tooltip :disabled="!cert.usedBy.length" :content="n('certs.inUse', { sites: cert.usedBy.map(site => site.domain).join(', ') })" placement="top">
                  <span><button type="button" class="nginx-text-btn is-danger" :disabled="cert.usedBy.length > 0 || !!busy[cert.id]" @click="remove(cert)">{{ n('common.delete') }}</button></span>
                </el-tooltip>
              </div>
            </td>
          </tr>
        </TransitionGroup>
      </table>
    </div>

    <el-dialog :model-value="!!taskView" class="nginx-dialog" width="560px" align-center :title="taskView ? n('certs.taskTitle', { domain: taskView.domain }) : ''" append-to-body @close="closeTask">
      <TaskTimeline v-if="taskView?.taskId" :task-id="taskView.taskId" @finished="taskFinished" />
      <p v-if="taskView" class="nginx-hint">{{ text(n('certs.taskHint')) }}</p>
    </el-dialog>
  </div>
</template>
