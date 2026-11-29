<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import {
  fetchAcmeSettings, fetchCertificate, isValidDomain, issueCertificate, nginxErrorMessage, uploadCertificate,
  type KeyType, type Task,
} from '@/api/nginx'
import GhostBtn from '@/components/GhostBtn.vue'
import PrimaryBtn from '@/components/PrimaryBtn.vue'
import TagInput from './TagInput.vue'
import TaskTimeline from './TaskTimeline.vue'
import { useNginx, useNginxText, type CertificateDialogRequest } from '../useNginx'

type Mode = 'LETS_ENCRYPT' | 'CF_ORIGIN' | 'UPLOAD'
const props = defineProps<{ request: CertificateDialogRequest }>()
const emit = defineEmits<{ closed: [] }>()
const { n } = useNginxText()
const store = useNginx()
const visible = ref(true)
const mode = ref<Mode>(props.request.provider ?? 'LETS_ENCRYPT')
const domains = ref<string[]>(props.request.domains.filter(isValidDomain))
const keyType = ref<KeyType>('EC256')
const email = ref('')
const autoRenew = ref(true)
const certPem = ref('')
const keyPem = ref('')
const busy = ref(false)
const error = ref('')
const attempted = ref(false)
const taskId = ref<string | null>(null)
const certId = ref<number | null>(null)
const finished = ref<Task | null>(null)

const modes: Mode[] = ['LETS_ENCRYPT', 'CF_ORIGIN', 'UPLOAD']
const validation = computed(() => {
  if (mode.value === 'UPLOAD') {
    if (!/-----BEGIN CERTIFICATE-----/.test(certPem.value)) return n('certForm.invalidCert')
    if (!/-----BEGIN [A-Z ]*PRIVATE KEY-----/.test(keyPem.value)) return n('certForm.invalidKey')
    return ''
  }
  if (!domains.value.length) return n('certForm.domainsRequired')
  if (mode.value === 'LETS_ENCRYPT' && email.value.trim() && !/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email.value.trim())) return n('certForm.invalidEmail')
  return ''
})

/** "*.zone" for the first domain, using the Cloudflare zone list when available. */
const wildcard = computed(() => {
  const first = domains.value.find(domain => !domain.startsWith('*.'))
  if (!first) return ''
  const zone = store.provisionContext.value?.zones.map(entry => entry.name).filter(name => first === name || first.endsWith(`.${name}`))
    .sort((a, b) => b.length - a.length)[0]
  const base = zone ?? (first.split('.').length > 2 ? first.split('.').slice(1).join('.') : first)
  const value = `*.${base}`
  return domains.value.includes(value) ? '' : value
})
function addWildcard() {
  if (!wildcard.value) return
  const base = wildcard.value.slice(2)
  domains.value = [...new Set([...domains.value, ...(domains.value.includes(base) ? [] : [base]), wildcard.value])]
}

async function readFile(event: Event, target: 'cert' | 'key') {
  const file = (event.target as HTMLInputElement).files?.[0]
  if (!file) return
  if (file.size > 256 * 1024) { ElMessage.warning(n('certForm.fileTooLarge')); return }
  const content = await file.text()
  if (target === 'cert') certPem.value = content
  else keyPem.value = content
  ;(event.target as HTMLInputElement).value = ''
}

async function submit() {
  if (busy.value) return
  attempted.value = true
  if (validation.value) return
  busy.value = true
  error.value = ''
  try {
    if (mode.value === 'UPLOAD') {
      const cert = await uploadCertificate(certPem.value.trim(), keyPem.value.trim(), { silent: true })
      store.upsertCertificate(cert)
      ElMessage.success(n('certForm.uploaded', { domain: cert.domain }))
      visible.value = false
      return
    }
    const result = await issueCertificate({
      domains: domains.value, provider: mode.value, keyType: keyType.value, autoRenew: mode.value === 'LETS_ENCRYPT' && autoRenew.value,
      email: mode.value === 'LETS_ENCRYPT' && email.value.trim() ? email.value.trim() : undefined,
    }, { silent: true })
    store.upsertCertificate({ ...result.certificate, status: 'PENDING', taskId: result.taskId })
    certId.value = result.certificate.id
    taskId.value = result.taskId
  } catch (cause) {
    error.value = nginxErrorMessage(cause, n('common.failed'))
  } finally { busy.value = false }
}
async function taskFinished(task: Task) {
  finished.value = task
  if (certId.value == null) return
  try { store.upsertCertificate(await fetchCertificate(certId.value, { silent: true })) } catch { void store.reloadCertificates() }
}

onMounted(async () => {
  void store.loadProvisionContext().catch(() => undefined)
  try {
    const settings = await fetchAcmeSettings()
    if (!email.value) email.value = settings.email ?? store.provisionContext.value?.defaultEmail ?? ''
  } catch { email.value = store.provisionContext.value?.defaultEmail ?? '' }
})
</script>

<template>
  <el-dialog v-model="visible" class="nginx-dialog" width="600px" align-center append-to-body :close-on-click-modal="false"
    :close-on-press-escape="!busy" :show-close="!busy" :title="n('certForm.title')" @closed="emit('closed')">
    <Transition name="nginx-fade" mode="out-in">
      <div v-if="taskId" key="task" class="nginx-dialog-task">
        <TaskTimeline :task-id="taskId" @finished="taskFinished" />
        <p v-if="!finished" class="nginx-hint">{{ n('certForm.backgroundHint') }}</p>
      </div>
      <form v-else key="form" class="nginx-form" novalidate @submit.prevent="submit">
        <el-segmented v-model="mode" class="nginx-segmented-wrap" :options="modes.map(value => ({ value, label: n(`certForm.mode.${value}`) }))" :aria-label="n('certForm.modeLabel')" />

        <template v-if="mode !== 'UPLOAD'">
          <div class="nginx-field">
            <span class="nginx-field-label-row">{{ n('certForm.domains') }}
              <button v-if="mode === 'LETS_ENCRYPT' && wildcard" type="button" class="nginx-link-btn" @click="addWildcard"><i class="i-mdi-asterisk" aria-hidden="true" />{{ n('certForm.addWildcard', { value: wildcard }) }}</button>
            </span>
            <TagInput v-model="domains" lowercase :validate="isValidDomain" :invalid-text="n('validation.domainIgnored')" :placeholder="n('certForm.domainsPlaceholder')" :aria-label="n('certForm.domains')" />
          </div>
          <div class="nginx-field">
            <span>{{ n('certForm.keyType') }}</span>
            <el-radio-group v-model="keyType">
              <el-radio-button value="EC256">{{ n('certForm.ec256') }}</el-radio-button>
              <el-radio-button value="RSA2048">RSA 2048</el-radio-button>
            </el-radio-group>
          </div>
          <template v-if="mode === 'LETS_ENCRYPT'">
            <label class="nginx-field">
              <span>{{ n('certForm.email') }}</span>
              <el-input v-model.trim="email" type="email" :placeholder="n('certForm.emailPlaceholder')" autocomplete="email" />
            </label>
            <label class="nginx-switch-field"><el-switch v-model="autoRenew" /><span>{{ n('certs.autoRenew') }}</span></label>
            <p class="nginx-hint"><i class="i-mdi-information-outline" aria-hidden="true" /> {{ n('certForm.leHint') }}</p>
          </template>
          <p v-else class="nginx-hint"><i class="i-mdi-information-outline" aria-hidden="true" /> {{ n('certForm.originHint') }}</p>
        </template>

        <template v-else>
          <div class="nginx-field">
            <span class="nginx-field-label-row">{{ n('certForm.certPem') }}
              <label class="nginx-link-btn"><i class="i-mdi-file-upload-outline" aria-hidden="true" />{{ n('certForm.chooseFile') }}<input type="file" accept=".pem,.crt,.cer" hidden @change="readFile($event, 'cert')"></label>
            </span>
            <el-input v-model="certPem" type="textarea" :autosize="{ minRows: 4, maxRows: 10 }" class="nginx-mono-input" placeholder="-----BEGIN CERTIFICATE-----" spellcheck="false" />
          </div>
          <div class="nginx-field">
            <span class="nginx-field-label-row">{{ n('certForm.keyPem') }}
              <label class="nginx-link-btn"><i class="i-mdi-file-key-outline" aria-hidden="true" />{{ n('certForm.chooseFile') }}<input type="file" accept=".pem,.key" hidden @change="readFile($event, 'key')"></label>
            </span>
            <el-input v-model="keyPem" type="textarea" :autosize="{ minRows: 4, maxRows: 10 }" class="nginx-mono-input" placeholder="-----BEGIN PRIVATE KEY-----" spellcheck="false" />
          </div>
          <p class="nginx-hint">{{ n('certForm.uploadHint') }}</p>
        </template>
        <p v-if="attempted && validation" class="nginx-field-error" role="alert">{{ validation }}</p>
        <p v-if="error" class="nginx-inline-note is-error" role="alert"><span class="nginx-pre">{{ error }}</span></p>
        <button type="submit" hidden />
      </form>
    </Transition>
    <template #footer>
      <template v-if="taskId">
        <GhostBtn v-if="!finished" @click="visible = false"><i class="i-mdi-arrow-collapse-down" aria-hidden="true" />{{ n('certForm.background') }}</GhostBtn>
        <PrimaryBtn v-else @click="visible = false">{{ n('common.done') }}</PrimaryBtn>
      </template>
      <template v-else>
        <GhostBtn :disabled="busy" @click="visible = false">{{ n('common.cancel') }}</GhostBtn>
        <PrimaryBtn :loading="busy" @click="submit">{{ n(mode === 'UPLOAD' ? 'certForm.upload' : 'certForm.issue') }}</PrimaryBtn>
      </template>
    </template>
  </el-dialog>
</template>
