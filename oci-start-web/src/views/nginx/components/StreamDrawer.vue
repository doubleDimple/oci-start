<script setup lang="ts">
import { computed, nextTick, reactive, ref, shallowRef } from 'vue'
import { ElMessage } from 'element-plus'
import {
  createStream, isValidIpOrCidr, isValidUpstreamAddress, nginxErrorMessage, nginxValidationFailure, updateStream,
  type BalanceMethod, type NginxValidationFailure, type StreamInput, type StreamProtocol, type StreamRule,
} from '@/api/nginx'
import GhostBtn from '@/components/GhostBtn.vue'
import PrimaryBtn from '@/components/PrimaryBtn.vue'
import TagInput from './TagInput.vue'
import UpstreamServersEditor from './UpstreamServersEditor.vue'
import ValidationPanel from './ValidationPanel.vue'
import { useNginx, useNginxText } from '../useNginx'

const props = defineProps<{ rule: StreamRule | null; compact: boolean }>()
const emit = defineEmits<{ closed: [] }>()
const { n } = useNginxText()
const store = useNginx()
const visible = ref(true)
const saving = ref(false)
const attempted = ref(false)
const error = ref('')
const failure = shallowRef<NginxValidationFailure | null>(null)
const body = ref<HTMLElement | null>(null)
const protocols: StreamProtocol[] = ['TCP', 'UDP', 'TCP_UDP']
const methods: BalanceMethod[] = ['ROUND_ROBIN', 'LEAST_CONN', 'IP_HASH']

const form = reactive<StreamInput>({
  name: props.rule?.name ?? '',
  protocol: props.rule?.protocol ?? 'TCP',
  listenPort: props.rule?.listenPort ?? 10000,
  servers: (props.rule?.servers ?? [{ address: '', weight: 1, maxFails: 1, failTimeout: 10, backup: false, down: false }]).map(server => ({ ...server })),
  method: props.rule?.method ?? 'ROUND_ROBIN',
  connectTimeout: props.rule?.connectTimeout ?? 10,
  proxyTimeout: props.rule?.proxyTimeout ?? 600,
  ipAllow: [...(props.rule?.ipAllow ?? [])],
  ipDeny: [...(props.rule?.ipDeny ?? [])],
  enabled: props.rule?.enabled ?? true,
  remark: props.rule?.remark ?? null,
})

const errors = computed(() => {
  const result: Record<string, string> = {}
  if (!form.name.trim()) result.name = n('validation.nameRequired')
  if (!Number.isInteger(form.listenPort) || form.listenPort < 1 || form.listenPort > 65535) result.listenPort = n('validation.port')
  const sitePorts = new Set(store.sites.value.filter(site => site.enabled).flatMap(site => [site.listenPort, site.httpsPort]))
  if (form.protocol !== 'UDP' && sitePorts.has(form.listenPort)) result.listenPort = n('validation.portUsedBySite')
  const sameProtocol = store.streams.value.filter(rule => rule.id !== props.rule?.id && rule.listenPort === form.listenPort
    && (rule.protocol === form.protocol || rule.protocol === 'TCP_UDP' || form.protocol === 'TCP_UDP'))
  if (sameProtocol.length) result.listenPort = n('validation.portUsedByStream', { name: sameProtocol[0]!.name })
  if (!form.servers.length) result.servers = n('validation.serversRequired')
  else if (form.servers.some(server => !isValidUpstreamAddress(server.address))) result.servers = n('validation.serverAddress')
  return result
})
const shown = (key: string) => attempted.value ? errors.value[key] : ''

async function save() {
  if (saving.value) return
  attempted.value = true
  if (Object.keys(errors.value).length) {
    await nextTick()
    body.value?.querySelector('.nginx-field-error')?.scrollIntoView({ block: 'center', behavior: 'smooth' })
    return
  }
  saving.value = true
  error.value = ''
  failure.value = null
  try {
    const input: StreamInput = { ...form, name: form.name.trim(), remark: form.remark?.trim() || null, servers: form.servers.map(server => ({ ...server })) }
    const saved = props.rule ? await updateStream(props.rule.id, input, { silent: true }) : await createStream(input, { silent: true })
    store.upsertStream(saved)
    ElMessage.success(n(store.status.value?.running ? 'siteForm.saved' : 'siteForm.savedOffline'))
    visible.value = false
  } catch (cause) {
    failure.value = nginxValidationFailure(cause)
    if (failure.value) { await nextTick(); body.value?.scrollTo({ top: 0, behavior: 'smooth' }) }
    else error.value = nginxErrorMessage(cause, n('common.failed'))
  } finally { saving.value = false }
}
function beforeClose(done: () => void) { if (!saving.value) done() }
function focusFirst() { body.value?.querySelector<HTMLInputElement>('#nginx-stream-name')?.focus({ preventScroll: true }) }
</script>

<template>
  <el-drawer v-model="visible" class="nginx-drawer" :size="compact ? '92%' : '640px'" :direction="compact ? 'btt' : 'rtl'"
    :close-on-press-escape="!saving" :before-close="beforeClose" @opened="focusFirst" @closed="emit('closed')">
    <template #header>
      <div class="nginx-drawer-head">
        <h2>{{ rule ? n('streamForm.editTitle') : n('streamForm.createTitle') }}</h2>
        <small v-if="rule">{{ rule.name }} · {{ rule.listenPort }}</small>
      </div>
    </template>
    <div ref="body" class="nginx-drawer-body">
      <Transition name="nginx-fade"><ValidationPanel v-if="failure" :failure="failure" @dismiss="failure = null" /></Transition>
      <form class="nginx-form" novalidate @submit.prevent="save">
        <section class="nginx-form-section">
          <h3>{{ n('siteForm.basic') }}</h3>
          <label class="nginx-field">
            <span>{{ n('streams.name') }}</span>
            <el-input id="nginx-stream-name" v-model="form.name" :placeholder="n('streamForm.namePlaceholder')" maxlength="64" />
            <small v-if="shown('name')" class="nginx-field-error">{{ shown('name') }}</small>
          </label>
          <div class="nginx-field-grid">
            <div class="nginx-field">
              <span>{{ n('streams.protocol') }}</span>
              <el-segmented v-model="form.protocol" :options="protocols.map(value => ({ value, label: n(`protocol.${value}`) }))" :aria-label="n('streams.protocol')" />
            </div>
            <label class="nginx-field">
              <span>{{ n('streams.port') }}</span>
              <el-input-number v-model="form.listenPort" :min="1" :max="65535" controls-position="right" />
              <small v-if="shown('listenPort')" class="nginx-field-error">{{ shown('listenPort') }}</small>
            </label>
          </div>
          <p class="nginx-inline-note is-warning"><i class="i-mdi-shield-alert-outline" aria-hidden="true" /><span>{{ n('streams.firewallHint', { port: form.listenPort, protocol: n(`protocol.${form.protocol}`) }) }}</span></p>
        </section>

        <section class="nginx-form-section">
          <h3>{{ n('streams.servers') }}</h3>
          <UpstreamServersEditor v-model="form.servers" :show-validation="attempted" />
          <small v-if="shown('servers')" class="nginx-field-error">{{ shown('servers') }}</small>
          <div class="nginx-field-grid is-3">
            <label class="nginx-field">
              <span>{{ n('streams.method') }}</span>
              <el-select v-model="form.method"><el-option v-for="method in methods" :key="method" :value="method" :label="n(`method.${method}`)" /></el-select>
            </label>
            <label class="nginx-field">
              <span>{{ n('streamForm.connectTimeout') }}</span>
              <el-input-number v-model="form.connectTimeout" :min="1" :max="600" controls-position="right" />
            </label>
            <label class="nginx-field">
              <span>{{ n('streamForm.proxyTimeout') }}</span>
              <el-input-number v-model="form.proxyTimeout" :min="1" :max="86400" controls-position="right" />
            </label>
          </div>
          <p class="nginx-hint"><i class="i-mdi-information-outline" aria-hidden="true" /> {{ n('siteForm.lb.healthHint') }}</p>
        </section>

        <section class="nginx-form-section">
          <h3>{{ n('access.title') }}</h3>
          <div class="nginx-field-grid">
            <div class="nginx-field">
              <span>{{ n('access.allow') }}</span>
              <TagInput v-model="form.ipAllow" :validate="isValidIpOrCidr" :invalid-text="n('validation.ipIgnored')" :placeholder="n('access.ipPlaceholder')" :aria-label="n('access.allow')" />
            </div>
            <div class="nginx-field">
              <span>{{ n('access.deny') }}</span>
              <TagInput v-model="form.ipDeny" :validate="isValidIpOrCidr" :invalid-text="n('validation.ipIgnored')" :placeholder="n('access.ipPlaceholder')" :aria-label="n('access.deny')" />
            </div>
          </div>
          <small class="nginx-hint">{{ n('access.hint') }}</small>
        </section>

        <section class="nginx-form-section">
          <label class="nginx-field">
            <span>{{ n('siteForm.remark') }}</span>
            <el-input v-model="form.remark" :placeholder="n('common.optional')" maxlength="200" />
          </label>
        </section>
        <button type="submit" hidden />
      </form>
    </div>
    <template #footer>
      <div class="nginx-drawer-foot">
        <p v-if="error" class="nginx-inline-note is-error" role="alert">{{ error }}</p>
        <GhostBtn :disabled="saving" @click="visible = false">{{ n('common.cancel') }}</GhostBtn>
        <PrimaryBtn :loading="saving" @click="save"><i class="i-mdi-check" aria-hidden="true" />{{ n('siteForm.save') }}</PrimaryBtn>
      </div>
    </template>
  </el-drawer>
</template>
