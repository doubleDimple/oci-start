<script setup lang="ts">
import { hasTenantPermission, isManagedTenant, type TenantPermission } from '@/utils/tenantPermissions'
import PageErrorNotice from '@/components/PageErrorNotice.vue'
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { tenantGet, tenantPost } from '@/api/tenant'
import PagePagination from '@/components/PagePagination.vue'
import PrimaryBtn from '@/components/PrimaryBtn.vue'
import GhostBtn from '@/components/GhostBtn.vue'
import MobileRecordCard from '@/components/MobileRecordCard.vue'
import MobileRecordList from '@/components/MobileRecordList.vue'
import { useCompactViewport } from '@/composables/useCompactViewport'
import '../tenants.scss'

type Row = Record<string, any>
type LoadKey = 'users' | 'groups' | 'notifications' | 'mfa' | 'policy' | 'apiKeys' | 'credentials' | 'iamPolicies'
type CredDrawerTab = 'apiKeys' | 'secretKeys' | 'authTokens' | 'capabilities'

interface OciCustomerSecretKeyItem {
  id: string
  displayName: string
  lifecycleState: string
  timeCreated?: string | number | null
  timeExpires?: string | number | null
}

interface OciAuthTokenItem {
  id: string
  description: string
  lifecycleState: string
  timeCreated?: string | number | null
  timeExpires?: string | number | null
}

interface OciUserCapabilities {
  canUseConsolePassword: boolean | null
  canUseApiKeys: boolean | null
  canUseAuthTokens: boolean | null
  canUseCustomerSecretKeys: boolean | null
  canUseSmtpCredentials: boolean | null
}

interface OciUserCredentialsData {
  tenantId: string
  userId: string
  userName?: string
  currentPanelUser: boolean
  canManage: boolean
  region: string
  homeRegion: string
  objectStorageNamespace: string
  s3Endpoint: string
  maxSecretKeys: number
  maxAuthTokens: number
  secretKeys: OciCustomerSecretKeyItem[]
  authTokens: OciAuthTokenItem[]
  capabilities: OciUserCapabilities
}

interface OciPolicyStatementAudit {
  statement: string
  risk: 'HIGH' | 'MEDIUM' | 'LOW'
}

interface OciPolicyAuditItem {
  id: string
  name: string
  description: string
  compartmentId: string
  compartmentName: string
  lifecycleState: string
  timeCreated?: string | number | null
  risk: 'HIGH' | 'MEDIUM' | 'LOW'
  highRiskCount: number
  statementCount: number
  statements: OciPolicyStatementAudit[]
}

interface OciPolicyAuditData {
  tenantId: string
  totalPolicies: number
  totalStatements: number
  highRiskCount: number
  mediumRiskCount: number
  policies: OciPolicyAuditItem[]
}

interface OciApiKeyItem {
  keyId?: string
  fingerprint: string
  lifecycleState?: string
  inactiveStatus?: number | null
  timeCreated?: string | number | null
  currentInUse: boolean
  deletable: boolean
}

interface OciUserApiKeyData {
  tenantId: string
  userId: string
  currentPanelUser: boolean
  currentPanelFingerprint?: string | null
  canDelete: boolean
  totalCount: number
  keys: OciApiKeyItem[]
}

interface CreatedOciApiKeyResult {
  keyId?: string
  fingerprint?: string
  lifecycleState?: string
  timeCreated?: string | number | null
  generated: boolean
  privateKeyPem?: string | null
  publicKeyPem?: string | null
  ociConfigSnippet?: string | null
  suggestedFileName?: string | null
}

const props = withDefaults(defineProps<{
  tenant: Row | null
  loadingTenant?: boolean
  tenantError?: string
}>(), {
  loadingTenant: false,
  tenantError: '',
})
const emit = defineEmits<{ changed: []; retryTenant: [] }>()

const { t, locale } = useI18n()
const compact = useCompactViewport()
const route = useRoute()

const tenantId = computed(() => String(props.tenant?.id ?? ''))
const managed = computed(() => isManagedTenant(props.tenant))
const allowed = (permission: TenantPermission) => hasTenantPermission(props.tenant, permission)
const canReadUsers = computed(() => !!props.tenant && allowed('USER_READ'))
const canManageSecurity = computed(() => !!props.tenant && allowed('DOMAIN_SECURITY_MANAGE'))
const canManageDomainUsers = computed(() => !!props.tenant && allowed('DOMAIN_USER_MANAGE'))
const tenantName = computed(() => props.tenant?.defName || props.tenant?.tenancyName || t('tenantIdentity.currentTenant'))

const isEn = computed(() => locale.value.startsWith('en'))
const tab = ref<'users' | 'policies' | 'notifications' | 'mfa'>('users')
const editor = ref('')
const keyword = ref('')
const userDrawerVisible = computed(() => canReadUsers.value && editor.value === 'user')
const policyDrawerVisible = computed(() => canReadUsers.value && editor.value === 'policy')
const apiKeysDrawerVisible = computed(() => canReadUsers.value && editor.value === 'apiKeys' && !!apiKeyUser.value)
const busy = ref(false)
const hasStateAction = computed(() => users.value.some(canChangeUserState))
const actionsColumnStyle = computed(() => {
  const width = locale.value.startsWith('en')
    ? (hasStateAction.value ? '342px' : '268px')
    : (hasStateAction.value ? '300px' : '232px')
  return { minWidth: width, width }
})

const loading = reactive<Record<LoadKey, boolean>>({
  users: false,
  groups: false,
  notifications: false,
  mfa: false,
  policy: false,
  apiKeys: false,
  credentials: false,
  iamPolicies: false,
})
const errors = reactive<Record<LoadKey, unknown>>({
  users: null,
  groups: null,
  notifications: null,
  mfa: null,
  policy: null,
  apiKeys: null,
  credentials: null,
  iamPolicies: null,
})

const users = ref<Row[]>([])
const usersLoaded = ref(false)
const page = ref(1)
const pageSize = ref(10)

const filteredUsers = computed(() => {
  const q = keyword.value.trim().toLowerCase()
  if (!q) return users.value
  return users.value.filter(row =>
    [row.domain, row.username, displayUsername(row.username), row.email]
      .some(value => String(value || '').toLowerCase().includes(q)),
  )
})

const pageUsers = computed(() =>
  filteredUsers.value.slice((page.value - 1) * pageSize.value, page.value * pageSize.value),
)
const usersListId = computed(() => `identity-users-${tenantId.value}`)
const recipientsListId = computed(() => `identity-recipients-${tenantId.value}`)
const mobileUsers = computed(() =>
  typeof route.query.mobileRecord === 'string' && route.query.mobileRecord.startsWith(`${usersListId.value}:`)
    ? filteredUsers.value
    : pageUsers.value,
)

const groups = ref<Row[]>([])
const groupsReady = ref(false)
const userForm = reactive({ username: '', email: '', groupId: '', useEmail: false })
const recipients = ref<string[]>([])
const recipientsLoaded = ref(false)
const notificationEmail = ref('')
const mfa = ref<Row | null>(null)
const policies = ref<Row[]>([])
const policyReady = ref(false)
const policyForm = reactive({ enablePasswordExpiry: false, expiryDays: 120 })
const credentials = ref<Row | null>(null)
const passwordResetNotice = ref('')
const apiKeyUser = ref<Row | null>(null)
const apiKeyData = ref<OciUserApiKeyData | null>(null)
const apiKeyCreateOpen = ref(false)
const apiKeyCreateMode = ref<'generate' | 'upload'>('generate')
const apiKeyPublicPem = ref('')
const createdApiKeyResult = ref<CreatedOciApiKeyResult | null>(null)
const credDrawerTab = ref<CredDrawerTab>('apiKeys')
const credData = ref<OciUserCredentialsData | null>(null)
const secretKeyName = ref('')
const createdSecretKey = ref<Row | null>(null)
const authTokenDesc = ref('')
const createdAuthToken = ref<Row | null>(null)
const capForm = reactive({
  canUseConsolePassword: true,
  canUseApiKeys: true,
  canUseAuthTokens: true,
  canUseCustomerSecretKeys: true,
  canUseSmtpCredentials: false,
})
const iamPolicyAudit = ref<OciPolicyAuditData | null>(null)
const policyRiskFilter = ref<'ALL' | 'HIGH'>('ALL')
const filteredAuditPolicies = computed(() => {
  const list = iamPolicyAudit.value?.policies || []
  if (policyRiskFilter.value === 'HIGH') {
    return list.filter(item => item.risk === 'HIGH' || item.risk === 'MEDIUM')
  }
  return list
})
const expandedKeyIds = reactive<Record<string, boolean>>({})
const apiKeyCopyState = reactive<Record<string, { status: '' | 'copied' | 'failed'; message: string }>>({})
const apiKeyCopyTimers = new Map<string, ReturnType<typeof setTimeout>>()
let lastCopyAnnouncement = ''

const apiKeys = computed(() => apiKeyData.value?.keys || [])
const canCreateApiKey = computed(() => Boolean(apiKeyData.value?.canDelete) && apiKeys.value.length < 3)
const apiKeyLimitReached = computed(() => Boolean(apiKeyData.value?.canDelete) && apiKeys.value.length >= 3)
const extraPanelKeyCount = computed(() => {
  if (!apiKeyData.value?.currentPanelUser) return 0
  return apiKeys.value.filter(item => !item.currentInUse && String(item.lifecycleState || '').toUpperCase() !== 'DELETED').length
})

const mfaFactors = computed(() => [
  {
    key: 'emailEnabled',
    name: t('tenantIdentity.factors.email'),
    description: t('tenantIdentity.factors.emailDescription'),
    icon: 'i-mdi-email-outline',
  },
  {
    key: 'pushEnabled',
    name: t('tenantIdentity.factors.push'),
    description: t('tenantIdentity.factors.pushDescription'),
    icon: 'i-mdi-cellphone-check',
  },
  {
    key: 'totpEnabled',
    name: t('tenantIdentity.factors.totp'),
    description: t('tenantIdentity.factors.totpDescription'),
    icon: 'i-mdi-shield-key-outline',
  },
])

let generation = 0
let confirming = false
let readController = new AbortController()
const readVersions: Partial<Record<LoadKey, number>> = {}

function errorMessage(error: any): string {
  if (error?.translationKey) return t(error.translationKey, { reason: errorMessage(error.cause) })
  return String(error?.response?.data?.message || error?.message || error?.msg || t('tenantIdentity.messages.error'))
}

async function read<T>(key: LoadKey, request: (signal: AbortSignal) => Promise<T>, apply: (data: T) => void) {
  const current = generation
  const version = (readVersions[key] || 0) + 1
  readVersions[key] = version
  loading[key] = true
  errors[key] = null
  try {
    const data = await request(readController.signal)
    if (current === generation && readVersions[key] === version) apply(data)
  } catch (error: any) {
    if (current === generation && readVersions[key] === version && error?.code !== 'ERR_CANCELED') {
      errors[key] = error
    }
  } finally {
    if (current === generation && readVersions[key] === version) loading[key] = false
  }
}

async function confirm(message: string, heading: string) {
  if (confirming || busy.value) return false
  confirming = true
  try {
    await ElMessageBox.confirm(message, heading, {
      customClass: 'tenant-identity-confirm',
      confirmButtonText: t('tenantIdentity.actions.confirm'),
      cancelButtonText: t('tenantIdentity.actions.cancel'),
      type: 'warning',
      closeOnClickModal: false,
    })
    return true
  } catch {
    return false
  } finally {
    confirming = false
  }
}

async function mutate(
  request: () => Promise<any>,
  success: (data: any) => void | Promise<void>,
  messageKey = 'tenantIdentity.messages.saved',
) {
  if (busy.value) return
  const current = generation
  busy.value = true
  try {
    const result = await request()
    if (current !== generation) return
    if (messageKey) ElMessage.success(t(messageKey))
    emit('changed')
    await success(result)
  } catch (error) {
    if (current === generation) ElMessage.error(errorMessage(error))
  } finally {
    if (current === generation) busy.value = false
  }
}

function clampPage() {
  const totalPages = Math.max(1, Math.ceil(filteredUsers.value.length / pageSize.value))
  page.value = Math.max(1, Math.min(page.value, totalPages))
}

function loadUsers() {
  if (!canReadUsers.value || !tenantId.value) return
  return read(
    'users',
    signal => tenantGet<Row[]>('/tenants/oracle-users', { tenantId: tenantId.value }, { signal }),
    data => {
      users.value = Array.isArray(data) ? data : []
      usersLoaded.value = true
      clampPage()
    },
  )
}

function loadGroups() {
  if (managed.value || !allowed('USER_CREATE') || !tenantId.value) return
  groupsReady.value = false
  return read(
    'groups',
    signal => tenantPost<Row[]>('/tenants/groups', { tenantId: tenantId.value }, { signal }),
    data => {
      groups.value = Array.isArray(data) ? data : []
      groupsReady.value = true
    },
  )
}

function addUser() {
  if (!allowed('USER_CREATE')) return
  Object.assign(userForm, { username: '', email: '', groupId: '', useEmail: false })
  editor.value = 'user'
  if (!managed.value) void loadGroups()
}

async function createUser() {
  if (!allowed('USER_CREATE') || busy.value || (!managed.value && (!groupsReady.value || !groups.value.length))) return
  const email = userForm.email.trim()
  const username = userForm.useEmail ? email : userForm.username.trim()
  if (!username || !/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email) || (!managed.value && !userForm.groupId)) {
    ElMessage.warning(t('tenantIdentity.validation.user'))
    return
  }
  const groupName = groups.value.find(group => group.groupId === userForm.groupId)?.groupName || ''
  await mutate(
    () => tenantPost('/tenants/oracle-users', {
      tenantId: tenantId.value,
      username,
      email,
      ...(managed.value ? {} : { groupId: userForm.groupId }),
    }),
    async result => {
      editor.value = ''
      if (!managed.value) {
        credentials.value = {
          username: result.username,
          email: result.email,
          group: groupName,
          password: result.password,
        }
      }
      page.value = 1
      await loadUsers()
    },
    'tenantIdentity.messages.userCreated',
  )
}

async function resetPassword(user: Row) {
  if (!canResetUserPassword(user)) return
  const key = managed.value ? 'tenantIdentity.confirmations.resetPasswordManaged' : 'tenantIdentity.confirmations.resetPassword'
  if (!await confirm(t(key, { username: displayUsername(user.username) }), t('tenantIdentity.actions.resetPassword'))) return
  passwordResetNotice.value = ''
  await mutate(
    () => tenantPost('/tenants/oracle-users/resetPassword', {
      tenantId: tenantId.value,
      userId: user.id,
      userName: user.username,
    }, { timeout: 30000 }),
    result => {
      const data = result.data || {}
      if (data.success === false) throw new Error(data.message || t('tenantIdentity.messages.error'))
      if (typeof data.temporaryPassword === 'string' && data.temporaryPassword) {
        credentials.value = {
          username: data.loginUser || displayUsername(user.username),
          password: data.temporaryPassword,
          resetTime: data.resetTime,
        }
        ElMessage.success(t('tenantIdentity.messages.passwordReset'))
      } else {
        credentials.value = null
        passwordResetNotice.value = data.message
          || t(data.emailSent === true ? 'tenantIdentity.messages.passwordResetEmail' : 'tenantIdentity.messages.passwordResetAccepted')
        ElMessage.success(passwordResetNotice.value)
      }
    },
    '',
  )
}

async function deleteUser(user: Row) {
  if (!canDeleteUser(user)) return
  if (!await confirm(t('tenantIdentity.confirmations.deleteUser', { username: displayUsername(user.username) }), t('tenantIdentity.actions.deleteUser'))) return
  await mutate(
    () => tenantPost('/tenants/oracle-users/deleteUser', { tenantId: tenantId.value, userId: user.id }),
    loadUsers,
    'tenantIdentity.messages.userDeleted',
  )
}

function canResetUserPassword(user: Row) {
  return managed.value ? user.canResetPassword === true : allowed('USER_PASSWORD_RESET')
}

function canDeleteUser(user: Row) {
  return managed.value ? user.canDelete === true : allowed('USER_DELETE')
}

function canChangeUserState(user: Row) {
  return typeof user.active === 'boolean' && user.canManage === true && (!managed.value || canManageDomainUsers.value)
}

async function changeUserState(user: Row) {
  if (!canChangeUserState(user)) return
  const active = !user.active
  const confirmKey = active ? 'tenantIdentity.confirmations.enableUser' : 'tenantIdentity.confirmations.disableUser'
  const titleKey = active ? 'tenantIdentity.actions.enableUser' : 'tenantIdentity.actions.disableUser'
  if (!await confirm(t(confirmKey, { username: displayUsername(user.username) }), t(titleKey))) return
  await mutate(
    () => tenantPost('/tenants/oracle-users/state', { tenantId: tenantId.value, userId: user.id, active }),
    loadUsers,
    active ? 'tenantIdentity.messages.userEnabled' : 'tenantIdentity.messages.userDisabled',
  )
}

function isUserActive(user: Row) {
  return user.active === true || (user.active == null && user.lifecycleState === 'Active')
}

function userStatusLabel(user: Row) {
  if (typeof user.active === 'boolean') return t(user.active ? 'tenantIdentity.status.enabled' : 'tenantIdentity.status.disabled')
  return userStatus(user.lifecycleState)
}

function displayUsername(value = '') {
  return value.split('/').pop() || '—'
}

function userStatus(value?: string) {
  const key = String(value || '').toLowerCase()
  return ['active', 'inactive', 'creating', 'updating', 'deleting', 'deleted', 'failed', 'locked'].includes(key)
    ? t(`tenantIdentity.status.${key}`)
    : value || t('tenantIdentity.status.unknown')
}

function closeEditor() {
  editor.value = ''
  notificationEmail.value = ''
  apiKeyUser.value = null
  apiKeyData.value = null
  apiKeyCreateOpen.value = false
  apiKeyPublicPem.value = ''
  errors.apiKeys = null
  clearApiKeyCopyStates()
}

function guardDrawerClose(done: () => void) {
  if (!busy.value) done()
}

function handleDrawerClose(type: 'user' | 'policy' | 'apiKeys') {
  if (!busy.value && editor.value === type) closeEditor()
}

function clearApiKeyCopyStates() {
  apiKeyCopyTimers.forEach(timer => clearTimeout(timer))
  apiKeyCopyTimers.clear()
  Object.keys(apiKeyCopyState).forEach(key => {
    delete apiKeyCopyState[key]
  })
  Object.keys(expandedKeyIds).forEach(key => {
    delete expandedKeyIds[key]
  })
}

function toggleKeyIdExpanded(fingerprint: string) {
  expandedKeyIds[fingerprint] = !expandedKeyIds[fingerprint]
}

function openApiKeys(user: Row) {
  if (!canReadUsers.value || !user?.id) return
  apiKeyUser.value = user
  apiKeyData.value = null
  credData.value = null
  credDrawerTab.value = 'apiKeys'
  apiKeyCreateOpen.value = false
  apiKeyCreateMode.value = 'generate'
  apiKeyPublicPem.value = ''
  secretKeyName.value = ''
  authTokenDesc.value = ''
  errors.apiKeys = null
  errors.credentials = null
  clearApiKeyCopyStates()
  editor.value = 'apiKeys'
  void loadApiKeys()
  void loadUserCredentials()
}

function loadUserCredentials() {
  const user = apiKeyUser.value
  if (!canReadUsers.value || !tenantId.value || !user?.id) return
  return read(
    'credentials',
    async signal => {
      const result = await tenantGet('/tenants/oracle-users/credentials', {
        tenantId: tenantId.value,
        userId: user.id,
      }, { signal })
      if (result?.success === false) {
        throw new Error(result.message || t('tenantIdentity.messages.error'))
      }
      return (result?.data || null) as OciUserCredentialsData | null
    },
    data => {
      credData.value = data
      if (data?.capabilities) {
        capForm.canUseConsolePassword = Boolean(data.capabilities.canUseConsolePassword)
        capForm.canUseApiKeys = Boolean(data.capabilities.canUseApiKeys)
        capForm.canUseAuthTokens = Boolean(data.capabilities.canUseAuthTokens)
        capForm.canUseCustomerSecretKeys = Boolean(data.capabilities.canUseCustomerSecretKeys)
        capForm.canUseSmtpCredentials = Boolean(data.capabilities.canUseSmtpCredentials)
      }
    },
  )
}

async function submitCreateSecretKey() {
  const user = apiKeyUser.value
  if (!user?.id || !credData.value?.canManage || busy.value) return
  await mutate(
    async () => {
      const result = await tenantPost('/tenants/oracle-users/secret-keys/create', {
        tenantId: tenantId.value,
        userId: user.id,
        displayName: secretKeyName.value.trim() || undefined,
      })
      if (result?.success === false) {
        throw new Error(result.message || t('tenantIdentity.messages.error'))
      }
      return result?.data || null
    },
    async data => {
      secretKeyName.value = ''
      createdSecretKey.value = data
      await loadUserCredentials()
    },
    '',
  )
  if (createdSecretKey.value) {
    ElMessage.success(isEn.value ? 'S3 Customer Secret Key created' : '已生成 S3 Customer Secret Key（请立即保存 Secret Key）')
  }
}

async function handleDeleteSecretKey(item: OciCustomerSecretKeyItem) {
  const user = apiKeyUser.value
  if (!user?.id || !credData.value?.canManage) return
  if (!await confirm(
    isEn.value
      ? `Delete S3 Customer Secret Key "${item.displayName || item.id}"? Applications using this AK/SK will lose access immediately.`
      : `确认删除 S3 密钥「${item.displayName || item.id}」？使用该 AK/SK 的 Rclone / 对象存储客户端将立即失效。`,
    isEn.value ? 'Delete S3 Secret Key' : '删除 S3 密钥',
  )) return
  await mutate(
    async () => {
      const result = await tenantPost('/tenants/oracle-users/secret-keys/delete', {
        tenantId: tenantId.value,
        userId: user.id,
        keyId: item.id,
      })
      if (result?.success === false) throw new Error(result.message || t('tenantIdentity.messages.error'))
      return result
    },
    async () => {
      await loadUserCredentials()
    },
    'tenantIdentity.messages.saved',
  )
}

async function submitCreateAuthToken() {
  const user = apiKeyUser.value
  if (!user?.id || !credData.value?.canManage || busy.value) return
  await mutate(
    async () => {
      const result = await tenantPost('/tenants/oracle-users/auth-tokens/create', {
        tenantId: tenantId.value,
        userId: user.id,
        description: authTokenDesc.value.trim() || undefined,
      })
      if (result?.success === false) throw new Error(result.message || t('tenantIdentity.messages.error'))
      return result?.data || null
    },
    async data => {
      authTokenDesc.value = ''
      createdAuthToken.value = data
      await loadUserCredentials()
    },
    '',
  )
  if (createdAuthToken.value) {
    ElMessage.success(isEn.value ? 'Auth Token created' : '已生成 Auth Token（请立即保存令牌）')
  }
}

async function handleDeleteAuthToken(item: OciAuthTokenItem) {
  const user = apiKeyUser.value
  if (!user?.id || !credData.value?.canManage) return
  if (!await confirm(
    isEn.value
      ? `Revoke Auth Token "${item.description || item.id}"?`
      : `确认吊销 Auth Token「${item.description || item.id}」？`,
    isEn.value ? 'Revoke Auth Token' : '吊销 Auth Token',
  )) return
  await mutate(
    async () => {
      const result = await tenantPost('/tenants/oracle-users/auth-tokens/delete', {
        tenantId: tenantId.value,
        userId: user.id,
        tokenId: item.id,
      })
      if (result?.success === false) throw new Error(result.message || t('tenantIdentity.messages.error'))
      return result
    },
    async () => {
      await loadUserCredentials()
    },
    'tenantIdentity.messages.saved',
  )
}

async function submitCapabilities() {
  const user = apiKeyUser.value
  if (!user?.id || !credData.value?.canManage || busy.value) return
  await mutate(
    async () => {
      const result = await tenantPost('/tenants/oracle-users/capabilities', {
        tenantId: tenantId.value,
        userId: user.id,
        canUseConsolePassword: capForm.canUseConsolePassword,
        canUseApiKeys: credData.value?.currentPanelUser ? true : capForm.canUseApiKeys,
        canUseAuthTokens: capForm.canUseAuthTokens,
        canUseCustomerSecretKeys: capForm.canUseCustomerSecretKeys,
        canUseSmtpCredentials: capForm.canUseSmtpCredentials,
      })
      if (result?.success === false) throw new Error(result.message || t('tenantIdentity.messages.error'))
      return result
    },
    async () => {
      await loadUserCredentials()
    },
    'tenantIdentity.messages.saved',
  )
}

function loadIamPolicies() {
  if (!canReadUsers.value || !tenantId.value) return
  return read(
    'iamPolicies',
    async signal => {
      const result = await tenantGet('/tenants/oracle-policies', { tenantId: tenantId.value }, { signal })
      if (result?.success === false) throw new Error(result.message || t('tenantIdentity.messages.error'))
      return (result?.data || null) as OciPolicyAuditData | null
    },
    data => {
      iamPolicyAudit.value = data
    },
  )
}

function toggleCreateApiKeyPanel() {
  if (!canCreateApiKey.value) return
  apiKeyCreateOpen.value = !apiKeyCreateOpen.value
  if (apiKeyCreateOpen.value) {
    apiKeyCreateMode.value = 'generate'
    apiKeyPublicPem.value = ''
  }
}

async function submitCreateApiKey() {
  const user = apiKeyUser.value
  if (!user?.id || !canCreateApiKey.value || busy.value) return
  const isUpload = apiKeyCreateMode.value === 'upload'
  const pem = apiKeyPublicPem.value.trim()
  if (isUpload && (!pem.startsWith('-----BEGIN ') || !pem.includes('PUBLIC KEY-----'))) {
    ElMessage.warning(t('tenantIdentity.validation.publicKeyPem'))
    return
  }
  await mutate(
    async () => {
      const result = await tenantPost('/tenants/oracle-users/api-keys/create', {
        tenantId: tenantId.value,
        userId: user.id,
        ...(isUpload ? { publicKeyPem: pem } : {}),
      })
      if (result?.success === false) {
        throw new Error(result.message || t('tenantIdentity.messages.error'))
      }
      return (result?.data || null) as CreatedOciApiKeyResult | null
    },
    async data => {
      apiKeyCreateOpen.value = false
      apiKeyPublicPem.value = ''
      createdApiKeyResult.value = data
      await loadApiKeys()
    },
    'tenantIdentity.messages.apiKeyCreated',
  )
}

function downloadCreatedPrivateKey() {
  const result = createdApiKeyResult.value
  if (!result?.privateKeyPem) return
  const blob = new Blob([result.privateKeyPem], { type: 'application/x-pem-file;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = result.suggestedFileName || 'oci_api_key.pem'
  document.body.appendChild(link)
  link.click()
  link.remove()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
  ElMessage.success(t('tenantIdentity.messages.privateKeyDownloaded'))
}

function loadApiKeys() {
  const user = apiKeyUser.value
  if (!canReadUsers.value || !tenantId.value || !user?.id) return
  return read(
    'apiKeys',
    async signal => {
      const result = await tenantGet('/tenants/oracle-users/api-keys', {
        tenantId: tenantId.value,
        userId: user.id,
      }, { signal })
      if (result?.success === false) {
        throw new Error(result.message || t('tenantIdentity.messages.error'))
      }
      return (result?.data || null) as OciUserApiKeyData | null
    },
    data => {
      apiKeyData.value = data
    },
  )
}

async function deleteApiKey(item: OciApiKeyItem) {
  const user = apiKeyUser.value
  if (!user?.id || !item?.deletable || item.currentInUse) return
  if (!await confirm(
    t('tenantIdentity.confirmations.deleteApiKey', {
      username: displayUsername(user.username),
      fingerprint: item.fingerprint,
    }),
    t('tenantIdentity.actions.deleteApiKey'),
  )) return
  await mutate(
    async () => {
      const result = await tenantPost('/tenants/oracle-users/api-keys/delete', {
        tenantId: tenantId.value,
        userId: user.id,
        fingerprint: item.fingerprint,
      })
      if (result?.success === false) {
        throw new Error(result.message || t('tenantIdentity.messages.error'))
      }
      return result
    },
    async () => {
      await loadApiKeys()
    },
    'tenantIdentity.messages.apiKeyDeleted',
  )
}

async function copyApiKeyValue(stateKey: string, value: string) {
  if (!value) return
  let ok = false
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(value)
      ok = true
    } else {
      throw new Error('clipboard unavailable')
    }
  } catch {
    ok = false
  }
  const prevTimer = apiKeyCopyTimers.get(stateKey)
  if (prevTimer) clearTimeout(prevTimer)
  let message = t(ok ? 'tenantIdentity.messages.copied' : 'tenantIdentity.messages.copyFailed')
  if (message === lastCopyAnnouncement) message += '\u00A0'
  lastCopyAnnouncement = message
  apiKeyCopyState[stateKey] = { status: ok ? 'copied' : 'failed', message }
  apiKeyCopyTimers.set(stateKey, setTimeout(() => {
    apiKeyCopyState[stateKey] = { status: '', message: '' }
    apiKeyCopyTimers.delete(stateKey)
  }, 2200))
}

function copyFingerprint(fingerprint: string) {
  return copyApiKeyValue(`fp:${fingerprint}`, fingerprint)
}

function copyKeyId(fingerprint: string, keyId?: string) {
  if (!keyId) return
  return copyApiKeyValue(`id:${fingerprint}`, keyId)
}

function formatApiKeyTime(value?: string | number | null) {
  if (value == null || value === '') return '—'
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return String(value)
  return date.toLocaleString(locale.value.startsWith('zh') ? 'zh-CN' : 'en-US', {
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
    hour12: false,
  })
}

function loadPolicy() {
  if (!canManageSecurity.value || !tenantId.value) return
  policyReady.value = false
  return read(
    'policy',
    signal => tenantPost('/tenants/oracle-users/getPasspolicy', { tenantId: tenantId.value }, { signal }),
    result => {
      policies.value = Array.isArray(result.data) ? result.data : []
      policyForm.enablePasswordExpiry = policies.value.some(policy => policy.enablePasswordExpiry)
      const days = policies.value.filter(policy => policy.expiryDays != null).map(policy => Number(policy.expiryDays))
      policyForm.expiryDays = days.length ? Math.min(...days) : 120
      policyReady.value = true
    },
  )
}

function openPolicy() {
  if (!canManageSecurity.value) return
  editor.value = 'policy'
  void loadPolicy()
}

async function savePolicy() {
  if (!canManageSecurity.value || busy.value || !policyReady.value) return
  const days = Number(policyForm.expiryDays)
  if (policyForm.enablePasswordExpiry && (!Number.isInteger(days) || days < 0 || days > 365)) {
    ElMessage.warning(t('tenantIdentity.validation.expiryDays'))
    return
  }
  await mutate(
    () => tenantPost('/tenants/oracle-users/password-policy', {
      tenantId: tenantId.value,
      enablePasswordExpiry: policyForm.enablePasswordExpiry,
      expiryDays: policyForm.enablePasswordExpiry ? days : null,
    }),
    () => { editor.value = '' },
    'tenantIdentity.messages.policySaved',
  )
}

function loadRecipients() {
  if (!canManageSecurity.value || !tenantId.value) return
  return read(
    'notifications',
    signal => tenantPost('/tenants/notification/recipients', { tenantId: tenantId.value }, { signal }),
    result => {
      recipients.value = result.recipients || []
      recipientsLoaded.value = true
    },
  )
}

async function updateRecipient(removeEmail?: string) {
  if (!canManageSecurity.value) return
  const email = notificationEmail.value.trim().toLowerCase()
  if (!removeEmail && !/^[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\.[a-zA-Z]{2,}$/.test(email)) {
    ElMessage.warning(t('tenantIdentity.validation.email'))
    return
  }
  if (removeEmail && !await confirm(t('tenantIdentity.confirmations.removeRecipient', { email: removeEmail }), t('tenantIdentity.actions.removeRecipient'))) return
  await mutate(
    async () => {
      const latest = await tenantPost('/tenants/notification/recipients', { tenantId: tenantId.value })
      const current: string[] = latest.recipients || []
      if (!removeEmail && current.some(item => item.toLowerCase() === email)) {
        throw new Error(t('tenantIdentity.validation.duplicateRecipient'))
      }
      const emails = removeEmail ? current.filter(item => item !== removeEmail) : [...current, email]
      if (!emails.length) throw new Error(t('tenantIdentity.validation.lastRecipient'))
      return tenantPost('/tenants/notification/update', { tenantId: tenantId.value, emails })
    },
    async () => {
      notificationEmail.value = ''
      editor.value = ''
      await loadRecipients()
    },
    removeEmail ? 'tenantIdentity.messages.recipientRemoved' : 'tenantIdentity.messages.recipientAdded',
  )
}

function loadMfa() {
  if (!canManageSecurity.value || !tenantId.value) return
  return read(
    'mfa',
    signal => tenantGet('/tenants/mfa/status', { tenantId: tenantId.value }, { signal }),
    result => { mfa.value = result.data || {} },
  )
}

async function updateEmailMfa(enableEmail: boolean) {
  if (!canManageSecurity.value) return
  const action = enableEmail ? 'enableEmailMfa' : 'disableEmailMfa'
  if (!await confirm(t(`tenantIdentity.confirmations.${action}`), t(`tenantIdentity.actions.${action}`))) return
  await mutate(
    () => tenantPost('/tenants/mfa/email', { tenantId: tenantId.value, enableEmail }),
    loadMfa,
    'tenantIdentity.messages.emailMfaSaved',
  )
}

async function resetMfa() {
  if (!canManageSecurity.value) return
  if (!await confirm(t('tenantIdentity.confirmations.resetMfa'), t('tenantIdentity.actions.resetMfa'))) return
  await mutate(
    () => tenantPost(
      '/tenants/resetAccountFactor',
      new URLSearchParams({ tenantId: tenantId.value }),
      { headers: { 'Content-Type': 'application/x-www-form-urlencoded' } },
    ),
    loadMfa,
    'tenantIdentity.messages.mfaReset',
  )
}

async function copy(value: string) {
  try {
    await navigator.clipboard.writeText(value)
    ElMessage.success(t('tenantIdentity.messages.copied'))
  } catch {
    ElMessage.warning(t('tenantIdentity.messages.copyFailed'))
  }
}

function copyCredentials() {
  const data = credentials.value
  if (!data) return
  const line = (label: string, value: string) => t('tenantIdentity.credentialLine', { label: t(`tenantIdentity.labels.${label}`), value })
  void copy([
    line('username', data.username),
    data.email && line('email', data.email),
    data.group && line('userGroup', data.group),
    line('temporaryPassword', data.password),
  ].filter(Boolean).join('\n'))
}

function refreshCurrentTab() {
  if (tab.value === 'users') void loadUsers()
  else if (tab.value === 'policies') void loadIamPolicies()
  else if (tab.value === 'notifications') void loadRecipients()
  else void loadMfa()
}

function handlePageSizeChange(nextSize: number) {
  pageSize.value = nextSize
  page.value = 1
}

watch(keyword, () => {
  page.value = 1
})

watch(() => tenantId.value, () => {
  generation += 1
  readController.abort()
  readController = new AbortController()
  Object.keys(loading).forEach(key => {
    loading[key as LoadKey] = false
    errors[key as LoadKey] = null
  })
  busy.value = false
  editor.value = ''
  tab.value = 'users'
  keyword.value = ''
  page.value = 1
  users.value = []
  usersLoaded.value = false
  groups.value = []
  groupsReady.value = false
  policies.value = []
  policyReady.value = false
  recipients.value = []
  recipientsLoaded.value = false
  mfa.value = null
  credentials.value = null
  passwordResetNotice.value = ''
  notificationEmail.value = ''
  apiKeyUser.value = null
  apiKeyData.value = null
  credData.value = null
  credDrawerTab.value = 'apiKeys'
  apiKeyCreateOpen.value = false
  apiKeyPublicPem.value = ''
  createdApiKeyResult.value = null
  createdSecretKey.value = null
  createdAuthToken.value = null
  iamPolicyAudit.value = null
  policyRiskFilter.value = 'ALL'
  clearApiKeyCopyStates()
  if (canReadUsers.value) void loadUsers()
}, { immediate: true })

watch(tab, value => {
  editor.value = ''
  if (!canReadUsers.value) return
  if (value === 'policies') void loadIamPolicies()
  if (value === 'notifications') void loadRecipients()
  if (value === 'mfa') void loadMfa()
})

watch(() => [route.query.mobileRecord, tenantId.value], () => {
  if (!compact.value || !canReadUsers.value || busy.value) return
  const selectedRecord = route.query.mobileRecord
  if (typeof selectedRecord !== 'string') return
  if (canManageSecurity.value && selectedRecord.startsWith(`${recipientsListId.value}:`)) tab.value = 'notifications'
  else if (selectedRecord.startsWith(`${usersListId.value}:`)) tab.value = 'users'
}, { immediate: true })

onBeforeUnmount(() => {
  generation += 1
  readController.abort()
  clearApiKeyCopyStates()
})

defineExpose({
  addUser,
  openPolicy,
  openApiKeys,
  loadApiKeys,
  deleteApiKey,
  createUser,
  savePolicy,
  handleDrawerClose,
  userForm,
  policyForm,
})
</script>

<template>
  <div class="identity-workspace" :aria-busy="loadingTenant || busy || loading.users || loading.notifications || loading.mfa">
    <section class="tenant-card identity-card" data-motion-enter :aria-label="t('tenantIdentity.titles.users')">
      <div class="list-toolbar identity-toolbar">
        <div class="identity-toolbar-lead">
          <span class="tenant-context" :title="tenantName">
            <span class="context-dot" />
            <span class="context-name">{{ tenantName }}</span>
          </span>
          <div class="identity-tab-bar" role="tablist" :aria-label="t('tenantIdentity.titles.users')">
            <button
              type="button"
              role="tab"
              class="identity-tab-btn"
              :class="{ 'is-active': tab === 'users' }"
              :aria-selected="tab === 'users'"
              :disabled="busy"
              @click="tab = 'users'"
            >
              <i class="i-mdi-account-group-outline" aria-hidden="true" />
              <span>{{ t('tenantIdentity.tabs.users') }}</span>
            </button>
            <button
              type="button"
              role="tab"
              class="identity-tab-btn"
              :class="{ 'is-active': tab === 'policies' }"
              :aria-selected="tab === 'policies'"
              :disabled="busy"
              @click="tab = 'policies'"
            >
              <i class="i-mdi-shield-search" aria-hidden="true" />
              <span>{{ isEn ? 'IAM Policy Audit' : 'IAM 策略审计' }}</span>
            </button>
            <button
              v-if="canManageSecurity"
              type="button"
              role="tab"
              class="identity-tab-btn"
              :class="{ 'is-active': tab === 'notifications' }"
              :aria-selected="tab === 'notifications'"
              :disabled="busy"
              @click="tab = 'notifications'"
            >
              <i class="i-mdi-email-check-outline" aria-hidden="true" />
              <span>{{ t('tenantIdentity.tabs.notifications') }}</span>
            </button>
            <button
              v-if="canManageSecurity"
              type="button"
              role="tab"
              class="identity-tab-btn"
              :class="{ 'is-active': tab === 'mfa' }"
              :aria-selected="tab === 'mfa'"
              :disabled="busy"
              @click="tab = 'mfa'"
            >
              <i class="i-mdi-shield-key-outline" aria-hidden="true" />
              <span>{{ t('tenantIdentity.tabs.mfa') }}</span>
            </button>
          </div>
          <form v-if="tab === 'users'" class="tenant-search identity-search" role="search" @submit.prevent>
            <i class="i-mdi-magnify" aria-hidden="true" />
            <input
              v-model="keyword"
              :placeholder="`${t('tenantIdentity.labels.username')} / ${t('tenantIdentity.labels.email')}`"
              :aria-label="t('tenantIdentity.labels.username')"
              autocomplete="off"
              @keydown.esc.prevent="keyword = ''"
            />
            <button v-if="keyword" type="button" :aria-label="t('tenant.list.clearSearch')" @click="keyword = ''">
              <i class="i-mdi-close-circle" />
            </button>
          </form>
        </div>

        <div class="toolbar-actions" data-page-error-anchor>
          <button
            type="button"
            class="toolbar-button"
            :aria-label="tab === 'mfa' ? t('tenantIdentity.actions.refreshStatus') : t('tenantIdentity.actions.refresh')"
            :title="tab === 'mfa' ? t('tenantIdentity.actions.refreshStatus') : t('tenantIdentity.actions.refresh')"
            :disabled="loadingTenant || busy || loading.users || loading.notifications || loading.mfa"
            @click="refreshCurrentTab"
          >
            <i
              class="i-mdi-refresh"
              :class="{ 'is-spinning': loadingTenant || loading.users || loading.notifications || loading.mfa }"
              aria-hidden="true"
            />
          </button>
          <template v-if="tab === 'users'">
            <GhostBtn v-if="canManageSecurity" :disabled="!tenant || busy" @click="openPolicy">
              <i class="i-mdi-shield-lock-outline" aria-hidden="true" />
              {{ t('tenantIdentity.actions.passwordPolicy') }}
            </GhostBtn>
            <PrimaryBtn v-if="allowed('USER_CREATE')" :disabled="!tenant || busy" @click="addUser">
              <i class="i-mdi-account-plus-outline" aria-hidden="true" />
              {{ t('tenantIdentity.actions.addUser') }}
            </PrimaryBtn>
          </template>
          <template v-else-if="tab === 'notifications' && canManageSecurity">
            <PrimaryBtn v-if="editor !== 'notification'" :disabled="!tenant || busy" @click="editor = 'notification'">
              <i class="i-mdi-email-plus-outline" aria-hidden="true" />
              {{ t('tenantIdentity.actions.addRecipient') }}
            </PrimaryBtn>
          </template>
        </div>
      </div>

      <div v-if="tenantError" class="identity-notice-wrap">
        <PageErrorNotice>
          <div>
            <strong>{{ t('tenant.list.refreshFailed') }}</strong>
            <p>{{ tenantError }}</p>
          </div>
          <GhostBtn @click="emit('retryTenant')">{{ t('tenant.common.retry') }}</GhostBtn>
        </PageErrorNotice>
      </div>

      <template v-else-if="loadingTenant && !tenant">
        <div
          v-loading="true"
          class="identity-loading-state"
          role="status"
          :aria-label="t('tenantIdentity.loading.users')"
          :element-loading-text="t('tenantIdentity.loading.users')"
        />
      </template>

      <template v-else-if="canReadUsers">
        <div v-if="passwordResetNotice && tab === 'users'" class="identity-notice-wrap">
          <el-alert :title="passwordResetNotice" type="success" :closable="true" show-icon @close="passwordResetNotice = ''" />
        </div>

        <Transition name="identity-panel" mode="out-in">
          <div v-if="tab === 'users'" key="users" class="identity-tab-pane">
            <div v-if="errors.users" class="identity-notice-wrap">
              <PageErrorNotice>
                <p>{{ errorMessage(errors.users) }}</p>
                <GhostBtn @click="loadUsers">{{ t('tenant.common.retry') }}</GhostBtn>
              </PageErrorNotice>
            </div>

            <div
              v-loading="loading.users"
              class="table-stage identity-table-stage"
              :class="{ 'is-refreshing': loading.users && usersLoaded }"
              :element-loading-text="t('tenantIdentity.loading.users')"
            >
              <div v-if="loading.users && usersLoaded" class="refresh-track" aria-hidden="true"><span /></div>
              <div class="table-scroll" tabindex="0" :aria-label="t('tenantIdentity.tabs.users')">
                <template v-if="compact">
                  <MobileRecordList
                    drilldown
                    :list-id="usersListId"
                    :record-keys="filteredUsers.map(row => String(row.id))"
                    :loading="loading.users"
                    class="identity-mobile-list"
                  >
                    <MobileRecordCard
                      v-for="row in mobileUsers"
                      :key="row.id"
                      :record-key="String(row.id)"
                      :summary-title="displayUsername(row.username)"
                      :summary-meta="row.email || row.domain || '—'"
                      :summary-status="userStatusLabel(row)"
                      :summary-tone="isUserActive(row) ? 'success' : 'neutral'"
                    >
                      <template #identity><h3 class="mobile-record-title">{{ displayUsername(row.username) }}</h3></template>
                      <dl class="mobile-record-fields">
                        <div class="mobile-record-wide"><dt>{{ t('tenantIdentity.labels.domain') }}</dt><dd>{{ row.domain || '—' }}</dd></div>
                        <div class="mobile-record-wide"><dt>{{ t('tenantIdentity.labels.email') }}</dt><dd>{{ row.email || '—' }}</dd></div>
                        <div>
                          <dt>{{ t('tenantIdentity.labels.status') }}</dt>
                          <dd>
                            <span class="tenant-status" :class="isUserActive(row) ? 'status-active' : 'status-inactive'">
                              <span />{{ userStatusLabel(row) }}
                            </span>
                          </dd>
                        </div>
                        <div class="mobile-record-wide"><dt>{{ t('tenantIdentity.labels.createdAt') }}</dt><dd>{{ row.timeCreated || '—' }}</dd></div>
                        <div class="mobile-record-wide"><dt>{{ t('tenantIdentity.labels.lastLogin') }}</dt><dd>{{ row.lastSuccessfulLoginTime || '—' }}</dd></div>
                      </dl>
                      <template #footer>
                        <el-button :disabled="busy || loading.users" @click="openApiKeys(row)">
                          {{ t('tenantIdentity.actions.apiKeys') }}
                        </el-button>
                        <el-button
                          v-if="canChangeUserState(row)"
                          :type="row.active ? 'warning' : 'primary'"
                          plain
                          :disabled="busy || loading.users"
                          @click="changeUserState(row)"
                        >
                          {{ t(row.active ? 'tenantIdentity.actions.disableUser' : 'tenantIdentity.actions.enableUser') }}
                        </el-button>
                        <el-button v-if="canResetUserPassword(row)" :disabled="busy || loading.users" @click="resetPassword(row)">
                          {{ t('tenantIdentity.actions.resetPassword') }}
                        </el-button>
                        <el-button v-if="canDeleteUser(row)" type="danger" plain :disabled="busy || loading.users" @click="deleteUser(row)">
                          {{ t('tenantIdentity.actions.delete') }}
                        </el-button>
                      </template>
                    </MobileRecordCard>
                  </MobileRecordList>
                </template>

                <table v-else class="tenant-table identity-table">
                  <thead>
                    <tr>
                      <th scope="col">{{ t('tenantIdentity.labels.domain') }}</th>
                      <th scope="col">{{ t('tenantIdentity.labels.username') }}</th>
                      <th scope="col">{{ t('tenantIdentity.labels.email') }}</th>
                      <th scope="col">{{ t('tenantIdentity.labels.status') }}</th>
                      <th scope="col">{{ t('tenantIdentity.labels.createdAt') }}</th>
                      <th scope="col">{{ t('tenantIdentity.labels.lastLogin') }}</th>
                      <th scope="col" class="row-actions-column identity-actions-col" :style="actionsColumnStyle">{{ t('tenantIdentity.labels.actions') }}</th>
                    </tr>
                  </thead>
                  <tbody>
                    <template v-if="loading.users && !usersLoaded">
                      <tr v-for="n in 4" :key="`skeleton-${n}`" class="skeleton-row">
                        <td><span class="skeleton" /></td>
                        <td><span class="skeleton skeleton-name" /></td>
                        <td><span class="skeleton" /></td>
                        <td><span class="skeleton" /></td>
                        <td><span class="skeleton" /></td>
                        <td><span class="skeleton" /></td>
                        <td class="row-actions-column identity-actions-col" :style="actionsColumnStyle"><span class="skeleton" /></td>
                      </tr>
                    </template>
                    <tr v-for="row in pageUsers" v-else :key="row.id">
                      <td><span class="identity-cell-text">{{ row.domain || '—' }}</span></td>
                      <td><span class="user-name" :title="displayUsername(row.username)">{{ displayUsername(row.username) }}</span></td>
                      <td><span class="identity-email-text" :title="row.email || ''">{{ row.email || '—' }}</span></td>
                      <td>
                        <span class="tenant-status" :class="isUserActive(row) ? 'status-active' : 'status-inactive'">
                          <span />{{ userStatusLabel(row) }}
                        </span>
                      </td>
                      <td><span class="created-at">{{ row.timeCreated || '—' }}</span></td>
                      <td><span class="created-at">{{ row.lastSuccessfulLoginTime || '—' }}</span></td>
                      <td class="row-actions-column identity-actions-col" :style="actionsColumnStyle">
                        <div class="table-actions">
                          <el-button link :disabled="busy" @click="openApiKeys(row)">
                            {{ t('tenantIdentity.actions.apiKeys') }}
                          </el-button>
                          <el-button
                            v-if="canChangeUserState(row)"
                            link
                            :type="row.active ? 'warning' : 'primary'"
                            :disabled="busy"
                            @click="changeUserState(row)"
                          >
                            {{ t(row.active ? 'tenantIdentity.actions.disableUser' : 'tenantIdentity.actions.enableUser') }}
                          </el-button>
                          <el-button v-if="canResetUserPassword(row)" link :disabled="busy" @click="resetPassword(row)">
                            {{ t('tenantIdentity.actions.resetPassword') }}
                          </el-button>
                          <el-button v-if="canDeleteUser(row)" link type="danger" :disabled="busy" @click="deleteUser(row)">
                            {{ t('tenantIdentity.actions.delete') }}
                          </el-button>
                        </div>
                      </td>
                    </tr>
                  </tbody>
                </table>

                <div v-if="!loading.users && !filteredUsers.length" class="tenant-empty" role="status">
                  <div class="empty-icon"><i class="i-mdi-account-search-outline" aria-hidden="true" /></div>
                  <h3>{{ t('tenantIdentity.empty.users') }}</h3>
                  <p>{{ t('tenantIdentity.descriptions.users') }}</p>
                </div>
              </div>
            </div>

            <PagePagination
              v-model:current-page="page"
              :page-size="pageSize"
              :page-sizes="[5, 10, 20, 50]"
              :total="filteredUsers.length"
              :disabled="busy"
              @size-change="handlePageSizeChange"
            >
              <p aria-live="polite">{{ t('tenantIdentity.counts.users', { count: filteredUsers.length }) }}</p>
            </PagePagination>
          </div>

          <div v-else-if="tab === 'notifications' && canManageSecurity" key="notifications" class="identity-tab-pane">
            <div v-if="errors.notifications" class="identity-notice-wrap">
              <PageErrorNotice>
                <p>{{ errorMessage(errors.notifications) }}</p>
                <GhostBtn @click="loadRecipients">{{ t('tenant.common.retry') }}</GhostBtn>
              </PageErrorNotice>
            </div>

            <div class="identity-subpanel">
              <el-form v-if="editor === 'notification'" class="notification-form" label-position="top" @submit.prevent="updateRecipient()">
                <el-form-item :label="t('tenantIdentity.labels.notificationEmail')" required>
                  <el-input v-model="notificationEmail" type="email" :placeholder="t('tenantIdentity.placeholders.email')" :disabled="busy" />
                </el-form-item>
                <div class="actions">
                  <el-button :disabled="busy" @click="closeEditor">{{ t('tenantIdentity.actions.cancel') }}</el-button>
                  <el-button type="primary" native-type="submit" :loading="busy">{{ t('tenantIdentity.actions.add') }}</el-button>
                </div>
              </el-form>
            </div>

            <div
              v-loading="loading.notifications"
              class="table-stage identity-table-stage"
              :class="{ 'is-refreshing': loading.notifications && recipientsLoaded }"
              :element-loading-text="t('tenantIdentity.loading.notifications')"
            >
              <div v-if="loading.notifications && recipientsLoaded" class="refresh-track" aria-hidden="true"><span /></div>
              <div class="table-scroll" tabindex="0" :aria-label="t('tenantIdentity.tabs.notifications')">
                <template v-if="compact">
                  <MobileRecordList
                    drilldown
                    :list-id="recipientsListId"
                    :record-keys="recipients"
                    :loading="loading.notifications"
                    class="identity-mobile-list"
                  >
                    <MobileRecordCard
                      v-for="(email, index) in recipients"
                      :key="email"
                      :record-key="email"
                      :summary-title="email"
                      :summary-status="t('tenantIdentity.status.normal')"
                      summary-tone="success"
                    >
                      <template #identity><h3 class="mobile-record-title">{{ email }}</h3></template>
                      <dl class="mobile-record-fields">
                        <div><dt>{{ t('tenantIdentity.labels.index') }}</dt><dd>{{ index + 1 }}</dd></div>
                        <div>
                          <dt>{{ t('tenantIdentity.labels.status') }}</dt>
                          <dd><span class="tenant-status status-active"><span />{{ t('tenantIdentity.status.normal') }}</span></dd>
                        </div>
                        <div class="mobile-record-wide"><dt>{{ t('tenantIdentity.labels.notificationEmail') }}</dt><dd>{{ email }}</dd></div>
                      </dl>
                      <template #footer>
                        <el-button type="danger" plain :disabled="busy || loading.notifications" @click="updateRecipient(email)">
                          {{ t('tenantIdentity.actions.remove') }}
                        </el-button>
                      </template>
                    </MobileRecordCard>
                  </MobileRecordList>
                </template>

                <table v-else class="tenant-table identity-table">
                  <thead>
                    <tr>
                      <th scope="col" style="width: 84px">{{ t('tenantIdentity.labels.index') }}</th>
                      <th scope="col">{{ t('tenantIdentity.labels.notificationEmail') }}</th>
                      <th scope="col" style="width: 120px">{{ t('tenantIdentity.labels.status') }}</th>
                      <th scope="col" class="row-actions-column" style="width: 120px; min-width: 120px">{{ t('tenantIdentity.labels.actions') }}</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="(email, index) in recipients" :key="email">
                      <td>{{ index + 1 }}</td>
                      <td><span class="user-name">{{ email }}</span></td>
                      <td><span class="tenant-status status-active"><span />{{ t('tenantIdentity.status.normal') }}</span></td>
                      <td class="row-actions-column" style="width: 120px; min-width: 120px">
                        <div class="table-actions">
                          <el-button link type="danger" :disabled="busy" @click="updateRecipient(email)">
                            {{ t('tenantIdentity.actions.remove') }}
                          </el-button>
                        </div>
                      </td>
                    </tr>
                  </tbody>
                </table>

                <div v-if="!loading.notifications && !recipients.length" class="tenant-empty" role="status">
                  <div class="empty-icon"><i class="i-mdi-email-outline" aria-hidden="true" /></div>
                  <h3>{{ t('tenantIdentity.empty.recipients') }}</h3>
                  <p>{{ t('tenantIdentity.descriptions.notifications') }}</p>
                </div>
              </div>
            </div>

            <div class="identity-card-footer">
              <p class="secondary">{{ t('tenantIdentity.counts.recipients', { count: recipients.length }) }}</p>
            </div>
          </div>

          <div v-else-if="tab === 'policies'" key="policies" class="identity-tab-pane">
            <div
              class="identity-policy-audit-stage"
              v-loading="loading.iamPolicies"
              :element-loading-text="isEn ? 'Loading IAM policies…' : '正在拉取租户 IAM 策略…'"
            >
              <div v-if="errors.iamPolicies" class="identity-notice-wrap-inline">
                <PageErrorNotice>
                  <p>{{ errorMessage(errors.iamPolicies) }}</p>
                  <GhostBtn @click="loadIamPolicies">{{ t('tenant.common.retry') }}</GhostBtn>
                </PageErrorNotice>
              </div>
              <template v-else-if="iamPolicyAudit">
                <div class="policy-audit-head">
                  <div class="policy-audit-metrics">
                    <span class="policy-metric-chip">
                      {{ isEn ? 'Policies' : '策略总数' }}: <strong>{{ iamPolicyAudit.totalPolicies }}</strong>
                    </span>
                    <span class="policy-metric-chip">
                      {{ isEn ? 'Statements' : '语句总数' }}: <strong>{{ iamPolicyAudit.totalStatements }}</strong>
                    </span>
                    <span class="policy-metric-chip" :class="iamPolicyAudit.highRiskCount > 0 ? 'is-high' : 'is-safe'">
                      {{ isEn ? 'High-Privilege' : '高危提权语句' }}: <strong>{{ iamPolicyAudit.highRiskCount }}</strong>
                    </span>
                    <span v-if="iamPolicyAudit.mediumRiskCount > 0" class="policy-metric-chip is-med">
                      {{ isEn ? 'Tenancy-Wide' : '租户级管理语句' }}: <strong>{{ iamPolicyAudit.mediumRiskCount }}</strong>
                    </span>
                  </div>
                  <div class="policy-risk-filters">
                    <button
                      type="button"
                      class="policy-filter-btn"
                      :class="{ 'is-active': policyRiskFilter === 'ALL' }"
                      @click="policyRiskFilter = 'ALL'"
                    >
                      {{ isEn ? 'All Policies' : '全部策略' }}
                    </button>
                    <button
                      type="button"
                      class="policy-filter-btn"
                      :class="{ 'is-active': policyRiskFilter === 'HIGH' }"
                      @click="policyRiskFilter = 'HIGH'"
                    >
                      {{ isEn ? 'Privileged Only' : '仅看高/中危' }}
                    </button>
                  </div>
                </div>

                <div v-if="!filteredAuditPolicies.length" class="tenant-empty" role="status">
                  <div class="empty-icon"><i class="i-mdi-shield-check-outline" aria-hidden="true" /></div>
                  <h3>{{ isEn ? 'No matching IAM policies' : '暂无匹配的 IAM 策略记录' }}</h3>
                </div>
                <div v-else class="policy-audit-list">
                  <article
                    v-for="pol in filteredAuditPolicies"
                    :key="pol.id"
                    class="policy-audit-card"
                    :class="`is-risk-${pol.risk.toLowerCase()}`"
                  >
                    <div class="policy-audit-card-head">
                      <div class="policy-audit-title-row">
                        <strong>{{ pol.name }}</strong>
                        <span class="policy-risk-badge" :class="`is-${pol.risk.toLowerCase()}`">
                          {{ pol.risk === 'HIGH' ? (isEn ? 'High Privilege' : '高危提权') : pol.risk === 'MEDIUM' ? (isEn ? 'Tenancy Manage' : '租户级管理') : (isEn ? 'Standard' : '常规') }}
                        </span>
                        <span class="policy-comp-tag">{{ pol.compartmentName }}</span>
                      </div>
                      <span class="secondary">{{ formatApiKeyTime(pol.timeCreated) }}</span>
                    </div>
                    <p v-if="pol.description" class="secondary policy-audit-desc">{{ pol.description }}</p>
                    <ul class="policy-stmt-list">
                      <li
                        v-for="(stmt, sIdx) in pol.statements"
                        :key="`${pol.id}-${sIdx}`"
                        class="policy-stmt-item"
                        :class="`is-${stmt.risk.toLowerCase()}`"
                      >
                        <code>{{ stmt.statement }}</code>
                      </li>
                    </ul>
                  </article>
                </div>
              </template>
            </div>
          </div>

          <div v-else-if="canManageSecurity" key="mfa" class="identity-tab-pane">
            <div
              class="identity-mfa-stage"
              v-loading="loading.mfa"
              :element-loading-text="t('tenantIdentity.loading.mfa')"
            >
              <div v-if="errors.mfa" class="identity-notice-wrap-inline">
                <PageErrorNotice>
                  <p>{{ errorMessage(errors.mfa) }}</p>
                  <GhostBtn @click="loadMfa">{{ t('tenant.common.retry') }}</GhostBtn>
                </PageErrorNotice>
              </div>
              <p class="identity-stage-desc">{{ t('tenantIdentity.descriptions.mfa') }}</p>
              <div class="factor-list">
                <div v-for="factor in mfaFactors" :key="factor.key" class="factor-row">
                  <div class="factor-icon"><i :class="factor.icon" aria-hidden="true" /></div>
                  <div class="factor-label">
                    <strong>{{ factor.name }}</strong>
                    <p class="secondary">{{ factor.description }}</p>
                  </div>
                  <span class="tenant-status" :class="mfa?.[factor.key] ? 'status-active' : 'status-inactive'">
                    <span />{{ t(mfa ? (mfa[factor.key] ? 'tenantIdentity.status.enabled' : 'tenantIdentity.status.notEnabled') : 'tenantIdentity.status.pending') }}
                  </span>
                </div>
              </div>
              <div class="form-actions spread">
                <el-button :disabled="busy" @click="resetMfa">{{ t('tenantIdentity.actions.resetMfa') }}</el-button>
                <div class="actions">
                  <el-button :disabled="busy || !mfa" @click="updateEmailMfa(false)">{{ t('tenantIdentity.actions.disableEmailMfa') }}</el-button>
                  <el-button type="primary" :disabled="busy || !mfa" :loading="busy" @click="updateEmailMfa(true)">{{ t('tenantIdentity.actions.enableEmailMfa') }}</el-button>
                </div>
              </div>
            </div>
          </div>
        </Transition>
      </template>
    </section>

    <el-drawer
      :model-value="userDrawerVisible"
      :title="t('tenantIdentity.actions.addUser')"
      class="identity-drawer identity-user-drawer"
      direction="rtl"
      :size="compact ? 'min(94vw, 460px)' : '500px'"
      append-to-body
      destroy-on-close
      :close-on-click-modal="false"
      :close-on-press-escape="!busy"
      :show-close="!busy"
      :before-close="guardDrawerClose"
      @close="handleDrawerClose('user')"
    >
      <template #header>
        <div class="identity-drawer-header">
          <div class="identity-drawer-icon"><i class="i-mdi-account-plus-outline" aria-hidden="true" /></div>
          <div class="identity-drawer-heading">
            <h3 class="identity-drawer-title">{{ t('tenantIdentity.actions.addUser') }}</h3>
            <p class="identity-drawer-subtitle">{{ tenantName }}</p>
          </div>
        </div>
      </template>
      <div class="identity-drawer-body" v-loading="loading.groups">
        <div class="drawer-intro-banner">
          <i class="i-mdi-information-outline" aria-hidden="true" />
          <p>{{ managed ? t('tenantIdentity.descriptions.restrictedNewUser') : t('tenantIdentity.descriptions.newUser') }}</p>
        </div>
        <PageErrorNotice v-if="errors.groups">
          <p>{{ errorMessage(errors.groups) }}</p>
          <el-button text @click="loadGroups">{{ t('tenantIdentity.actions.reloadGroups') }}</el-button>
        </PageErrorNotice>
        <div class="drawer-section-card">
          <div class="drawer-section-label">{{ t('tenantIdentity.labels.accountInfo') }}</div>
          <el-form class="drawer-form" label-position="top" :disabled="busy" @submit.prevent="createUser">
            <button type="submit" class="drawer-hidden-submit" tabindex="-1" aria-hidden="true" />
            <el-form-item :label="t('tenantIdentity.labels.username')" required>
              <el-input
                :model-value="userForm.useEmail ? userForm.email : userForm.username"
                :disabled="userForm.useEmail"
                :placeholder="t('tenantIdentity.placeholders.username')"
                autocomplete="off"
                @update:model-value="userForm.username = $event"
              />
            </el-form-item>
            <div class="drawer-toggle-strip">
              <el-checkbox v-model="userForm.useEmail">{{ t('tenantIdentity.labels.useEmail') }}</el-checkbox>
            </div>
            <el-form-item :label="t('tenantIdentity.labels.email')" required :class="{ 'drawer-last-item': managed }">
              <el-input v-model="userForm.email" type="email" :placeholder="t('tenantIdentity.placeholders.email')" />
            </el-form-item>
            <el-form-item v-if="!managed" :label="t('tenantIdentity.labels.userGroup')" required class="drawer-last-item">
              <el-select v-model="userForm.groupId" popper-class="tenant-identity-select" :placeholder="t('tenantIdentity.placeholders.group')" :disabled="!groupsReady">
                <el-option v-for="group in groups" :key="group.groupId" :label="group.groupName" :value="group.groupId" />
              </el-select>
            </el-form-item>
          </el-form>
        </div>
      </div>
      <template #footer>
        <div class="identity-drawer-footer">
          <el-button :disabled="busy" @click="handleDrawerClose('user')">{{ t('tenantIdentity.actions.cancel') }}</el-button>
          <el-button type="primary" :loading="busy" :disabled="!managed && (!groupsReady || !groups.length)" @click="createUser">
            {{ t('tenantIdentity.actions.createUser') }}
          </el-button>
        </div>
      </template>
    </el-drawer>

    <el-drawer
      :model-value="policyDrawerVisible"
      :title="t('tenantIdentity.actions.passwordPolicy')"
      class="identity-drawer identity-policy-drawer"
      direction="rtl"
      :size="compact ? 'min(94vw, 460px)' : '500px'"
      append-to-body
      destroy-on-close
      :close-on-click-modal="false"
      :close-on-press-escape="!busy"
      :show-close="!busy"
      :before-close="guardDrawerClose"
      @close="handleDrawerClose('policy')"
    >
      <template #header>
        <div class="identity-drawer-header">
          <div class="identity-drawer-icon"><i class="i-mdi-shield-lock-outline" aria-hidden="true" /></div>
          <div class="identity-drawer-heading">
            <h3 class="identity-drawer-title">{{ t('tenantIdentity.actions.passwordPolicy') }}</h3>
            <p class="identity-drawer-subtitle">{{ tenantName }}</p>
          </div>
        </div>
      </template>
      <div class="identity-drawer-body" v-loading="loading.policy">
        <div class="drawer-intro-banner">
          <i class="i-mdi-information-outline" aria-hidden="true" />
          <p>{{ t('tenantIdentity.descriptions.policy') }}</p>
        </div>
        <PageErrorNotice v-if="errors.policy">
          <p>{{ errorMessage(errors.policy) }}</p>
          <el-button text @click="loadPolicy">{{ t('tenantIdentity.actions.reload') }}</el-button>
        </PageErrorNotice>
        <div v-if="policies.length" class="drawer-section-card">
          <div class="drawer-section-label">{{ t('tenantIdentity.labels.currentPolicies') }}</div>
          <div class="policy-list">
            <div v-for="(policy, index) in policies" :key="index" class="policy-row">
              <span class="policy-name">{{ policy.name || t('tenantIdentity.labels.policy', { index: index + 1 }) }}</span>
              <span class="policy-badge" :class="policy.enablePasswordExpiry ? 'is-expiring' : 'is-permanent'">
                {{ policy.enablePasswordExpiry ? t('tenantIdentity.status.expiresIn', { days: policy.expiryDays ?? 0 }) : t('tenantIdentity.status.neverExpires') }}
              </span>
            </div>
          </div>
        </div>
        <div class="drawer-section-card">
          <div class="drawer-section-label">{{ t('tenantIdentity.labels.policySettings') }}</div>
          <el-form class="drawer-form" label-position="top" :disabled="busy || !policyReady" @submit.prevent="savePolicy">
            <button type="submit" class="drawer-hidden-submit" tabindex="-1" aria-hidden="true" />
            <div class="setting-row">
              <div class="setting-copy">
                <strong>{{ t('tenantIdentity.labels.enablePasswordExpiry') }}</strong>
                <p class="secondary">{{ t('tenantIdentity.descriptions.passwordExpiry') }}</p>
              </div>
              <el-switch v-model="policyForm.enablePasswordExpiry" :aria-label="t('tenantIdentity.labels.enablePasswordExpiry')" />
            </div>
            <div v-if="policyForm.enablePasswordExpiry" class="policy-expiry-field">
              <el-form-item :label="t('tenantIdentity.labels.expiryDays')" class="drawer-last-item">
                <el-input-number v-model="policyForm.expiryDays" class="policy-days-input" :min="0" :max="365" :precision="0" />
                <p class="field-hint">{{ t('tenantIdentity.validation.expiryDays') }}</p>
              </el-form-item>
            </div>
          </el-form>
        </div>
      </div>
      <template #footer>
        <div class="identity-drawer-footer">
          <el-button :disabled="busy" @click="handleDrawerClose('policy')">{{ t('tenantIdentity.actions.cancel') }}</el-button>
          <el-button type="primary" :loading="busy" :disabled="!policyReady" @click="savePolicy">
            {{ t('tenantIdentity.actions.savePolicy') }}
          </el-button>
        </div>
      </template>
    </el-drawer>

    <el-drawer
      :model-value="apiKeysDrawerVisible"
      :title="t('tenantIdentity.labels.apiKeys')"
      class="identity-drawer identity-apikeys-drawer"
      direction="rtl"
      :size="compact ? 'min(94vw, 480px)' : '560px'"
      append-to-body
      destroy-on-close
      :close-on-click-modal="false"
      :close-on-press-escape="!busy"
      :show-close="!busy"
      :before-close="guardDrawerClose"
      @close="handleDrawerClose('apiKeys')"
    >
      <template #header>
        <div class="identity-drawer-header">
          <div class="identity-drawer-icon"><i class="i-mdi-key-variant" aria-hidden="true" /></div>
          <div class="identity-drawer-heading">
            <h3 class="identity-drawer-title">{{ t('tenantIdentity.labels.apiKeys') }}</h3>
            <p class="identity-drawer-subtitle">
              {{ displayUsername(apiKeyUser?.username) }} · {{ tenantName }}
            </p>
          </div>
        </div>
      </template>
      <div
        class="identity-drawer-body"
        v-loading="credDrawerTab === 'apiKeys' ? loading.apiKeys : loading.credentials"
        :element-loading-text="t('tenantIdentity.loading.apiKeys')"
      >
        <div class="cred-drawer-tabs" role="tablist" :aria-label="isEn ? 'User credentials' : '用户凭据与能力'">
          <button
            type="button"
            role="tab"
            class="cred-tab-btn"
            :aria-selected="credDrawerTab === 'apiKeys'"
            @click="credDrawerTab = 'apiKeys'"
          >
            <span>API Keys</span>
            <span class="cred-tab-cnt">{{ apiKeys.length }}</span>
          </button>
          <button
            type="button"
            role="tab"
            class="cred-tab-btn"
            :aria-selected="credDrawerTab === 'secretKeys'"
            @click="credDrawerTab = 'secretKeys'"
          >
            <span>{{ isEn ? 'S3 Keys' : 'S3 密钥' }}</span>
            <span class="cred-tab-cnt">{{ credData?.secretKeys.length ?? 0 }}</span>
          </button>
          <button
            type="button"
            role="tab"
            class="cred-tab-btn"
            :aria-selected="credDrawerTab === 'authTokens'"
            @click="credDrawerTab = 'authTokens'"
          >
            <span>Auth Tokens</span>
            <span class="cred-tab-cnt">{{ credData?.authTokens.length ?? 0 }}</span>
          </button>
          <button
            type="button"
            role="tab"
            class="cred-tab-btn"
            :aria-selected="credDrawerTab === 'capabilities'"
            @click="credDrawerTab = 'capabilities'"
          >
            <span>{{ isEn ? 'Capabilities' : '能力开关' }}</span>
          </button>
        </div>

        <template v-if="credDrawerTab === 'apiKeys'">
        <PageErrorNotice v-if="errors.apiKeys">
          <p>{{ errorMessage(errors.apiKeys) }}</p>
          <el-button text @click="loadApiKeys">{{ t('tenantIdentity.actions.reload') }}</el-button>
        </PageErrorNotice>

        <el-alert
          v-if="!errors.apiKeys && extraPanelKeyCount > 0"
          :title="t('tenantIdentity.descriptions.extraKeysWarning', { count: extraPanelKeyCount })"
          type="warning"
          :closable="false"
          show-icon
          class="api-key-alert"
        />

        <el-alert
          v-if="!errors.apiKeys && apiKeyData && !apiKeyData.canDelete"
          :title="t('tenantIdentity.labels.managedReadOnly')"
          type="info"
          :closable="false"
          show-icon
          class="api-key-alert"
        />

        <div v-if="!errors.apiKeys && apiKeyCreateOpen && canCreateApiKey" class="api-key-create-card">
          <div class="api-key-mode-bar" role="radiogroup" :aria-label="t('tenantIdentity.labels.apiKeyCreateMode')">
            <button
              type="button"
              role="radio"
              class="api-key-mode-btn"
              :class="{ 'is-active': apiKeyCreateMode === 'generate' }"
              :aria-checked="apiKeyCreateMode === 'generate'"
              :disabled="busy"
              @click="apiKeyCreateMode = 'generate'"
            >
              {{ t('tenantIdentity.labels.apiKeyModeGenerate') }}
            </button>
            <button
              type="button"
              role="radio"
              class="api-key-mode-btn"
              :class="{ 'is-active': apiKeyCreateMode === 'upload' }"
              :aria-checked="apiKeyCreateMode === 'upload'"
              :disabled="busy"
              @click="apiKeyCreateMode = 'upload'"
            >
              {{ t('tenantIdentity.labels.apiKeyModeUpload') }}
            </button>
          </div>
          <p v-if="apiKeyCreateMode === 'generate'" class="api-key-create-hint">
            {{ t('tenantIdentity.descriptions.apiKeyGenerateHint') }}
          </p>
          <el-input
            v-else
            v-model="apiKeyPublicPem"
            type="textarea"
            :rows="4"
            class="api-key-pem-input"
            :placeholder="t('tenantIdentity.placeholders.publicKeyPem')"
            :disabled="busy"
          />
          <div class="api-key-create-actions">
            <el-button size="small" :disabled="busy" @click="apiKeyCreateOpen = false">
              {{ t('tenantIdentity.actions.cancel') }}
            </el-button>
            <el-button type="primary" size="small" :loading="busy" @click="submitCreateApiKey">
              {{ t('tenantIdentity.actions.createApiKey') }}
            </el-button>
          </div>
        </div>

        <div v-if="!errors.apiKeys && apiKeys.length" class="api-key-list">
          <article
            v-for="(item, idx) in apiKeys"
            :key="item.fingerprint"
            class="api-key-card"
            :class="{ 'is-current': item.currentInUse }"
          >
            <div class="api-key-card-head">
              <div class="api-key-badges">
                <span
                  class="api-key-status-pill"
                  :class="String(item.lifecycleState || '').toUpperCase() === 'ACTIVE' ? 'is-active' : 'is-inactive'"
                >
                  <span class="api-key-status-dot" aria-hidden="true" />
                  {{ userStatus(item.lifecycleState) }}
                </span>
                <span v-if="item.currentInUse" class="api-key-current-badge">
                  <i class="i-mdi-check-decagram" aria-hidden="true" />
                  {{ t('tenantIdentity.labels.currentInUse') }}
                </span>
              </div>
              <el-button
                v-if="item.deletable"
                type="danger"
                plain
                size="small"
                :disabled="busy || loading.apiKeys"
                @click="deleteApiKey(item)"
              >
                {{ t('tenantIdentity.actions.deleteApiKey') }}
              </el-button>
              <span v-else-if="item.currentInUse" class="api-key-protected-hint">
                <i class="i-mdi-lock-outline" aria-hidden="true" />
                {{ t('tenantIdentity.labels.protectedKey') }}
              </span>
            </div>

            <div class="api-key-fp-row">
              <div class="api-key-fp-main">
                <span class="api-key-fp-tag">{{ t('tenantIdentity.labels.fingerprint') }}</span>
                <code class="api-key-code">{{ item.fingerprint }}</code>
              </div>
              <span class="api-key-copy-wrap">
                <button
                  type="button"
                  class="api-key-copy-btn"
                  :data-copied="apiKeyCopyState[`fp:${item.fingerprint}`]?.status === 'copied' ? '' : undefined"
                  :data-failed="apiKeyCopyState[`fp:${item.fingerprint}`]?.status === 'failed' ? '' : undefined"
                  :aria-label="t('tenantIdentity.actions.copyFingerprint', { fingerprint: item.fingerprint })"
                  @click="copyFingerprint(item.fingerprint)"
                >
                  <i
                    :class="apiKeyCopyState[`fp:${item.fingerprint}`]?.status === 'copied' ? 'i-mdi-check' : 'i-mdi-content-copy'"
                    aria-hidden="true"
                  />
                </button>
                <span
                  class="api-key-copy-tip"
                  :class="{ 'is-visible': !!apiKeyCopyState[`fp:${item.fingerprint}`]?.message }"
                  role="status"
                >
                  {{ apiKeyCopyState[`fp:${item.fingerprint}`]?.message || '' }}
                </span>
              </span>
            </div>

            <div class="api-key-card-foot">
              <span class="api-key-time">
                <i class="i-mdi-clock-outline" aria-hidden="true" />
                {{ formatApiKeyTime(item.timeCreated) }}
              </span>
              <div v-if="item.keyId" class="api-key-id-actions">
                <span class="api-key-copy-wrap">
                  <button
                    type="button"
                    class="api-key-inline-btn"
                    :data-copied="apiKeyCopyState[`id:${item.fingerprint}`]?.status === 'copied' ? '' : undefined"
                    :data-failed="apiKeyCopyState[`id:${item.fingerprint}`]?.status === 'failed' ? '' : undefined"
                    @click="copyKeyId(item.fingerprint, item.keyId)"
                  >
                    <i
                      :class="apiKeyCopyState[`id:${item.fingerprint}`]?.status === 'copied' ? 'i-mdi-check' : 'i-mdi-content-copy'"
                      aria-hidden="true"
                    />
                    <span>{{ t('tenantIdentity.actions.copyKeyId') }}</span>
                  </button>
                  <span
                    class="api-key-copy-tip"
                    :class="{ 'is-visible': !!apiKeyCopyState[`id:${item.fingerprint}`]?.message }"
                    role="status"
                  >
                    {{ apiKeyCopyState[`id:${item.fingerprint}`]?.message || '' }}
                  </span>
                </span>
                <button
                  type="button"
                  class="api-key-inline-btn"
                  :aria-expanded="!!expandedKeyIds[item.fingerprint]"
                  :aria-controls="`api-key-id-panel-${idx}`"
                  @click="toggleKeyIdExpanded(item.fingerprint)"
                >
                  <span>
                    {{ expandedKeyIds[item.fingerprint] ? t('tenantIdentity.actions.collapseKeyId') : t('tenantIdentity.actions.expandKeyId') }}
                  </span>
                  <i
                    class="i-mdi-chevron-down api-key-chevron"
                    :class="{ 'is-open': !!expandedKeyIds[item.fingerprint] }"
                    aria-hidden="true"
                  />
                </button>
              </div>
            </div>

            <div
              v-if="item.keyId && expandedKeyIds[item.fingerprint]"
              :id="`api-key-id-panel-${idx}`"
              class="api-key-id-panel"
            >
              <code class="api-key-id-code">{{ item.keyId }}</code>
            </div>
          </article>
        </div>

        <div v-else-if="!loading.apiKeys && !errors.apiKeys" class="tenant-empty api-key-empty" role="status">
          <div class="empty-icon"><i class="i-mdi-key-off-outline" aria-hidden="true" /></div>
          <h3>{{ t('tenantIdentity.empty.apiKeys') }}</h3>
        </div>
        </template>

        <!-- TAB 2: S3 CUSTOMER SECRET KEYS (AK/SK) -->
        <template v-else-if="credDrawerTab === 'secretKeys'">
          <PageErrorNotice v-if="errors.credentials">
            <p>{{ errorMessage(errors.credentials) }}</p>
            <el-button text @click="loadUserCredentials">{{ t('tenantIdentity.actions.reload') }}</el-button>
          </PageErrorNotice>
          <template v-else>
            <div v-if="credData?.s3Endpoint" class="cred-endpoint-box">
              <span class="cred-endpoint-label">{{ isEn ? 'S3 Compatible Endpoint' : 'S3 兼容接入点 (Rclone / AList)' }}</span>
              <div class="cred-endpoint-row">
                <code>{{ credData.s3Endpoint }}</code>
                <el-button size="small" @click="copy(credData.s3Endpoint)">{{ t('tenantIdentity.actions.copy') }}</el-button>
              </div>
            </div>

            <div v-if="credData?.canManage" class="cred-inline-create">
              <el-input
                v-model="secretKeyName"
                size="small"
                :placeholder="isEn ? 'Key name (e.g. rclone-backup)' : '密钥名称（例如：rclone-backup）'"
                :disabled="busy || (credData?.secretKeys.length ?? 0) >= 2"
              />
              <el-button
                type="primary"
                size="small"
                :loading="busy"
                :disabled="(credData?.secretKeys.length ?? 0) >= 2"
                @click="submitCreateSecretKey"
              >
                {{ isEn ? 'Generate AK/SK' : '生成 S3 密钥' }}
              </el-button>
            </div>
            <p v-if="(credData?.secretKeys.length ?? 0) >= 2" class="secondary cred-limit-note">
              {{ isEn ? 'Limit reached (max 2 Customer Secret Keys per user).' : '已达到单用户上限（最多 2 个 S3 密钥），请先删除旧密钥。' }}
            </p>

            <div v-if="credData?.secretKeys.length" class="api-key-list">
              <article v-for="sk in credData.secretKeys" :key="sk.id" class="api-key-card">
                <div class="api-key-card-head">
                  <div class="api-key-badges">
                    <strong>{{ sk.displayName || '—' }}</strong>
                    <span class="api-key-status-pill is-active">
                      <span class="api-key-status-dot" aria-hidden="true" />
                      {{ sk.lifecycleState }}
                    </span>
                  </div>
                  <el-button
                    v-if="credData.canManage"
                    type="danger"
                    plain
                    size="small"
                    :disabled="busy"
                    @click="handleDeleteSecretKey(sk)"
                  >
                    {{ isEn ? 'Delete' : '删除' }}
                  </el-button>
                </div>
                <div class="api-key-fp-row">
                  <div class="api-key-fp-main">
                    <span class="api-key-fp-tag">Access Key</span>
                    <code class="api-key-code">{{ sk.id }}</code>
                  </div>
                  <el-button size="small" text @click="copy(sk.id)">{{ t('tenantIdentity.actions.copy') }}</el-button>
                </div>
                <div class="api-key-card-foot">
                  <span class="api-key-time">
                    <i class="i-mdi-clock-outline" aria-hidden="true" />
                    {{ formatApiKeyTime(sk.timeCreated) }}
                  </span>
                </div>
              </article>
            </div>
            <div v-else-if="!loading.credentials" class="tenant-empty api-key-empty" role="status">
              <div class="empty-icon"><i class="i-mdi-bucket-outline" aria-hidden="true" /></div>
              <h3>{{ isEn ? 'No S3 Customer Secret Keys' : '暂无 S3 兼容密钥 (AK/SK)' }}</h3>
            </div>
          </template>
        </template>

        <!-- TAB 3: AUTH TOKENS (OCIR / Git) -->
        <template v-else-if="credDrawerTab === 'authTokens'">
          <PageErrorNotice v-if="errors.credentials">
            <p>{{ errorMessage(errors.credentials) }}</p>
            <el-button text @click="loadUserCredentials">{{ t('tenantIdentity.actions.reload') }}</el-button>
          </PageErrorNotice>
          <template v-else>
            <div v-if="credData?.canManage" class="cred-inline-create">
              <el-input
                v-model="authTokenDesc"
                size="small"
                :placeholder="isEn ? 'Description (e.g. docker-ocir)' : '令牌描述（例如：docker-ocir）'"
                :disabled="busy || (credData?.authTokens.length ?? 0) >= 2"
              />
              <el-button
                type="primary"
                size="small"
                :loading="busy"
                :disabled="(credData?.authTokens.length ?? 0) >= 2"
                @click="submitCreateAuthToken"
              >
                {{ isEn ? 'Generate Token' : '生成令牌' }}
              </el-button>
            </div>
            <p v-if="(credData?.authTokens.length ?? 0) >= 2" class="secondary cred-limit-note">
              {{ isEn ? 'Limit reached (max 2 Auth Tokens per user).' : '已达到单用户上限（最多 2 个 Auth Token），请先吊销旧令牌。' }}
            </p>

            <div v-if="credData?.authTokens.length" class="api-key-list">
              <article v-for="tok in credData.authTokens" :key="tok.id" class="api-key-card">
                <div class="api-key-card-head">
                  <div class="api-key-badges">
                    <strong>{{ tok.description || '—' }}</strong>
                    <span class="api-key-status-pill is-active">
                      <span class="api-key-status-dot" aria-hidden="true" />
                      {{ tok.lifecycleState }}
                    </span>
                  </div>
                  <el-button
                    v-if="credData.canManage"
                    type="danger"
                    plain
                    size="small"
                    :disabled="busy"
                    @click="handleDeleteAuthToken(tok)"
                  >
                    {{ isEn ? 'Revoke' : '吊销' }}
                  </el-button>
                </div>
                <div class="api-key-card-foot">
                  <span class="api-key-time">
                    <i class="i-mdi-clock-outline" aria-hidden="true" />
                    {{ formatApiKeyTime(tok.timeCreated) }}
                  </span>
                  <code class="cred-token-id">{{ tok.id }}</code>
                </div>
              </article>
            </div>
            <div v-else-if="!loading.credentials" class="tenant-empty api-key-empty" role="status">
              <div class="empty-icon"><i class="i-mdi-shield-key-outline" aria-hidden="true" /></div>
              <h3>{{ isEn ? 'No Auth Tokens' : '暂无 Auth Token 授权令牌' }}</h3>
            </div>
          </template>
        </template>

        <!-- TAB 4: USER CAPABILITIES -->
        <template v-else>
          <PageErrorNotice v-if="errors.credentials">
            <p>{{ errorMessage(errors.credentials) }}</p>
            <el-button text @click="loadUserCredentials">{{ t('tenantIdentity.actions.reload') }}</el-button>
          </PageErrorNotice>
          <div v-else class="drawer-section-card cred-caps-card">
            <div class="setting-row">
              <div class="setting-copy">
                <strong>{{ isEn ? 'Console Password Login' : '控制台密码登录 (Console Password)' }}</strong>
                <p class="secondary">{{ isEn ? 'Allow signing into the cloud web console with a password.' : '关闭后该用户无法使用账号密码登录云端网页控制台。' }}</p>
              </div>
              <el-switch v-model="capForm.canUseConsolePassword" :disabled="busy || !credData?.canManage" />
            </div>
            <div class="setting-row">
              <div class="setting-copy">
                <strong>{{ isEn ? 'API Signing Keys' : 'API 密钥调用 (API Keys)' }}</strong>
                <p class="secondary">
                  {{ credData?.currentPanelUser
                    ? (isEn ? 'Locked ON for the active panel API user to prevent lockout.' : '当前面板正在使用该用户，已锁定开启以防面板失联。')
                    : (isEn ? 'Allow API signing key authentication for SDK / CLI calls.' : '控制该用户是否允许通过 API Key 调用云端接口。') }}
                </p>
              </div>
              <el-switch v-model="capForm.canUseApiKeys" :disabled="busy || !credData?.canManage || !!credData?.currentPanelUser" />
            </div>
            <div class="setting-row">
              <div class="setting-copy">
                <strong>{{ isEn ? 'Auth Tokens' : '授权令牌 (Auth Tokens)' }}</strong>
                <p class="secondary">{{ isEn ? 'Used for Container Registry (OCIR) and third-party auth.' : '用于容器镜像仓库 (OCIR) 及部分第三方客户端登录认证。' }}</p>
              </div>
              <el-switch v-model="capForm.canUseAuthTokens" :disabled="busy || !credData?.canManage" />
            </div>
            <div class="setting-row">
              <div class="setting-copy">
                <strong>{{ isEn ? 'S3 Customer Secret Keys' : 'S3 兼容密钥 (Customer Secret Keys)' }}</strong>
                <p class="secondary">{{ isEn ? 'Allow S3-compatible Object Storage AK/SK access.' : '允许生成与使用对象存储 S3 兼容 AK/SK 密钥。' }}</p>
              </div>
              <el-switch v-model="capForm.canUseCustomerSecretKeys" :disabled="busy || !credData?.canManage" />
            </div>
            <div class="setting-row">
              <div class="setting-copy">
                <strong>{{ isEn ? 'SMTP Credentials' : '邮件 SMTP 凭据 (SMTP Credentials)' }}</strong>
                <p class="secondary">{{ isEn ? 'Allow generating SMTP credentials for Email Delivery.' : '允许用于邮件发送服务的 SMTP 发信认证。' }}</p>
              </div>
              <el-switch v-model="capForm.canUseSmtpCredentials" :disabled="busy || !credData?.canManage" />
            </div>
            <div v-if="credData?.canManage" class="cred-caps-actions">
              <el-button type="primary" size="small" :loading="busy" @click="submitCapabilities">
                {{ isEn ? 'Save Capabilities' : '保存能力配置' }}
              </el-button>
            </div>
          </div>
        </template>
      </div>
      <template #footer>
        <div class="identity-drawer-footer api-key-drawer-footer">
          <span class="secondary" aria-live="polite">
            <template v-if="credDrawerTab === 'apiKeys'">
              {{ t('tenantIdentity.counts.apiKeys', { count: apiKeys.length }) }}
              <template v-if="apiKeyLimitReached"> · {{ t('tenantIdentity.labels.apiKeyLimitReached') }}</template>
            </template>
            <template v-else-if="credDrawerTab === 'secretKeys'">
              {{ isEn ? `${credData?.secretKeys.length ?? 0} / 2 S3 Keys` : `${credData?.secretKeys.length ?? 0} / 2 个 S3 密钥` }}
            </template>
            <template v-else-if="credDrawerTab === 'authTokens'">
              {{ isEn ? `${credData?.authTokens.length ?? 0} / 2 Auth Tokens` : `${credData?.authTokens.length ?? 0} / 2 个 Auth Token` }}
            </template>
            <template v-else>
              {{ isEn ? 'IAM User Capabilities' : 'IAM 用户能力权限开关' }}
            </template>
          </span>
          <div class="api-key-footer-actions">
            <el-button
              v-if="credDrawerTab === 'apiKeys' && apiKeyData?.canDelete"
              type="primary"
              plain
              :disabled="busy || loading.apiKeys || !canCreateApiKey"
              @click="toggleCreateApiKeyPanel"
            >
              {{ t('tenantIdentity.actions.createApiKey') }}
            </el-button>
            <el-button
              :disabled="busy || loading.apiKeys || loading.credentials"
              @click="credDrawerTab === 'apiKeys' ? loadApiKeys() : loadUserCredentials()"
            >
              {{ t('tenantIdentity.actions.refresh') }}
            </el-button>
            <el-button type="primary" :disabled="busy" @click="handleDrawerClose('apiKeys')">
              {{ t('tenantIdentity.actions.close') }}
            </el-button>
          </div>
        </div>
      </template>
    </el-drawer>

    <!-- One-time S3 Customer Secret Key Result Dialog -->
    <el-dialog
      :model-value="!!createdSecretKey"
      :title="isEn ? 'S3 Customer Secret Key Created' : 'S3 Customer Secret Key 已生成'"
      width="min(560px, calc(100vw - 32px))"
      class="tenant-identity-credentials"
      align-center
      append-to-body
      :close-on-click-modal="false"
      @close="createdSecretKey = null"
    >
      <div v-if="createdSecretKey" class="identity-content credential-panel">
        <el-alert
          :title="isEn ? 'Copy and store this Secret Key now — it will never be shown again.' : 'Secret Key 仅本次展示，服务端不落盘不记录，关闭后无法再次查看。'"
          type="warning"
          :closable="false"
          show-icon
        />
        <el-form label-position="top">
          <el-form-item label="Access Key ID">
            <div class="copy-field">
              <el-input :model-value="createdSecretKey.accessKeyId" readonly />
              <el-button @click="copy(createdSecretKey.accessKeyId)">{{ t('tenantIdentity.actions.copy') }}</el-button>
            </div>
          </el-form-item>
          <el-form-item label="Secret Key">
            <div class="copy-field">
              <el-input :model-value="createdSecretKey.secretKey" readonly />
              <el-button type="primary" @click="copy(createdSecretKey.secretKey)">{{ t('tenantIdentity.actions.copy') }}</el-button>
            </div>
          </el-form-item>
          <el-form-item v-if="createdSecretKey.s3Endpoint" label="S3 Endpoint">
            <div class="copy-field">
              <el-input :model-value="createdSecretKey.s3Endpoint" readonly />
              <el-button @click="copy(createdSecretKey.s3Endpoint)">{{ t('tenantIdentity.actions.copy') }}</el-button>
            </div>
          </el-form-item>
          <el-form-item v-if="createdSecretKey.rcloneConfigSnippet" :label="isEn ? 'Rclone Config Snippet' : 'Rclone 配置片段'">
            <el-input :model-value="createdSecretKey.rcloneConfigSnippet" type="textarea" :rows="6" readonly class="api-key-pem-input" />
          </el-form-item>
        </el-form>
        <div class="form-actions">
          <el-button @click="createdSecretKey = null">{{ t('tenantIdentity.actions.savedClose') }}</el-button>
          <el-button v-if="createdSecretKey.rcloneConfigSnippet" type="primary" @click="copy(createdSecretKey.rcloneConfigSnippet)">
            {{ isEn ? 'Copy Rclone Config' : '复制 Rclone 配置' }}
          </el-button>
        </div>
      </div>
    </el-dialog>

    <!-- One-time Auth Token Result Dialog -->
    <el-dialog
      :model-value="!!createdAuthToken"
      :title="isEn ? 'Auth Token Created' : 'Auth Token 授权令牌已生成'"
      width="min(540px, calc(100vw - 32px))"
      class="tenant-identity-credentials"
      align-center
      append-to-body
      :close-on-click-modal="false"
      @close="createdAuthToken = null"
    >
      <div v-if="createdAuthToken" class="identity-content credential-panel">
        <el-alert
          :title="isEn ? 'Copy this Auth Token immediately — it will never be displayed again.' : 'Auth Token 仅本次明文显示，关闭弹窗后无法找回。'"
          type="warning"
          :closable="false"
          show-icon
        />
        <el-form label-position="top">
          <el-form-item label="Auth Token">
            <div class="copy-field">
              <el-input :model-value="createdAuthToken.token" readonly />
              <el-button type="primary" @click="copy(createdAuthToken.token)">{{ t('tenantIdentity.actions.copy') }}</el-button>
            </div>
          </el-form-item>
          <el-form-item v-if="createdAuthToken.ocirHost" :label="isEn ? 'Docker OCIR Login Hint' : 'Docker OCIR 登录参考命令'">
            <div class="copy-field">
              <el-input
                :model-value="`docker login ${createdAuthToken.ocirHost} -u '${createdAuthToken.objectStorageNamespace || '<namespace>'}/${displayUsername(apiKeyUser?.username)}'`"
                readonly
              />
              <el-button @click="copy(`docker login ${createdAuthToken.ocirHost} -u '${createdAuthToken.objectStorageNamespace || '<namespace>'}/${displayUsername(apiKeyUser?.username)}'`)">
                {{ t('tenantIdentity.actions.copy') }}
              </el-button>
            </div>
          </el-form-item>
        </el-form>
        <div class="form-actions">
          <el-button type="primary" @click="createdAuthToken = null">{{ t('tenantIdentity.actions.savedClose') }}</el-button>
        </div>
      </div>
    </el-dialog>

    <el-dialog
      :model-value="!!createdApiKeyResult"
      :title="t('tenantIdentity.actions.createApiKey')"
      width="min(560px, calc(100vw - 32px))"
      class="tenant-identity-credentials"
      align-center
      append-to-body
      :close-on-click-modal="false"
      @close="createdApiKeyResult = null"
    >
      <div v-if="createdApiKeyResult" class="identity-content credential-panel">
        <el-alert
          :title="createdApiKeyResult.generated ? t('tenantIdentity.descriptions.apiKeyPrivateKeyOnce') : t('tenantIdentity.descriptions.apiKeyUploadDone')"
          :type="createdApiKeyResult.generated ? 'warning' : 'success'"
          :closable="false"
          show-icon
        />
        <el-form label-position="top">
          <el-form-item v-if="createdApiKeyResult.fingerprint" :label="t('tenantIdentity.labels.fingerprint')">
            <div class="copy-field">
              <el-input :model-value="createdApiKeyResult.fingerprint" readonly />
              <el-button @click="copy(createdApiKeyResult.fingerprint)">{{ t('tenantIdentity.actions.copy') }}</el-button>
            </div>
          </el-form-item>
          <el-form-item v-if="createdApiKeyResult.privateKeyPem" :label="t('tenantIdentity.labels.privateKeyPem')">
            <div class="api-key-secret-actions">
              <el-button type="primary" @click="downloadCreatedPrivateKey">
                {{ t('tenantIdentity.actions.downloadPrivateKey') }}
              </el-button>
              <el-button @click="copy(createdApiKeyResult.privateKeyPem)">
                {{ t('tenantIdentity.actions.copyPrivateKey') }}
              </el-button>
            </div>
          </el-form-item>
          <el-form-item v-if="createdApiKeyResult.ociConfigSnippet" :label="t('tenantIdentity.labels.ociConfigPreview')">
            <el-input
              :model-value="createdApiKeyResult.ociConfigSnippet"
              type="textarea"
              :rows="6"
              readonly
              class="api-key-pem-input"
            />
          </el-form-item>
        </el-form>
        <div class="form-actions">
          <el-button @click="createdApiKeyResult = null">{{ t('tenantIdentity.actions.savedClose') }}</el-button>
          <el-button
            v-if="createdApiKeyResult.ociConfigSnippet"
            type="primary"
            @click="copy(createdApiKeyResult.ociConfigSnippet)"
          >
            {{ t('tenantIdentity.actions.copyOciConfig') }}
          </el-button>
        </div>
      </div>
    </el-dialog>

    <el-dialog
      :model-value="!!credentials"
      :title="t('tenantIdentity.actions.saveCredentials')"
      width="min(520px, calc(100vw - 32px))"
      class="tenant-identity-credentials"
      align-center
      append-to-body
      :close-on-click-modal="false"
      @close="credentials = null"
    >
      <div v-if="credentials" class="identity-content credential-panel">
        <el-alert :title="t('tenantIdentity.descriptions.credentials')" type="warning" :closable="false" show-icon />
        <el-form label-position="top">
          <el-form-item :label="t('tenantIdentity.labels.username')">
            <div class="copy-field">
              <el-input :model-value="credentials.username" readonly />
              <el-button @click="copy(credentials.username)">{{ t('tenantIdentity.actions.copy') }}</el-button>
            </div>
          </el-form-item>
          <el-form-item v-if="credentials.email" :label="t('tenantIdentity.labels.email')">
            <el-input :model-value="credentials.email" readonly />
          </el-form-item>
          <el-form-item v-if="credentials.group" :label="t('tenantIdentity.labels.userGroup')">
            <el-input :model-value="credentials.group" readonly />
          </el-form-item>
          <el-form-item :label="t('tenantIdentity.labels.temporaryPassword')">
            <div class="copy-field">
              <el-input :model-value="credentials.password" readonly />
              <el-button @click="copy(credentials.password)">{{ t('tenantIdentity.actions.copy') }}</el-button>
            </div>
          </el-form-item>
          <p v-if="credentials.resetTime" class="secondary">{{ t('tenantIdentity.labels.resetTime', { time: credentials.resetTime }) }}</p>
        </el-form>
        <div class="form-actions">
          <el-button @click="credentials = null">{{ t('tenantIdentity.actions.savedClose') }}</el-button>
          <el-button type="primary" @click="copyCredentials">{{ t('tenantIdentity.actions.copyAllCredentials') }}</el-button>
        </div>
      </div>
    </el-dialog>
  </div>
</template>

<style scoped>
.identity-workspace {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-width: 0;
  min-height: 0;
  color: var(--text-primary);
  font-family: var(--sans);
  font-size: var(--font-size-body);
}

.identity-card {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-width: 0;
  min-height: 0;
}

.identity-tab-pane {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-width: 0;
  min-height: 0;
}

.identity-toolbar {
  border-bottom: 1px solid var(--border);
  gap: 12px 16px;
}

.identity-toolbar-lead {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px 12px;
  min-width: 0;
  flex: 1 1 420px;
}

.tenant-context {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  max-width: 240px;
  min-height: 36px;
  padding: 0 12px;
  border-radius: var(--r-pill);
  background: var(--bg-card-subtle);
  border: 1px solid var(--border);
  color: var(--text-primary);
  font-size: var(--font-size-secondary);
  font-weight: 500;
}

.context-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--brand);
  flex-shrink: 0;
}

.context-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.identity-tab-bar {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
  padding: 3px;
  background: var(--bg-search);
  border: 1px solid var(--border);
  border-radius: var(--r-pill);
}

.identity-tab-btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 28px;
  padding: 0 12px;
  border: 0;
  border-radius: var(--r-pill);
  background: transparent;
  color: var(--text-secondary);
  font: inherit;
  font-size: var(--font-size-secondary);
  font-weight: 500;
  cursor: pointer;
  white-space: nowrap;
  transition: color 160ms ease, background-color 160ms ease, box-shadow 160ms ease;
}

.identity-tab-btn i {
  font-size: 15px;
}

.identity-tab-btn:hover:not(:disabled) {
  color: var(--text-primary);
}

.identity-tab-btn.is-active {
  background: var(--bg-card);
  color: var(--brand);
  font-weight: 600;
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.06);
}

.identity-search {
  max-width: 260px;
  flex: 1 1 180px;
}

.identity-notice-wrap {
  padding: 12px 20px 0;
}

.identity-notice-wrap-inline {
  margin-bottom: 16px;
}

.identity-loading-state {
  position: relative;
  display: grid;
  place-items: center;
  flex: 1;
  width: 100%;
  min-height: 280px;
  padding: 24px;
}

.identity-table-stage {
  min-height: 240px;
}

.identity-subpanel {
  padding: 0 20px;
}

.identity-subpanel:empty {
  display: none;
}

.identity-actions-col {
  min-width: 224px;
  width: 224px;
}

.identity-cell-text,
.identity-email-text {
  display: block;
  max-width: 280px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.user-name {
  display: block;
  max-width: 220px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-weight: 600;
  color: var(--text-primary);
}

.table-actions {
  display: inline-flex;
  align-items: center;
  flex-wrap: nowrap;
  gap: 12px;
  white-space: nowrap;
}

.table-actions :deep(.el-button + .el-button) {
  margin-left: 0;
}

.table-actions :deep(.el-button.is-link) {
  min-height: 0;
  height: auto;
  padding: 2px 4px;
  border-radius: var(--r-xs);
  font-weight: 500;
  white-space: nowrap;
  flex-shrink: 0;
}

.table-actions :deep(.el-button > span) {
  white-space: nowrap;
  overflow-wrap: normal;
  word-break: keep-all;
}

.identity-card-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 14px 20px;
  border-top: 1px solid var(--border);
  background: var(--bg-card);
}

.identity-mfa-stage {
  padding: 20px;
  overflow-y: auto;
  flex: 1;
  min-height: 280px;
}

.identity-stage-desc {
  margin: 0 0 16px;
  color: var(--text-secondary);
  font-size: var(--font-size-secondary);
}

.notification-form {
  display: flex;
  gap: 12px;
  align-items: center;
  flex-wrap: wrap;
  padding: 16px 18px;
  margin-top: 16px;
  margin-bottom: 12px;
  background: var(--bg-card-subtle);
  border: 1px solid var(--border);
  border-radius: var(--r-card);
}

.notification-form .el-form-item {
  flex: 1;
  min-width: 220px;
  margin-bottom: 0;
}

.notification-form .actions {
  display: flex;
  gap: 8px;
  padding-top: 25px;
}

.factor-list {
  background: var(--bg-card);
  border: 1px solid var(--border);
  border-radius: var(--r-card);
  overflow: hidden;
}

.factor-row,
.policy-row,
.setting-row,
.form-actions {
  display: flex;
  align-items: center;
}

.factor-row {
  gap: 16px;
  padding: 18px 20px;
}

.factor-row + .factor-row,
.policy-row + .policy-row {
  border-top: 1px solid var(--border);
}

.factor-icon {
  width: 40px;
  height: 40px;
  border-radius: var(--r-sm);
  background: var(--brand-subtle);
  color: var(--brand);
  display: grid;
  place-items: center;
  font-size: 20px;
  flex-shrink: 0;
}

.factor-label {
  flex: 1;
  min-width: 0;
  overflow-wrap: anywhere;
}

.factor-label strong,
.setting-row strong {
  font-size: var(--font-size-body);
  font-weight: 500;
}

.factor-label p,
.setting-row p {
  margin-top: 4px;
}

.form-actions {
  justify-content: flex-end;
  flex-wrap: wrap;
  gap: 10px;
  padding-top: 20px;
  margin-top: 18px;
  border-top: 1px solid var(--border);
}

.form-actions.spread {
  justify-content: space-between;
}

.form-actions .actions {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

.secondary,
.field-hint {
  color: var(--text-secondary);
  font-size: var(--font-size-secondary);
  line-height: 1.6;
  margin: 0;
}

.field-hint {
  margin-top: 8px;
}

.copy-field {
  display: flex;
  gap: 8px;
  width: 100%;
}

.copy-field .el-input {
  min-width: 0;
}

:global(.tenant-identity-credentials),
:global(.identity-drawer) {
  font-family: var(--sans);
  font-size: var(--font-size-body);
  color: var(--text-primary);
}

:global(.tenant-identity-credentials .el-dialog__title) {
  font-size: var(--font-size-dialog-title);
  font-weight: 600;
  color: var(--text-primary);
}

:global(.identity-drawer) {
  --el-drawer-bg-color: var(--bg-card);
  background: var(--bg-card);
}

:global(.identity-drawer .el-drawer__header) {
  margin: 0;
  padding: 18px 20px;
  border-bottom: 1px solid var(--border);
  color: var(--text-primary);
  align-items: flex-start;
  gap: 12px;
}

:global(.identity-drawer .el-drawer__close-btn) {
  width: 36px;
  height: 36px;
  border-radius: var(--r-pill);
  color: var(--text-secondary);
  flex-shrink: 0;
  transition: background-color 180ms ease, color 180ms ease;
}

:global(.identity-drawer .el-drawer__close-btn:is(:hover, :focus-visible)) {
  color: var(--brand);
  background: var(--bg-hover);
}

:global(.identity-drawer .el-drawer__body) {
  min-height: 0;
  padding: 20px;
  overflow-y: auto;
  overscroll-behavior: contain;
  scrollbar-gutter: stable;
  background: var(--bg-card);
}

:global(.identity-drawer .el-drawer__footer) {
  padding: 0;
  border-top: 1px solid var(--border);
  background: var(--bg-card);
}

:global(.tenant-identity-confirm) {
  font-family: var(--sans);
  --el-messagebox-title-color: var(--text-primary);
  --el-messagebox-content-color: var(--text-primary);
  --el-messagebox-font-size: var(--font-size-dialog-title);
  --el-messagebox-content-font-size: var(--font-size-body);
}

:global(.tenant-identity-confirm .el-message-box__title) {
  font-weight: 600;
}

:global(.tenant-identity-select.el-popper) {
  font-family: var(--sans);
  font-size: var(--font-size-body);
}

:is(.identity-drawer-body, .identity-drawer-footer) :deep(.el-button),
.identity-drawer-body :deep(.el-input__inner),
.identity-drawer-body :deep(.el-select__wrapper),
.identity-drawer-body :deep(.el-form-item__label),
.identity-drawer-body :deep(.el-checkbox__label) {
  font-size: var(--font-size-body);
  font-family: var(--sans);
}

:is(.identity-drawer-body, .identity-drawer-footer) :deep(.el-button) {
  max-width: 100%;
  border-radius: var(--r-btn);
  line-height: 1.4;
  white-space: normal;
  transition: transform 180ms ease, background-color 180ms ease, border-color 180ms ease;
}

:is(.identity-drawer-body, .identity-drawer-footer) :deep(.el-button:not(.is-link)) {
  min-height: 32px;
  height: auto;
  padding: 5px 13px;
  font-size: var(--font-size-secondary);
  font-weight: 500;
}

.identity-drawer-footer :deep(.el-button + .el-button) {
  margin-left: 0;
}

.identity-drawer-footer :deep(.el-button--primary:not(.is-link)) {
  border-radius: var(--r-pill);
  padding-inline: 15px;
}

.identity-drawer-body :deep(.el-input__wrapper),
.identity-drawer-body :deep(.el-select__wrapper) {
  border-radius: var(--r-sm);
  min-height: 40px;
}

.identity-drawer-body :deep(.el-input),
.identity-drawer-body :deep(.el-select) {
  width: 100%;
  --el-input-bg-color: var(--bg-card);
  --el-fill-color-blank: var(--bg-card);
  --el-border-color: var(--border);
  --el-border-color-hover: var(--border-strong);
}

.identity-drawer-body :deep(.el-form-item__label) {
  color: var(--text-primary);
  font-weight: 500;
}

.identity-drawer-body :deep(.el-switch) {
  --el-switch-on-color: var(--brand);
  --el-switch-off-color: var(--border-strong);
  flex-shrink: 0;
}

.identity-drawer-header {
  display: flex;
  align-items: center;
  gap: 12px;
  min-width: 0;
}

.identity-drawer-icon {
  width: 38px;
  height: 38px;
  border-radius: 10px;
  background: var(--brand-subtle);
  color: var(--brand);
  display: grid;
  place-items: center;
  font-size: 20px;
  flex-shrink: 0;
}

.identity-drawer-heading {
  min-width: 0;
}

.identity-drawer-title {
  margin: 0;
  font-size: var(--font-size-dialog-title);
  font-weight: 600;
  line-height: 1.35;
  color: var(--text-primary);
}

.identity-drawer-subtitle {
  margin: 2px 0 0;
  font-size: var(--font-size-secondary);
  color: var(--text-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.identity-drawer-body {
  display: flex;
  flex-direction: column;
  gap: 16px;
  color: var(--text-primary);
  font-family: var(--sans);
  font-size: var(--font-size-body);
}

.drawer-intro-banner {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 12px 14px;
  border-radius: var(--r-sm);
  background: var(--brand-subtle);
  border: 1px solid color-mix(in srgb, var(--brand) 22%, var(--border));
  color: var(--text-primary);
  font-size: var(--font-size-secondary);
  line-height: 1.55;
}

.drawer-intro-banner i {
  font-size: 18px;
  color: var(--brand);
  flex-shrink: 0;
  margin-top: 2px;
}

.drawer-intro-banner p {
  margin: 0;
}

.drawer-section-card {
  background: var(--bg-card-subtle);
  border: 1px solid var(--border);
  border-radius: var(--r-card);
  padding: 16px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.drawer-section-label {
  font-size: var(--font-size-caption);
  font-weight: 600;
  letter-spacing: .04em;
  color: var(--text-secondary);
}

.drawer-form {
  position: relative;
}

.drawer-last-item {
  margin-bottom: 0;
}

.drawer-hidden-submit {
  position: absolute;
  width: 0;
  height: 0;
  padding: 0;
  border: 0;
  opacity: 0;
  pointer-events: none;
}

.drawer-toggle-strip {
  background: var(--bg-card);
  border: 1px solid var(--border);
  border-radius: var(--r-sm);
  padding: 8px 12px;
  margin-bottom: 16px;
}

.drawer-toggle-strip :deep(.el-checkbox) {
  margin-bottom: 0;
  min-height: 24px;
}

.policy-days-input {
  width: 100%;
  max-width: 220px;
  --el-component-size: 40px;
  --el-fill-color-light: var(--bg-card-subtle);
  --el-border-color: var(--border);
}

.policy-days-input :deep(.el-input__wrapper) {
  min-height: 40px;
}

.policy-days-input :deep(.el-input-number__decrease),
.policy-days-input :deep(.el-input-number__increase) {
  background: var(--bg-card-subtle);
  color: var(--text-primary);
  border-color: var(--border);
}

.policy-days-input :deep(.el-input-number__decrease:hover),
.policy-days-input :deep(.el-input-number__increase:hover) {
  color: var(--brand);
}

.identity-drawer-footer {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 10px;
  padding: 14px 20px;
}

.setting-row {
  justify-content: space-between;
  gap: 16px;
  padding: 2px 0;
}

.setting-copy {
  min-width: 0;
}

.policy-expiry-field {
  margin-top: 16px;
  padding-top: 16px;
  border-top: 1px solid var(--border);
}

.policy-list {
  background: var(--bg-card);
  border: 1px solid var(--border);
  border-radius: var(--r-sm);
  overflow: hidden;
}

.policy-row {
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px 12px;
  padding: 12px 14px;
  font-size: var(--font-size-body);
}

.policy-name {
  font-weight: 500;
  color: var(--text-primary);
  overflow-wrap: anywhere;
}

.policy-badge {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  max-width: 100%;
  border-radius: var(--r-pill);
  padding: 3px 10px;
  font-size: var(--font-size-caption);
  font-weight: 500;
}

.policy-badge.is-expiring {
  background: var(--brand-subtle);
  color: var(--brand);
}

.policy-badge.is-permanent {
  background: var(--bg-hover);
  color: var(--text-secondary);
}

.api-key-alert {
  border-radius: var(--r-sm);
}

.api-key-create-card {
  background: var(--bg-card-subtle);
  border: 1px solid var(--border);
  border-radius: var(--r-card);
  padding: 12px 14px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.api-key-mode-bar {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 6px;
}

.api-key-mode-btn {
  min-block-size: 32px;
  padding: 4px 10px;
  border-radius: var(--r-sm);
  border: 1px solid var(--border);
  background: var(--bg-card);
  color: var(--text-secondary);
  font: inherit;
  font-size: 12.5px;
  font-weight: 500;
  cursor: pointer;
}

.api-key-mode-btn.is-active {
  border-color: var(--brand);
  color: var(--brand);
  background: var(--brand-subtle);
  font-weight: 600;
}

.api-key-create-hint {
  margin: 0;
  font-size: var(--font-size-caption);
  color: var(--text-secondary);
  line-height: 1.5;
}

.api-key-pem-input :deep(textarea) {
  font-family: var(--mono, ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace);
  font-size: 12px;
  line-height: 1.45;
}

.api-key-create-actions,
.api-key-secret-actions {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  flex-wrap: wrap;
  gap: 8px;
}

.api-key-secret-actions {
  justify-content: flex-start;
  width: 100%;
}

.api-key-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.api-key-card {
  position: relative;
  background: var(--bg-card);
  border: 1px solid var(--border);
  border-radius: var(--r-card);
  padding: 12px 14px;
  display: flex;
  flex-direction: column;
  gap: 10px;
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.03);
}

.api-key-card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 6px 10px;
}

.api-key-badges {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.api-key-status-pill {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 8px;
  border-radius: var(--r-pill);
  font-size: var(--font-size-caption);
  font-weight: 500;
  background: var(--bg-card-subtle);
  color: var(--text-secondary);
}

.api-key-status-pill.is-active {
  color: var(--text-primary);
}

.api-key-status-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--text-muted, #94a3b8);
}

.api-key-status-pill.is-active .api-key-status-dot {
  background: var(--success, #16a34a);
}

.api-key-current-badge {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px 8px;
  border-radius: var(--r-pill);
  background: color-mix(in srgb, var(--success, #16a34a) 12%, transparent);
  color: var(--success, #15803d);
  font-size: var(--font-size-caption);
  font-weight: 600;
}

.api-key-protected-hint {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: var(--font-size-caption);
  color: var(--text-secondary);
}

.api-key-fp-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 7px 8px 7px 10px;
  border-radius: var(--r-sm);
  background: var(--bg-card-subtle);
  border: 1px solid var(--border);
}

.api-key-fp-main {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.api-key-fp-tag {
  font-size: 11px;
  font-weight: 500;
  color: var(--text-secondary);
  line-height: 1.2;
}

.api-key-code,
.api-key-id-code {
  font-family: var(--mono, ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace);
  font-size: 12.5px;
  line-height: 1.45;
  color: var(--text-primary);
  word-break: break-all;
}

.api-key-id-code {
  font-size: 11.5px;
  color: var(--text-secondary);
}

.api-key-copy-wrap {
  position: relative;
  display: inline-flex;
  align-items: center;
  flex-shrink: 0;
}

.api-key-copy-btn {
  display: inline-grid;
  place-items: center;
  min-inline-size: 28px;
  min-block-size: 28px;
  padding: 4px;
  border-radius: var(--r-xs);
  border: 1px solid var(--border);
  background: var(--bg-card);
  color: var(--text-secondary);
  cursor: pointer;
  transition: color 150ms ease, background-color 150ms ease, border-color 150ms ease;
}

.api-key-copy-btn:hover,
.api-key-copy-btn:focus-visible {
  color: var(--brand);
  border-color: var(--brand);
  background: var(--bg-hover);
}

.api-key-copy-btn[data-copied],
.api-key-inline-btn[data-copied] {
  color: var(--success, #15803d);
  border-color: color-mix(in srgb, var(--success, #16a34a) 50%, var(--border));
}

.api-key-copy-btn[data-failed],
.api-key-inline-btn[data-failed] {
  color: var(--danger, #dc2626);
  border-color: color-mix(in srgb, var(--danger, #dc2626) 50%, var(--border));
}

.api-key-copy-tip {
  position: absolute;
  inset-block-end: calc(100% + 6px);
  inset-inline-end: 0;
  padding: 3px 8px;
  border-radius: var(--r-xs);
  background: var(--text-primary);
  color: var(--bg-card);
  font-size: 11px;
  white-space: nowrap;
  pointer-events: none;
  opacity: 0;
  transition: opacity 150ms ease;
  z-index: 2;
}

.api-key-copy-tip.is-visible {
  opacity: 1;
}

.api-key-card-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 6px 10px;
  padding-top: 2px;
}

.api-key-time {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: var(--font-size-caption);
  color: var(--text-secondary);
}

.api-key-id-actions {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.api-key-inline-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  min-block-size: 26px;
  padding: 2px 8px;
  border-radius: var(--r-xs);
  border: 1px solid var(--border);
  background: var(--bg-card-subtle);
  color: var(--text-secondary);
  font-family: inherit;
  font-size: 12px;
  font-weight: 500;
  line-height: 1.3;
  cursor: pointer;
  transition: color 150ms ease, background-color 150ms ease, border-color 150ms ease;
}

.api-key-inline-btn:hover,
.api-key-inline-btn:focus-visible {
  color: var(--brand);
  border-color: color-mix(in srgb, var(--brand) 45%, var(--border));
  background: var(--bg-hover);
}

.api-key-chevron {
  font-size: 15px;
  transition: transform 150ms ease;
}

.api-key-chevron.is-open {
  transform: rotate(180deg);
}

.api-key-id-panel {
  padding: 8px 10px;
  border-radius: var(--r-sm);
  background: var(--bg-card-subtle);
  border: 1px dashed var(--border);
}

.api-key-empty {
  padding: 32px 16px;
}

.api-key-drawer-footer {
  justify-content: space-between;
}

.api-key-footer-actions {
  display: inline-flex;
  align-items: center;
  gap: 10px;
}

.credential-panel :deep(.el-alert) {
  margin-bottom: 18px;
  border-radius: var(--r-sm);
}

.credential-panel :deep(.el-input__inner) {
  font-family: var(--sans);
  color: var(--text-primary);
}

.identity-panel-enter-active {
  transition: opacity 200ms ease, transform 260ms cubic-bezier(.2, .8, .2, 1);
}

.identity-panel-leave-active {
  transition: opacity 110ms ease, transform 110ms ease;
}

.identity-panel-enter-from {
  opacity: 0;
  transform: translateY(7px);
}

.identity-panel-leave-to {
  opacity: 0;
  transform: translateY(-3px);
}

@media (max-width: 760px) {
  .identity-toolbar-lead {
    flex-basis: 100%;
  }

  .tenant-context {
    max-width: 100%;
  }

  .identity-tab-bar {
    width: 100%;
    overflow-x: auto;
  }

  .identity-tab-btn {
    min-block-size: var(--mobile-btn-h, 34px);
    flex: 1 0 auto;
    justify-content: center;
  }

  .identity-search {
    max-width: none;
    flex-basis: 100%;
  }

  .identity-notice-wrap,
  .identity-subpanel,
  .identity-mfa-stage {
    padding-inline: 12px;
  }

  .identity-card-footer {
    padding: 12px;
  }

  .identity-mobile-list {
    padding: 0;
  }

  .identity-mobile-list :deep(.el-button) {
    min-block-size: var(--mobile-btn-h, 34px);
    margin-left: 0;
  }

  .notification-form {
    padding: 14px;
  }

  .notification-form .el-form-item {
    min-width: 0;
    flex-basis: 100%;
  }

  .notification-form .actions {
    width: 100%;
    justify-content: flex-end;
    padding-top: 4px;
  }

  .form-actions.spread {
    flex-direction: column;
    align-items: stretch;
  }

  .form-actions.spread > :deep(.el-button) {
    width: 100%;
  }

  .form-actions.spread .actions {
    width: 100%;
    display: grid;
    grid-template-columns: 1fr 1fr;
  }

  :global(.identity-drawer .el-drawer__header) {
    padding: 16px 16px 14px;
  }

  :global(.identity-drawer .el-drawer__close-btn) {
    width: var(--mobile-icon-btn, 34px);
    height: var(--mobile-icon-btn, 34px);
  }

  :global(.identity-drawer .el-drawer__body) {
    padding: 16px;
  }

  .drawer-section-card {
    padding: 14px;
  }

  .drawer-toggle-strip {
    min-height: 36px;
    display: flex;
    align-items: center;
  }

  .policy-days-input {
    max-width: none;
    width: 100%;
    --el-component-size: 36px;
  }

  .policy-days-input :deep(.el-input__wrapper) {
    min-height: var(--mobile-input-h, 36px);
  }

  .identity-drawer-footer {
    display: grid;
    grid-template-columns: 1fr 1fr;
    gap: 8px;
    padding: 10px 14px calc(10px + env(safe-area-inset-bottom));
  }

  .api-key-drawer-footer {
    display: flex;
    flex-direction: column;
    align-items: stretch;
    gap: 8px;
  }

  .api-key-footer-actions {
    display: grid;
    grid-template-columns: 1fr 1fr;
    gap: 8px;
  }

  .identity-drawer-footer :deep(.el-button) {
    width: 100%;
    min-block-size: var(--mobile-btn-footer-h, 36px);
    margin-left: 0;
  }
}

.identity-policy-audit-stage {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-height: 280px;
  gap: 14px;
  padding: 16px 18px 20px;
}

.policy-audit-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.policy-audit-metrics,
.policy-risk-filters {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.policy-metric-chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 4px 10px;
  border-radius: 4px;
  border: 1px solid var(--rw-border, var(--border-subtle, #e2e8f0));
  background: var(--rw-banner, var(--bg-subtle, #f8fafc));
  color: var(--text-secondary);
  font-size: 12.5px;
}

.policy-metric-chip.is-high strong {
  color: var(--rw-danger, #b3261e);
}

.policy-metric-chip.is-med strong {
  color: var(--rw-warn, #9a5b00);
}

.policy-metric-chip.is-safe strong {
  color: var(--rw-ok, #246b5a);
}

.policy-filter-btn {
  height: 28px;
  padding: 0 11px;
  border-radius: 4px;
  border: 1px solid var(--rw-border, var(--border-subtle, #d1d5db));
  background: transparent;
  color: var(--text-secondary);
  font: inherit;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}

.policy-filter-btn.is-active {
  border-color: var(--rw-pine-border, var(--accent, #00688c));
  background: var(--rw-pine-bg, rgba(0, 104, 140, 0.08));
  color: var(--rw-pine, var(--accent, #00688c));
}

.policy-audit-list {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.policy-audit-card {
  border: 1px solid var(--rw-border, var(--border-subtle, #e2e8f0));
  border-radius: 4px;
  padding: 14px 16px;
  background: var(--rw-surface, var(--bg-card, #fff));
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.policy-audit-card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}

.policy-audit-title-row {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.policy-risk-badge {
  display: inline-flex;
  align-items: center;
  padding: 1px 7px;
  border-radius: 3px;
  font-size: 11px;
  font-weight: 600;
}

.policy-risk-badge.is-high {
  background: var(--rw-danger-bg, rgba(179, 38, 30, 0.1));
  color: var(--rw-danger, #b3261e);
}

.policy-risk-badge.is-medium {
  background: var(--rw-warn-bg, rgba(154, 91, 0, 0.1));
  color: var(--rw-warn, #9a5b00);
}

.policy-risk-badge.is-low {
  background: var(--rw-surface-subtle, rgba(100, 116, 139, 0.1));
  color: var(--rw-text-muted, #475569);
}

.policy-comp-tag {
  padding: 1px 7px;
  border-radius: 3px;
  font-size: 11px;
  background: var(--rw-surface-subtle, var(--bg-subtle, #f1f5f9));
  color: var(--text-secondary);
}

.policy-audit-desc {
  margin: 0;
  font-size: 12.5px;
}

.policy-stmt-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.policy-stmt-item {
  padding: 7px 11px;
  border-radius: 4px;
  background: var(--rw-banner, var(--bg-subtle, #f8fafc));
  border: 1px solid var(--rw-divider, var(--border-subtle, #e2e8f0));
  font-size: 12px;
  word-break: break-word;
}

.policy-stmt-item.is-high {
  background: var(--rw-danger-bg, rgba(179, 38, 30, 0.05));
  color: var(--rw-danger, #991b1b);
}

.policy-stmt-item.is-medium {
  background: var(--rw-warn-bg, rgba(154, 91, 0, 0.05));
  color: var(--rw-warn, #9a5b00);
}

.cred-drawer-tabs {
  display: flex;
  align-items: stretch;
  gap: 4px;
  overflow-x: auto;
  border-bottom: 1px solid var(--border-subtle, #e2e8f0);
  margin-bottom: 4px;
}

.cred-tab-btn {
  position: relative;
  flex: none;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 8px 10px;
  border: 0;
  background: transparent;
  color: var(--text-secondary);
  font: inherit;
  font-size: 13px;
  font-weight: 600;
  white-space: nowrap;
  cursor: pointer;
}

.cred-tab-btn[aria-selected='true'] {
  color: var(--accent, #0f766e);
}

.cred-tab-btn[aria-selected='true']::after {
  content: '';
  position: absolute;
  inset: auto 0 0 0;
  border-block-end: 2.5px solid var(--accent, #0f766e);
}

.cred-tab-cnt {
  padding: 0 6px;
  border-radius: 999px;
  background: var(--bg-subtle, #f1f5f9);
  font-size: 11px;
}

.cred-endpoint-box {
  padding: 10px 12px;
  border-radius: 8px;
  border: 1px solid var(--border-subtle, #e2e8f0);
  background: var(--bg-subtle, #f8fafc);
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.cred-endpoint-label {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--text-secondary);
}

.cred-endpoint-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.cred-endpoint-row code {
  font-size: 12px;
  word-break: break-all;
}

.cred-inline-create {
  display: flex;
  align-items: center;
  gap: 8px;
}

.cred-limit-note {
  margin: 0;
  font-size: 12px;
}

.cred-token-id {
  font-size: 11px;
  color: var(--text-secondary);
  word-break: break-all;
}

.cred-caps-card {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.cred-caps-actions {
  display: flex;
  justify-content: flex-end;
  padding-top: 4px;
}

@media (prefers-reduced-motion: reduce) {
  .identity-panel-enter-active,
  .identity-panel-leave-active,
  .identity-tab-btn,
  .api-key-copy-btn,
  .api-key-inline-btn,
  .api-key-chevron,
  .api-key-copy-tip,
  :is(.identity-drawer-footer, .identity-drawer-body) :deep(.el-button),
  :global(.identity-drawer .el-drawer__close-btn) {
    transition: none;
  }
}
</style>
