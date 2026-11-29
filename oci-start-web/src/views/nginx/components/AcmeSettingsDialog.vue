<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { fetchAcmeSettings, nginxErrorMessage, saveAcmeSettings } from '@/api/nginx'
import GhostBtn from '@/components/GhostBtn.vue'
import PrimaryBtn from '@/components/PrimaryBtn.vue'
import { useNginxText } from '../useNginx'

const emit = defineEmits<{ closed: [] }>()
const { n } = useNginxText()
const visible = ref(true)
const loading = ref(true)
const saving = ref(false)
const email = ref('')
const staging = ref(false)
const error = ref('')

onMounted(async () => {
  try {
    const settings = await fetchAcmeSettings()
    email.value = settings.email ?? ''
    staging.value = settings.staging
  } catch (cause) {
    error.value = nginxErrorMessage(cause, n('common.loadFailed'))
  } finally { loading.value = false }
})
async function save() {
  if (email.value.trim() && !/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email.value.trim())) { error.value = n('certForm.invalidEmail'); return }
  saving.value = true
  error.value = ''
  try {
    await saveAcmeSettings({ email: email.value.trim() || null, staging: staging.value }, { silent: true })
    ElMessage.success(n('common.saved'))
    visible.value = false
  } catch (cause) {
    error.value = nginxErrorMessage(cause, n('common.failed'))
  } finally { saving.value = false }
}
</script>

<template>
  <el-dialog v-model="visible" class="nginx-dialog" width="480px" align-center append-to-body :title="n('acme.title')" :close-on-press-escape="!saving" @closed="emit('closed')">
    <form class="nginx-form" :aria-busy="loading || undefined" novalidate @submit.prevent="save">
      <label class="nginx-field">
        <span>{{ n('certForm.email') }}</span>
        <el-input v-model.trim="email" type="email" :disabled="loading" :placeholder="n('certForm.emailPlaceholder')" autocomplete="email" />
        <small class="nginx-hint">{{ n('acme.emailHint') }}</small>
      </label>
      <label class="nginx-switch-field"><el-switch v-model="staging" :disabled="loading" /><span>{{ n('acme.staging') }}</span></label>
      <small class="nginx-hint">{{ n('acme.stagingHint') }}</small>
      <p v-if="error" class="nginx-inline-note is-error" role="alert">{{ error }}</p>
      <button type="submit" hidden />
    </form>
    <template #footer>
      <GhostBtn :disabled="saving" @click="visible = false">{{ n('common.cancel') }}</GhostBtn>
      <PrimaryBtn :loading="saving" :disabled="loading" @click="save">{{ n('common.save') }}</PrimaryBtn>
    </template>
  </el-dialog>
</template>
