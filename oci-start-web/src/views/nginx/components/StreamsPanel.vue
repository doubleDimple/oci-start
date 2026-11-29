<script setup lang="ts">
import { reactive } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { deleteStream, nginxErrorMessage, nginxValidationFailure, probeStream, toggleStream, type StreamProbeResult, type StreamRule } from '@/api/nginx'
import GhostBtn from '@/components/GhostBtn.vue'
import MobileRecordCard from '@/components/MobileRecordCard.vue'
import MobileRecordList from '@/components/MobileRecordList.vue'
import { mobileTone, useNginx, useNginxText } from '../useNginx'

defineProps<{ items: StreamRule[]; loading: boolean; loaded: boolean; filtered: boolean; compact: boolean; supported: boolean }>()
const { n, siteTone, enumLabel } = useNginxText()
const store = useNginx()
const busy = reactive<Record<number, 'toggle' | 'probe' | 'delete' | undefined>>({})
const probes = reactive<Record<number, StreamProbeResult[]>>({})

function servers(rule: StreamRule) {
  const first = rule.servers[0]?.address ?? '—'
  return rule.servers.length > 1 ? `${first} +${rule.servers.length - 1}` : first
}
function failureText(cause: unknown) {
  const failure = nginxValidationFailure(cause)
  return failure ? `${n('validation.title')}: ${failure.errorLine?.message || failure.nginxOutput.split('\n')[0]}` : nginxErrorMessage(cause, n('common.failed'))
}
function probeLabel(result: StreamProbeResult) {
  if (result.reachable == null) return n('streams.probeUdp')
  return result.reachable ? n('streams.probeOk', { ms: result.latencyMs ?? '—' }) : (result.error || n('streams.unreachable'))
}
function probeTone(result: StreamProbeResult) { return result.reachable == null ? 'neutral' : result.reachable ? 'success' : 'danger' }

async function toggle(rule: StreamRule, enabled: boolean) {
  if (busy[rule.id]) return
  busy[rule.id] = 'toggle'
  const previous = { ...rule }
  store.upsertStream({ ...rule, enabled, status: enabled ? 'PENDING' : 'DISABLED' })
  try {
    store.upsertStream(await toggleStream(rule.id, enabled, { silent: true }))
  } catch (cause) {
    store.upsertStream(previous)
    ElMessage.error(failureText(cause))
  } finally { busy[rule.id] = undefined }
}
async function probe(rule: StreamRule) {
  busy[rule.id] = 'probe'
  try {
    probes[rule.id] = await probeStream(rule.id, { silent: true })
  } catch (cause) {
    ElMessage.error(nginxErrorMessage(cause, n('common.failed')))
  } finally { busy[rule.id] = undefined }
}
async function remove(rule: StreamRule) {
  try {
    await ElMessageBox.confirm(n('streams.deleteConfirm', { name: rule.name, port: rule.listenPort }), n('streams.deleteTitle'), {
      type: 'warning', confirmButtonText: n('common.delete'), cancelButtonText: n('common.cancel'), confirmButtonClass: 'el-button--danger',
    })
  } catch { return }
  busy[rule.id] = 'delete'
  try {
    await deleteStream(rule.id, { silent: true })
    store.removeStream(rule.id)
    delete probes[rule.id]
    ElMessage.success(n('streams.deleted', { name: rule.name }))
  } catch (cause) {
    ElMessage.error(failureText(cause))
  } finally { busy[rule.id] = undefined }
}
</script>

<template>
  <div class="nginx-panel">
    <div v-if="loaded && !items.length" class="nginx-empty" role="status">
      <div class="nginx-empty-art" aria-hidden="true"><i class="i-mdi-lan-connect" /></div>
      <p>{{ n(filtered ? 'streams.noMatches' : 'streams.empty') }}</p>
      <small v-if="!filtered">{{ n('streams.emptyHint') }}</small>
      <div v-if="!filtered && supported" class="nginx-empty-actions">
        <GhostBtn @click="store.openStream(null)"><i class="i-mdi-plus" aria-hidden="true" />{{ n('toolbar.newStream') }}</GhostBtn>
      </div>
    </div>

    <MobileRecordList v-else-if="compact" drilldown list-id="nginx-streams" :record-keys="items.map(rule => rule.id)" :loading="loading">
      <MobileRecordCard v-for="rule in items" :key="rule.id" :record-key="rule.id" :summary-title="`${rule.name} · ${rule.listenPort}`"
        :summary-meta="`${enumLabel('protocol', rule.protocol)} → ${servers(rule)}`" :summary-status="n(`siteStatus.${rule.status}`)" :summary-tone="mobileTone(siteTone(rule.status))">
        <template #identity><h3 class="mobile-record-title">{{ rule.name }}</h3></template>
        <template #actions><el-switch :model-value="rule.enabled" :loading="busy[rule.id] === 'toggle'" :aria-label="n('sites.enabled')" @update:model-value="value => toggle(rule, !!value)" /></template>
        <dl class="mobile-record-fields">
          <div><dt>{{ n('streams.protocol') }}</dt><dd><span class="nginx-proto">{{ enumLabel('protocol', rule.protocol) }}</span></dd></div>
          <div><dt>{{ n('streams.port') }}</dt><dd class="nginx-mono">{{ rule.listenPort }}</dd></div>
          <div class="mobile-record-wide"><dt>{{ n('streams.servers') }}</dt><dd class="nginx-mono">{{ rule.servers.map(server => server.address).join(', ') || '—' }}</dd></div>
          <div><dt>{{ n('streams.method') }}</dt><dd>{{ enumLabel('method', rule.method) }}</dd></div>
          <div><dt>{{ n('sites.status') }}</dt><dd><span class="nginx-status" :class="`is-${siteTone(rule.status)}`">{{ n(`siteStatus.${rule.status}`) }}</span></dd></div>
          <div v-if="probes[rule.id]" class="mobile-record-wide"><dt>{{ n('sites.probe') }}</dt><dd>
            <span v-for="result in probes[rule.id]" :key="result.address" class="nginx-probe-item"><span class="nginx-mono">{{ result.address }}</span><span class="nginx-badge" :class="`is-${probeTone(result)}`">{{ probeLabel(result) }}</span></span>
          </dd></div>
          <div v-if="rule.remark" class="mobile-record-wide"><dt>{{ n('siteForm.remark') }}</dt><dd>{{ rule.remark }}</dd></div>
        </dl>
        <template #footer>
          <div class="nginx-row-actions is-wrap">
            <GhostBtn @click="store.openStream(rule)"><i class="i-mdi-pencil-outline" aria-hidden="true" />{{ n('common.edit') }}</GhostBtn>
            <GhostBtn :loading="busy[rule.id] === 'probe'" @click="probe(rule)"><i class="i-mdi-pulse" aria-hidden="true" />{{ n('sites.probe') }}</GhostBtn>
            <GhostBtn danger :loading="busy[rule.id] === 'delete'" @click="remove(rule)"><i class="i-mdi-trash-can-outline" aria-hidden="true" />{{ n('common.delete') }}</GhostBtn>
          </div>
        </template>
      </MobileRecordCard>
    </MobileRecordList>

    <div v-else class="nginx-table-wrap">
      <table class="nginx-table is-streams" :aria-label="n('tabs.streams')">
        <thead><tr>
          <th scope="col">{{ n('streams.name') }}</th><th scope="col">{{ n('streams.protocol') }}</th><th scope="col">{{ n('streams.port') }}</th>
          <th scope="col">{{ n('streams.servers') }}</th><th scope="col">{{ n('streams.method') }}</th><th scope="col">{{ n('sites.status') }}</th>
          <th scope="col">{{ n('sites.enabled') }}</th><th scope="col">{{ n('common.actions') }}</th>
        </tr></thead>
        <tbody v-if="!loaded && loading">
          <tr v-for="row in 3" :key="row" class="is-skeleton" aria-hidden="true"><td v-for="cell in 8" :key="cell"><span class="nginx-skeleton" /></td></tr>
        </tbody>
        <tbody v-else>
          <template v-for="rule in items" :key="rule.id">
            <tr data-motion-row :class="{ 'is-disabled': !rule.enabled }">
              <td><span class="nginx-truncate" :title="rule.name">{{ rule.name }}</span><small v-if="rule.remark" class="nginx-sub nginx-truncate">{{ rule.remark }}</small></td>
              <td><span class="nginx-proto">{{ enumLabel('protocol', rule.protocol) }}</span></td>
              <td class="nginx-mono">{{ rule.listenPort }}</td>
              <td><span class="nginx-truncate nginx-mono" :title="rule.servers.map(server => server.address).join('\n')">{{ servers(rule) }}</span></td>
              <td>{{ enumLabel('method', rule.method) }}</td>
              <td><span class="nginx-status" :class="`is-${siteTone(rule.status)}`">{{ n(`siteStatus.${rule.status}`) }}</span></td>
              <td><el-switch :model-value="rule.enabled" :loading="busy[rule.id] === 'toggle'" :aria-label="`${n('sites.enabled')} ${rule.name}`" @update:model-value="value => toggle(rule, !!value)" /></td>
              <td>
                <div class="nginx-row-actions">
                  <button type="button" class="nginx-text-btn" @click="store.openStream(rule)">{{ n('common.edit') }}</button>
                  <button type="button" class="nginx-text-btn" :disabled="!!busy[rule.id]" @click="probe(rule)"><span v-if="busy[rule.id] === 'probe'" class="nginx-spinner" aria-hidden="true" />{{ n('sites.probe') }}</button>
                  <button type="button" class="nginx-text-btn is-danger" :disabled="!!busy[rule.id]" @click="remove(rule)">{{ n('common.delete') }}</button>
                </div>
              </td>
            </tr>
            <tr v-if="probes[rule.id]" class="nginx-probe-row">
              <td colspan="8">
                <div class="nginx-probe-list">
                  <span v-for="result in probes[rule.id]" :key="result.address" class="nginx-probe-item"><span class="nginx-mono">{{ result.address }}</span><span class="nginx-badge" :class="`is-${probeTone(result)}`">{{ probeLabel(result) }}</span></span>
                  <button type="button" class="nginx-icon-btn" :title="n('common.dismiss')" :aria-label="n('common.dismiss')" @click="delete probes[rule.id]"><i class="i-mdi-close" aria-hidden="true" /></button>
                </div>
              </td>
            </tr>
          </template>
        </tbody>
      </table>
    </div>
  </div>
</template>
