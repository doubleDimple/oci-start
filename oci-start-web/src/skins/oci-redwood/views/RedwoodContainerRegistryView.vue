<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  createOciContainerRepository,
  deleteOciContainerImage,
  deleteOciContainerRepository,
  getOciContainerImageDetail,
  getOciContainerRegistryOverview,
  listOciContainerImages,
  updateOciContainerRegistryConfig,
  updateOciContainerRepository,
  type OciContainerImageDetail,
  type OciContainerImageItem,
  type OciContainerRegistryOverview,
  type OciContainerRepositoryItem,
} from '@/api/ociContainerRegistry'
import RedwoodCopyValue from '../components/RedwoodCopyValue.vue'
import { accountDisplayName, useRedwoodScopeStore } from '../stores/useRedwoodScope'

const { t, locale } = useI18n()
const route = useRoute()
const router = useRouter()
const scope = useRedwoodScopeStore()
const isEn = computed(() => locale.value === 'en')

const tenantId = computed(() => {
  if (scope.effectiveTenantId) return scope.effectiveTenantId
  const q = typeof route.query.tenantId === 'string' ? route.query.tenantId.trim() : ''
  return q
})

const activeAccountLabel = computed(() => {
  if (scope.activeAccount) return accountDisplayName(scope.activeAccount)
  return tenantId.value ? `#${tenantId.value}` : ''
})

const loading = ref(false)
const errorMsg = ref('')
const overview = ref<OciContainerRegistryOverview | null>(null)
const repoKeyword = ref('')
const visibilityFilter = ref<'all' | 'private' | 'public'>('all')
const selectedRepo = ref<OciContainerRepositoryItem | null>(null)

const imagesLoading = ref(false)
const imagesError = ref('')
const images = ref<OciContainerImageItem[]>([])
const imageKeyword = ref('')

const configSaving = ref(false)
const createDrawerOpen = ref(false)
const creatingRepo = ref(false)
const createForm = ref({
  displayName: '',
  isPublic: false,
  isImmutable: false,
  readmeContent: '',
})

const guideDrawerOpen = ref(false)
const detailDrawerOpen = ref(false)
const detailLoading = ref(false)
const imageDetail = ref<OciContainerImageDetail | null>(null)

let disposed = false
let overviewSeq = 0
let imagesSeq = 0

const filteredRepos = computed(() => {
  const list = overview.value?.repositories || []
  const kw = repoKeyword.value.trim().toLowerCase()
  return list.filter(repo => {
    if (visibilityFilter.value === 'public' && !repo.isPublic) return false
    if (visibilityFilter.value === 'private' && repo.isPublic) return false
    if (!kw) return true
    return repo.displayName.toLowerCase().includes(kw) || repo.id.toLowerCase().includes(kw)
  })
})

const filteredImages = computed(() => {
  const kw = imageKeyword.value.trim().toLowerCase()
  return images.value.filter(img => {
    if (!kw) return true
    return (img.version || '').toLowerCase().includes(kw)
      || (img.digest || '').toLowerCase().includes(kw)
      || (img.displayName || '').toLowerCase().includes(kw)
  })
})

const freeUsagePercent = computed(() => {
  const bytes = overview.value?.summary?.layersSizeInBytes || 0
  const limitGb = overview.value?.summary?.freeLimitGBs || 500
  const limitBytes = limitGb * 1024 * 1024 * 1024
  if (bytes <= 0 || limitBytes <= 0) return 0
  return Math.min(100, Math.round((bytes / limitBytes) * 1000) / 10)
})

const previewCreateUri = computed(() => {
  const ep = overview.value?.registryEndpoint || '<region-key>.ocir.io'
  const ns = overview.value?.namespace || '<namespace>'
  const name = createForm.value.displayName.trim().toLowerCase() || 'my-app/service'
  return `${ep}/${ns}/${name}`
})

const guideRepoPath = computed(() => {
  if (selectedRepo.value?.fullPath) return selectedRepo.value.fullPath
  const ep = overview.value?.registryEndpoint || '<region-key>.ocir.io'
  const ns = overview.value?.namespace || '<namespace>'
  return `${ep}/${ns}/my-app`
})

const dockerLoginCmd = computed(() => {
  const ep = overview.value?.registryEndpoint || '<region-key>.ocir.io'
  const ns = overview.value?.namespace || '<namespace>'
  return `docker login ${ep} -u '${ns}/<iam-username>'`
})

const dockerTagCmd = computed(() => `docker tag my-local-image:latest ${guideRepoPath.value}:v1`)
const dockerPushCmd = computed(() => `docker push ${guideRepoPath.value}:v1`)
const dockerPullCmd = computed(() => `docker pull ${guideRepoPath.value}:v1`)

function formatBytes(value: number | null | undefined) {
  if (value == null || !Number.isFinite(value) || value < 0) return '—'
  if (value === 0) return '0 B'
  const unit = Math.min(4, Math.floor(Math.log(value) / Math.log(1024)))
  const num = value / 1024 ** unit
  return `${num.toFixed(unit === 0 ? 0 : 1)} ${['B', 'KiB', 'MiB', 'GiB', 'TiB'][unit]}`
}

function formatDate(value: string | null | undefined) {
  if (!value) return '—'
  const d = new Date(value)
  if (Number.isNaN(d.getTime())) return value
  return new Intl.DateTimeFormat(locale.value, {
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  }).format(d)
}

async function copyText(val: string) {
  if (!val) return
  try {
    await navigator.clipboard.writeText(val)
    ElMessage.success(t('redwood.copied'))
  } catch {
    ElMessage.error(t('redwood.copyFailed'))
  }
}

async function loadOverview(preserveSelection = true) {
  const tid = tenantId.value
  if (!tid) {
    overview.value = null
    selectedRepo.value = null
    images.value = []
    return
  }
  const seq = ++overviewSeq
  loading.value = true
  errorMsg.value = ''
  const prevSelectedId = preserveSelection ? selectedRepo.value?.id : null
  try {
    const data = await getOciContainerRegistryOverview(tid)
    if (disposed || seq !== overviewSeq) return
    overview.value = data
    const repos = data.repositories || []
    const matched = prevSelectedId ? repos.find(r => r.id === prevSelectedId) : null
    if (matched) {
      selectedRepo.value = matched
      void loadImages(matched)
    } else if (repos.length > 0) {
      selectedRepo.value = repos[0]!
      void loadImages(repos[0]!)
    } else {
      selectedRepo.value = null
      images.value = []
    }
  } catch (err: unknown) {
    if (disposed || seq !== overviewSeq) return
    errorMsg.value = err instanceof Error ? err.message : (isEn.value ? 'Failed to load container registry' : '加载容器镜像仓库失败')
  } finally {
    if (!disposed && seq === overviewSeq) loading.value = false
  }
}

async function loadImages(repo: OciContainerRepositoryItem | null = selectedRepo.value) {
  const tid = tenantId.value
  if (!tid || !repo) {
    images.value = []
    return
  }
  const seq = ++imagesSeq
  imagesLoading.value = true
  imagesError.value = ''
  try {
    const res = await listOciContainerImages({
      tenantId: tid,
      repositoryId: repo.id,
      repositoryName: repo.displayName,
      namespace: repo.namespace || overview.value?.namespace || undefined,
    })
    if (disposed || seq !== imagesSeq) return
    images.value = res.items || []
  } catch (err: unknown) {
    if (disposed || seq !== imagesSeq) return
    imagesError.value = err instanceof Error ? err.message : (isEn.value ? 'Failed to load container images' : '加载镜像列表失败')
  } finally {
    if (!disposed && seq === imagesSeq) imagesLoading.value = false
  }
}

function selectRepo(repo: OciContainerRepositoryItem) {
  if (selectedRepo.value?.id === repo.id) return
  selectedRepo.value = repo
  imageKeyword.value = ''
  void loadImages(repo)
}

function openCreateDrawer() {
  createForm.value = {
    displayName: '',
    isPublic: false,
    isImmutable: false,
    readmeContent: '',
  }
  createDrawerOpen.value = true
}

async function submitCreateRepo() {
  const tid = tenantId.value
  if (!tid || creatingRepo.value) return
  const name = createForm.value.displayName.trim().toLowerCase()
  if (!name) {
    ElMessage.warning(isEn.value ? 'Please enter a repository name' : '请输入仓库名称')
    return
  }
  creatingRepo.value = true
  try {
    const created = await createOciContainerRepository({
      tenantId: tid,
      displayName: name,
      isPublic: createForm.value.isPublic,
      isImmutable: createForm.value.isImmutable,
      readmeContent: createForm.value.readmeContent.trim() || undefined,
    })
    if (disposed) return
    createDrawerOpen.value = false
    ElMessage.success(isEn.value ? `Repository "${created.displayName}" created` : `已创建仓库「${created.displayName}」`)
    await loadOverview(false)
    const found = overview.value?.repositories.find(r => r.id === created.id)
    if (found) selectRepo(found)
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : (isEn.value ? 'Create failed' : '创建仓库失败'))
  } finally {
    if (!disposed) creatingRepo.value = false
  }
}

async function toggleRepoVisibility(repo: OciContainerRepositoryItem) {
  const tid = tenantId.value
  if (!tid) return
  const nextPublic = !repo.isPublic
  try {
    await ElMessageBox.confirm(
      nextPublic
        ? (isEn.value ? `Make "${repo.displayName}" PUBLIC? Anyone can pull images without authentication.` : `确认将仓库「${repo.displayName}」设为公开？任何人将无需认证即可拉取镜像。`)
        : (isEn.value ? `Make "${repo.displayName}" PRIVATE? Pulling will require authentication.` : `确认将仓库「${repo.displayName}」设为私有？拉取镜像将需要认证。`),
      isEn.value ? 'Change Visibility' : '切换仓库可见性',
      { type: 'warning', confirmButtonText: isEn.value ? 'Confirm' : '确认切换', cancelButtonText: isEn.value ? 'Cancel' : '取消' },
    )
  } catch {
    return
  }
  try {
    await updateOciContainerRepository({
      tenantId: tid,
      repositoryId: repo.id,
      isPublic: nextPublic,
    })
    repo.isPublic = nextPublic
    ElMessage.success(isEn.value ? 'Visibility updated' : '仓库可见性已更新')
    void loadOverview(true)
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : (isEn.value ? 'Update failed' : '更新失败'))
  }
}

async function handleDeleteRepo(repo: OciContainerRepositoryItem) {
  const tid = tenantId.value
  if (!tid) return
  try {
    await ElMessageBox.confirm(
      isEn.value
        ? `Delete repository "${repo.displayName}" and all ${repo.imageCount} image(s) inside? This cannot be undone.`
        : `确认永久删除容器仓库「${repo.displayName}」及其内部全部 ${repo.imageCount} 个镜像？此操作不可恢复。`,
      isEn.value ? 'Delete Repository' : '删除容器镜像仓库',
      { type: 'warning', confirmButtonText: isEn.value ? 'Delete' : '确认删除', cancelButtonText: isEn.value ? 'Cancel' : '取消' },
    )
  } catch {
    return
  }
  try {
    await deleteOciContainerRepository({ tenantId: tid, repositoryId: repo.id })
    ElMessage.success(isEn.value ? 'Repository deleted' : '容器仓库已删除')
    await loadOverview(false)
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : (isEn.value ? 'Delete failed' : '删除仓库失败'))
  }
}

async function handleToggleAutoCreate(nextVal: boolean) {
  const tid = tenantId.value
  if (!tid || !overview.value || configSaving.value) return
  const prev = overview.value.isRepositoryCreatedOnFirstPush
  configSaving.value = true
  try {
    const res = await updateOciContainerRegistryConfig({
      tenantId: tid,
      isRepositoryCreatedOnFirstPush: nextVal,
    })
    if (overview.value) {
      overview.value.isRepositoryCreatedOnFirstPush = res.isRepositoryCreatedOnFirstPush
    }
    ElMessage.success(isEn.value ? 'Registry setting saved' : '仓库全局设置已保存')
  } catch (err: unknown) {
    if (overview.value) overview.value.isRepositoryCreatedOnFirstPush = prev
    ElMessage.error(err instanceof Error ? err.message : (isEn.value ? 'Update failed' : '更新失败'))
  } finally {
    if (!disposed) configSaving.value = false
  }
}

async function openImageDetail(img: OciContainerImageItem) {
  const tid = tenantId.value
  if (!tid) return
  detailDrawerOpen.value = true
  detailLoading.value = true
  imageDetail.value = null
  try {
    imageDetail.value = await getOciContainerImageDetail(tid, img.id)
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : (isEn.value ? 'Failed to load image details' : '加载镜像详情失败'))
  } finally {
    if (!disposed) detailLoading.value = false
  }
}

async function handleDeleteImage(img: OciContainerImageItem) {
  const tid = tenantId.value
  if (!tid) return
  try {
    await ElMessageBox.confirm(
      isEn.value
        ? `Delete image "${img.version || img.digest}"? This cannot be undone.`
        : `确认删除镜像「${img.version || img.digest}」？删除后无法恢复。`,
      isEn.value ? 'Delete Image' : '删除容器镜像',
      { type: 'warning', confirmButtonText: isEn.value ? 'Delete' : '确认删除', cancelButtonText: isEn.value ? 'Cancel' : '取消' },
    )
  } catch {
    return
  }
  try {
    await deleteOciContainerImage({ tenantId: tid, imageId: img.id })
    ElMessage.success(isEn.value ? 'Image deleted' : '镜像已删除')
    await loadImages()
    void loadOverview(true)
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : (isEn.value ? 'Delete failed' : '删除镜像失败'))
  }
}

function handleRepoAction(cmd: string, repo: OciContainerRepositoryItem) {
  if (cmd === 'toggle') void toggleRepoVisibility(repo)
  else if (cmd === 'copy') void copyText(repo.fullPath)
  else if (cmd === 'delete') void handleDeleteRepo(repo)
}

function handleImageAction(cmd: string, img: OciContainerImageItem) {
  if (cmd === 'detail') void openImageDetail(img)
  else if (cmd === 'copyRef') void copyText(img.pullReference)
  else if (cmd === 'delete') void handleDeleteImage(img)
}

function jumpToIamAuthTokens() {
  guideDrawerOpen.value = false
  void router.push({ path: '/tenants/users', query: tenantId.value ? { tenantId: tenantId.value, cloudType: '1' } : undefined })
}

watch(tenantId, () => {
  repoKeyword.value = ''
  imageKeyword.value = ''
  void loadOverview(false)
}, { immediate: true })

onMounted(() => {
  // Handled by immediate watch
})

onBeforeUnmount(() => {
  disposed = true
})
</script>

<template>
  <div class="rw-ocir-wrap">
    <!-- Top Resource Banner -->
    <header class="rw-ocir-banner">
      <div class="rw-ocir-title-group">
        <div class="rw-res-tile" aria-hidden="true">
          <i class="i-mdi-docker" />
        </div>
        <div>
          <h1>{{ t('redwood.nav.containerRegistry') }}</h1>
          <p class="rw-ocir-sub">
            <span>{{ isEn
              ? 'Manage private and public OCI-compliant container repositories, image tags, layers, and Docker CLI commands.'
              : '管理当前区域的私有 / 公开容器镜像仓库（500 GB 免费存储额度）、查看镜像版本层并一键复制 Docker 推拉命令。' }}</span>
          </p>
          <div v-if="overview" class="rw-ocir-chips">
            <span v-if="activeAccountLabel" class="rw-meta-chip rw-mono">
              {{ activeAccountLabel }} · {{ overview.region }}
            </span>
            <span v-if="overview.registryEndpoint" class="rw-inline-kv">
              <span class="rw-muted">{{ isEn ? 'Endpoint:' : '仓库端点：' }}</span>
              <RedwoodCopyValue :value="overview.registryEndpoint" />
            </span>
            <span v-if="overview.namespace" class="rw-inline-kv">
              <span class="rw-muted">{{ isEn ? 'Namespace:' : '命名空间：' }}</span>
              <RedwoodCopyValue :value="overview.namespace" />
            </span>
          </div>
        </div>
      </div>

      <div class="rw-ocir-actions">
        <button type="button" class="rw-btn rw-btn-sm" :disabled="!tenantId" @click="guideDrawerOpen = true">
          <i class="i-mdi-console" aria-hidden="true" />
          <span>{{ isEn ? 'Docker Login Guide' : '推拉命令指引' }}</span>
        </button>
        <button type="button" class="rw-btn rw-btn-sm" :disabled="!tenantId || loading" @click="loadOverview(true)">
          <i class="i-mdi-refresh" :class="{ 'rw-spin': loading }" aria-hidden="true" />
          <span>{{ isEn ? 'Refresh' : '刷新' }}</span>
        </button>
        <button type="button" class="rw-btn rw-btn-sm rw-btn-primary" :disabled="!tenantId || loading" @click="openCreateDrawer">
          <i class="i-mdi-plus" aria-hidden="true" />
          <span>{{ isEn ? 'Create Repository' : '新建仓库' }}</span>
        </button>
      </div>
    </header>

    <!-- Empty Account Prompt -->
    <div v-if="!tenantId" class="rw-card rw-empty-card">
      <i class="i-mdi-docker rw-empty-ic" aria-hidden="true" />
      <strong>{{ isEn ? 'Select a Cloud Account & Region in the top bar' : '请先在顶部导航栏选择目标租户与区域' }}</strong>
      <p>{{ isEn
        ? 'Each region maintains its own Container Registry endpoint (e.g. sjc.ocir.io, nrt.ocir.io).'
        : '容器镜像仓库按区域独立托管（如 sjc.ocir.io / nrt.ocir.io），切换顶部账号或订阅区域后将自动联动加载。' }}</p>
    </div>

    <template v-else>
      <!-- KPI Strip -->
      <section class="rw-kpi-grid" aria-label="Container Registry Summary">
        <article class="rw-kpi-card">
          <div class="rw-kpi-label">{{ isEn ? 'Repositories' : '镜像仓库数' }}</div>
          <div class="rw-kpi-value rw-mono">{{ overview ? overview.summary.repositoryCount : '—' }}</div>
          <div class="rw-kpi-sub">
            <template v-if="overview">
              {{ isEn
                ? `${overview.summary.privateCount} private · ${overview.summary.publicCount} public`
                : `私有 ${overview.summary.privateCount} 个 · 公开 ${overview.summary.publicCount} 个` }}
            </template>
            <template v-else>—</template>
          </div>
        </article>

        <article class="rw-kpi-card">
          <div class="rw-kpi-label">{{ isEn ? 'Container Images' : '镜像版本总数' }}</div>
          <div class="rw-kpi-value rw-mono">{{ overview ? overview.summary.imageCount : '—' }}</div>
          <div class="rw-kpi-sub">
            {{ overview ? (isEn ? `${overview.summary.layerCount} total layers` : `共 ${overview.summary.layerCount} 个镜像层`) : '—' }}
          </div>
        </article>

        <article class="rw-kpi-card">
          <div class="rw-kpi-label">{{ isEn ? 'Storage Used (500 GB Free)' : '已用容量 / 500 GB 免费额度' }}</div>
          <div class="rw-kpi-value rw-mono">{{ overview ? formatBytes(overview.summary.layersSizeInBytes) : '—' }}</div>
          <div class="rw-quota-track">
            <div class="rw-quota-fill" :style="{ width: `${freeUsagePercent}%` }" />
          </div>
        </article>

        <article class="rw-kpi-card">
          <div class="rw-kpi-label">{{ isEn ? 'Auto-Create on First Push' : '首次推送自动建仓' }}</div>
          <div class="rw-kpi-switch-row">
            <el-switch
              :model-value="Boolean(overview?.isRepositoryCreatedOnFirstPush)"
              :loading="configSaving"
              :disabled="!overview || configSaving"
              @change="(val) => handleToggleAutoCreate(Boolean(val))"
            />
            <span class="rw-kpi-switch-txt">
              {{ overview?.isRepositoryCreatedOnFirstPush ? (isEn ? 'Enabled' : '已开启') : (isEn ? 'Disabled' : '已关闭') }}
            </span>
          </div>
          <div class="rw-kpi-sub">{{ isEn ? 'Automatically create private repo on docker push' : '直接 docker push 时自动创建同名私有仓库' }}</div>
        </article>
      </section>

      <!-- Error Alert -->
      <div v-if="errorMsg" class="rw-err-banner" role="alert">
        <i class="i-mdi-alert-circle-outline" aria-hidden="true" />
        <span>{{ errorMsg }}</span>
        <button type="button" class="rw-btn rw-btn-xs" @click="loadOverview(true)">{{ isEn ? 'Retry' : '重试' }}</button>
      </div>

      <!-- Master-Detail Split Workspace -->
      <div class="rw-ocir-split">
        <!-- Left Rail: Repositories -->
        <aside class="rw-card rw-repo-pane" v-loading="loading">
          <div class="rw-card-head">
            <div class="rw-head-title-wrap">
              <h3>{{ isEn ? 'Repositories' : '镜像仓库列表' }}</h3>
              <span class="rw-count-badge rw-mono">{{ filteredRepos.length }}</span>
            </div>
            <div class="rw-seg-pills">
              <button type="button" class="rw-seg-btn" :class="{ active: visibilityFilter === 'all' }" @click="visibilityFilter = 'all'">
                {{ isEn ? 'All' : '全部' }}
              </button>
              <button type="button" class="rw-seg-btn" :class="{ active: visibilityFilter === 'private' }" @click="visibilityFilter = 'private'">
                {{ isEn ? 'Private' : '私有' }}
              </button>
              <button type="button" class="rw-seg-btn" :class="{ active: visibilityFilter === 'public' }" @click="visibilityFilter = 'public'">
                {{ isEn ? 'Public' : '公开' }}
              </button>
            </div>
          </div>

          <div class="rw-repo-search">
            <i class="i-mdi-magnify" aria-hidden="true" />
            <input v-model="repoKeyword" type="search" :placeholder="isEn ? 'Filter repositories…' : '搜索仓库名称…'" />
          </div>

          <div class="rw-repo-list">
            <div v-if="!loading && !filteredRepos.length" class="rw-sub-empty rw-sub-empty-col">
              <i class="i-mdi-package-variant-closed rw-empty-ic" aria-hidden="true" />
              <span>{{ repoKeyword.trim() ? (isEn ? 'No matching repositories' : '没有匹配的仓库') : (isEn ? 'No repositories yet' : '当前区域暂无镜像仓库') }}</span>
              <button v-if="!repoKeyword.trim()" type="button" class="rw-btn rw-btn-xs rw-btn-primary" @click="openCreateDrawer">
                <i class="i-mdi-plus" aria-hidden="true" />
                <span>{{ isEn ? 'Create Repository' : '新建仓库' }}</span>
              </button>
            </div>

            <div
              v-for="repo in filteredRepos"
              :key="repo.id"
              class="rw-repo-item"
              :class="{ active: selectedRepo?.id === repo.id }"
            >
              <button type="button" class="rw-repo-main" @click="selectRepo(repo)">
                <div class="rw-repo-top">
                  <span class="rw-repo-name rw-mono" :title="repo.displayName">{{ repo.displayName }}</span>
                  <span class="rw-pill" :class="repo.isPublic ? 'warn' : 'neutral'">
                    {{ repo.isPublic ? (isEn ? 'Public' : '公开') : (isEn ? 'Private' : '私有') }}
                  </span>
                </div>
                <div class="rw-repo-meta rw-mono">
                  <span>{{ repo.imageCount }} {{ isEn ? 'images' : '镜像' }}</span>
                  <span>{{ formatBytes(repo.layersSizeInBytes) }}</span>
                </div>
              </button>
              <el-dropdown trigger="click" @command="(cmd: string) => handleRepoAction(cmd, repo)">
                <button type="button" class="rw-icon-act" :title="isEn ? 'More actions' : '更多操作'">
                  <i class="i-mdi-dots-vertical" aria-hidden="true" />
                </button>
                <template #dropdown>
                  <el-dropdown-menu>
                    <el-dropdown-item command="copy">{{ isEn ? 'Copy Repository URI' : '复制仓库地址' }}</el-dropdown-item>
                    <el-dropdown-item command="toggle">
                      {{ repo.isPublic ? (isEn ? 'Make Private' : '切换为私有') : (isEn ? 'Make Public' : '切换为公开') }}
                    </el-dropdown-item>
                    <el-dropdown-item command="delete" divided>
                      <span class="rw-danger-text">{{ isEn ? 'Delete Repository' : '删除仓库' }}</span>
                    </el-dropdown-item>
                  </el-dropdown-menu>
                </template>
              </el-dropdown>
            </div>
          </div>
        </aside>

        <!-- Right Pane: Repository Images -->
        <section class="rw-card rw-image-pane" v-loading="imagesLoading">
          <div class="rw-card-head rw-image-head">
            <div class="rw-image-title">
              <div class="rw-head-title-wrap">
                <h3 class="rw-mono">{{ selectedRepo?.displayName || (isEn ? 'Images' : '镜像列表') }}</h3>
                <span v-if="selectedRepo" class="rw-pill" :class="selectedRepo.isPublic ? 'warn' : 'neutral'">
                  {{ selectedRepo.isPublic ? (isEn ? 'Public' : '公开') : (isEn ? 'Private' : '私有') }}
                </span>
              </div>
              <div v-if="selectedRepo?.fullPath" class="rw-repo-uri-line">
                <RedwoodCopyValue :value="selectedRepo.fullPath" />
              </div>
            </div>

            <div class="rw-image-tools">
              <div v-if="selectedRepo" class="rw-search-box">
                <i class="i-mdi-magnify" aria-hidden="true" />
                <input v-model="imageKeyword" type="search" :placeholder="isEn ? 'Filter tag or digest…' : '筛选标签或 Digest…'" />
              </div>
              <button v-if="selectedRepo" type="button" class="rw-btn rw-btn-xs" @click="guideDrawerOpen = true">
                <i class="i-mdi-console" aria-hidden="true" />
                <span>{{ isEn ? 'Push / Pull' : '推拉命令' }}</span>
              </button>
              <button v-if="selectedRepo" type="button" class="rw-btn rw-btn-xs" :disabled="imagesLoading" @click="loadImages()">
                <i class="i-mdi-refresh" :class="{ 'rw-spin': imagesLoading }" aria-hidden="true" />
                <span>{{ isEn ? 'Refresh' : '刷新' }}</span>
              </button>
            </div>
          </div>

          <div v-if="imagesError" class="rw-err-banner rw-pane-err">
            <i class="i-mdi-alert-circle-outline" aria-hidden="true" />
            <span>{{ imagesError }}</span>
            <button type="button" class="rw-btn rw-btn-xs" @click="loadImages()">{{ isEn ? 'Retry' : '重试' }}</button>
          </div>

          <div v-if="!selectedRepo" class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
            <i class="i-mdi-docker rw-empty-ic" aria-hidden="true" />
            <span>{{ isEn ? 'Select a repository on the left to inspect its container images.' : '请在左侧选择一个镜像仓库查看内部镜像版本。' }}</span>
          </div>

          <div v-else-if="!imagesLoading && !filteredImages.length" class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
            <i class="i-mdi-layers-outline rw-empty-ic" aria-hidden="true" />
            <span>{{ imageKeyword.trim() ? (isEn ? 'No matching image tags' : '没有匹配的镜像标签') : (isEn ? 'No images pushed to this repository yet.' : '该仓库尚未推送任何镜像。') }}</span>
            <button type="button" class="rw-btn rw-btn-xs rw-btn-primary" @click="guideDrawerOpen = true">
              <i class="i-mdi-console" aria-hidden="true" />
              <span>{{ isEn ? 'View Docker Push Commands' : '查看 Docker 推送命令' }}</span>
            </button>
          </div>

          <div v-else class="rw-table-wrap">
            <table class="rw-data-table">
              <thead>
                <tr>
                  <th scope="col">{{ isEn ? 'Version / Tag' : '版本标签 / ID' }}</th>
                  <th scope="col">Digest (SHA256)</th>
                  <th scope="col">{{ isEn ? 'State' : '状态' }}</th>
                  <th scope="col">{{ isEn ? 'Pushed At' : '推送时间' }}</th>
                  <th scope="col" class="act">{{ isEn ? 'Actions' : '操作' }}</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="img in filteredImages" :key="img.id">
                  <td>
                    <div class="rw-img-tag-cell">
                      <span class="rw-tag-pill rw-mono">{{ img.version || 'untagged' }}</span>
                      <RedwoodCopyValue :value="img.id" compact :head-chars="14" :tail-chars="8" />
                    </div>
                  </td>
                  <td>
                    <RedwoodCopyValue :value="img.digest" compact :head-chars="15" :tail-chars="10" />
                  </td>
                  <td>
                    <span class="rw-pill ok">{{ img.lifecycleState || 'AVAILABLE' }}</span>
                  </td>
                  <td class="rw-mono">{{ formatDate(img.timeCreated) }}</td>
                  <td class="act">
                    <div class="rw-row-acts">
                      <button
                        type="button"
                        class="rw-btn rw-btn-xs rw-btn-pine-outline"
                        @click="copyText(`docker pull ${img.pullReference}`)"
                      >
                        <i class="i-mdi-content-copy" aria-hidden="true" />
                        <span>{{ isEn ? 'Copy pull' : '复制 pull' }}</span>
                      </button>
                      <el-dropdown trigger="click" @command="(cmd: string) => handleImageAction(cmd, img)">
                        <button type="button" class="rw-btn rw-btn-xs">
                          <span>{{ isEn ? 'More' : '更多' }}</span>
                          <i class="i-mdi-chevron-down" aria-hidden="true" />
                        </button>
                        <template #dropdown>
                          <el-dropdown-menu>
                            <el-dropdown-item command="detail">{{ isEn ? 'Inspect Layers & Pull Count' : '查看镜像层与拉取统计' }}</el-dropdown-item>
                            <el-dropdown-item command="copyRef">{{ isEn ? 'Copy Full Image URI' : '复制完整镜像路径' }}</el-dropdown-item>
                            <el-dropdown-item command="delete" divided>
                              <span class="rw-danger-text">{{ isEn ? 'Delete Image' : '删除镜像' }}</span>
                            </el-dropdown-item>
                          </el-dropdown-menu>
                        </template>
                      </el-dropdown>
                    </div>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </section>
      </div>
    </template>

    <!-- Create Repository Drawer -->
    <el-drawer
      v-model="createDrawerOpen"
      direction="rtl"
      size="480px"
      append-to-body
      :title="isEn ? 'Create Container Repository' : '新建容器镜像仓库'"
      :close-on-click-modal="!creatingRepo"
    >
      <form class="rw-drawer-form" @submit.prevent="submitCreateRepo">
        <div class="rw-field">
          <label>{{ isEn ? 'Repository Name *' : '仓库名称 *' }}</label>
          <el-input
            v-model="createForm.displayName"
            :disabled="creatingRepo"
            placeholder="my-app/backend"
          />
          <span class="rw-field-hint">
            {{ isEn ? 'Lowercase letters, numbers, and . _ / - separators.' : '支持小写字母、数字及 . _ / - 分隔（支持多级路径，如 team/api）。' }}
          </span>
        </div>

        <div class="rw-uri-preview">
          <span class="rw-muted">{{ isEn ? 'Full Registry URI' : '完整镜像路径预览' }}</span>
          <code class="rw-mono">{{ previewCreateUri }}</code>
        </div>

        <div class="rw-field">
          <label>{{ isEn ? 'Access Level' : '访问权限' }}</label>
          <el-radio-group v-model="createForm.isPublic" :disabled="creatingRepo">
            <el-radio :value="false">{{ isEn ? 'Private (Auth Token required)' : '私有仓库（需登录鉴权）' }}</el-radio>
            <el-radio :value="true">{{ isEn ? 'Public (Anonymous pull)' : '公开仓库（允许匿名拉取）' }}</el-radio>
          </el-radio-group>
        </div>

        <div class="rw-field rw-switch-field">
          <div>
            <label>{{ isEn ? 'Immutable Image Tags' : '不可变标签保护 (Immutable)' }}</label>
            <span class="rw-field-hint">{{ isEn ? 'Prevent overwriting existing image tags on push.' : '开启后同一版本标签不允许被二次推送覆盖。' }}</span>
          </div>
          <el-switch v-model="createForm.isImmutable" :disabled="creatingRepo" />
        </div>

        <div class="rw-field">
          <label>{{ isEn ? 'README (optional, Markdown)' : '仓库说明 README（可选）' }}</label>
          <el-input v-model="createForm.readmeContent" type="textarea" :rows="4" :disabled="creatingRepo" placeholder="# Service Image" />
        </div>

        <div class="rw-drawer-foot">
          <button type="button" class="rw-btn rw-btn-sm" :disabled="creatingRepo" @click="createDrawerOpen = false">
            {{ isEn ? 'Cancel' : '取消' }}
          </button>
          <button type="submit" class="rw-btn rw-btn-sm rw-btn-primary" :disabled="creatingRepo">
            <i class="i-mdi-plus" aria-hidden="true" />
            <span>{{ creatingRepo ? (isEn ? 'Creating…' : '创建中…') : (isEn ? 'Create Repository' : '确认创建') }}</span>
          </button>
        </div>
      </form>
    </el-drawer>

    <!-- Docker CLI Login / Push / Pull Guide Drawer -->
    <el-drawer
      v-model="guideDrawerOpen"
      direction="rtl"
      size="540px"
      append-to-body
      :title="isEn ? 'Docker CLI Login & Push Guide' : 'Docker 登录与镜像推拉指引'"
    >
      <div class="rw-guide-body">
        <div class="rw-guide-tip">
          <i class="i-mdi-key-variant" aria-hidden="true" />
          <div>
            <strong>{{ isEn ? 'Use an IAM Auth Token as Docker password' : '登录密码请使用 IAM Auth Token（认证令牌）' }}</strong>
            <p>{{ isEn
              ? 'Your console login password will NOT work with docker login. Generate an Auth Token in IAM Users & Security first.'
              : '请勿使用控制台登录密码，先前往「IAM 用户与安全 → 凭据套件」生成一个 Auth Token 作为 docker login 密码。' }}</p>
            <button type="button" class="rw-btn rw-btn-xs rw-btn-pine-outline" @click="jumpToIamAuthTokens">
              <i class="i-mdi-account-key-outline" aria-hidden="true" />
              <span>{{ isEn ? 'Open IAM Auth Tokens' : '前往 IAM 生成 Auth Token' }}</span>
            </button>
          </div>
        </div>

        <div class="rw-cmd-card">
          <div class="rw-cmd-head">
            <span>1. {{ isEn ? 'Login to Regional Registry' : '登录当前区域镜像仓库' }}</span>
            <button type="button" class="rw-btn rw-btn-xs" @click="copyText(dockerLoginCmd)">
              <i class="i-mdi-content-copy" aria-hidden="true" />
              <span>{{ t('redwood.copy') }}</span>
            </button>
          </div>
          <pre class="rw-code-block rw-mono">{{ dockerLoginCmd }}</pre>
        </div>

        <div class="rw-cmd-card">
          <div class="rw-cmd-head">
            <span>2. {{ isEn ? 'Tag Local Image' : '为本地镜像打标签' }}</span>
            <button type="button" class="rw-btn rw-btn-xs" @click="copyText(dockerTagCmd)">
              <i class="i-mdi-content-copy" aria-hidden="true" />
              <span>{{ t('redwood.copy') }}</span>
            </button>
          </div>
          <pre class="rw-code-block rw-mono">{{ dockerTagCmd }}</pre>
        </div>

        <div class="rw-cmd-card">
          <div class="rw-cmd-head">
            <span>3. {{ isEn ? 'Push Image' : '推送镜像至云端' }}</span>
            <button type="button" class="rw-btn rw-btn-xs" @click="copyText(dockerPushCmd)">
              <i class="i-mdi-content-copy" aria-hidden="true" />
              <span>{{ t('redwood.copy') }}</span>
            </button>
          </div>
          <pre class="rw-code-block rw-mono">{{ dockerPushCmd }}</pre>
        </div>

        <div class="rw-cmd-card">
          <div class="rw-cmd-head">
            <span>4. {{ isEn ? 'Pull Image' : '拉取镜像' }}</span>
            <button type="button" class="rw-btn rw-btn-xs" @click="copyText(dockerPullCmd)">
              <i class="i-mdi-content-copy" aria-hidden="true" />
              <span>{{ t('redwood.copy') }}</span>
            </button>
          </div>
          <pre class="rw-code-block rw-mono">{{ dockerPullCmd }}</pre>
        </div>
      </div>
    </el-drawer>

    <!-- Image Detail & Layers Drawer -->
    <el-drawer
      v-model="detailDrawerOpen"
      direction="rtl"
      size="540px"
      append-to-body
      :title="isEn ? 'Container Image Details & Layers' : '容器镜像详情与镜像层'"
    >
      <div class="rw-detail-drawer" v-loading="detailLoading">
        <template v-if="imageDetail">
          <dl class="rw-kv-list">
            <div>
              <dt>{{ isEn ? 'Tag / Version' : '版本标签' }}</dt>
              <dd class="rw-mono">{{ imageDetail.version || 'untagged' }}</dd>
            </div>
            <div>
              <dt>Digest</dt>
              <dd><RedwoodCopyValue :value="imageDetail.digest" compact :head-chars="16" :tail-chars="10" /></dd>
            </div>
            <div>
              <dt>{{ isEn ? 'Total Layer Size' : '镜像层总大小' }}</dt>
              <dd class="rw-mono">{{ formatBytes(imageDetail.layersSizeInBytes) }}</dd>
            </div>
            <div>
              <dt>{{ isEn ? 'Pull Count' : '累计拉取次数' }}</dt>
              <dd class="rw-mono">{{ imageDetail.pullCount ?? 0 }}</dd>
            </div>
            <div>
              <dt>{{ isEn ? 'Last Pulled' : '最近拉取时间' }}</dt>
              <dd class="rw-mono">{{ formatDate(imageDetail.timeLastPulled) }}</dd>
            </div>
            <div>
              <dt>{{ isEn ? 'Created At' : '推送时间' }}</dt>
              <dd class="rw-mono">{{ formatDate(imageDetail.timeCreated) }}</dd>
            </div>
          </dl>

          <div class="rw-layers-section">
            <h4>{{ isEn ? `Image Layers (${imageDetail.layers.length})` : `镜像层列表 (${imageDetail.layers.length})` }}</h4>
            <table class="rw-data-table rw-compact-table">
              <thead>
                <tr>
                  <th>Layer Digest</th>
                  <th class="num">{{ isEn ? 'Size' : '大小' }}</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(layer, idx) in imageDetail.layers" :key="`${layer.digest}-${idx}`">
                  <td><RedwoodCopyValue :value="layer.digest" compact :head-chars="16" :tail-chars="10" /></td>
                  <td class="rw-mono num">{{ formatBytes(layer.sizeInBytes) }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>
      </div>
    </el-drawer>
  </div>
</template>

<style scoped>
.rw-ocir-wrap { display: flex; flex-direction: column; gap: 16px; min-width: 0; }
.rw-ocir-banner {
  display: flex; align-items: flex-start; justify-content: space-between; gap: 16px; flex-wrap: wrap;
  padding: 16px 20px; border: 1px solid var(--rw-border); border-radius: 6px; background: var(--rw-surface);
}
.rw-ocir-title-group { display: flex; align-items: flex-start; gap: 14px; min-width: 0; flex: 1; }
.rw-res-tile {
  width: 40px; height: 40px; border-radius: 4px; background: var(--rw-pine-bg); border: 1px solid var(--rw-pine-border);
  color: var(--rw-pine); display: grid; place-items: center; flex: none;
}
.rw-res-tile > i { font-size: 22px; }
.rw-ocir-banner h1 { margin: 0; font-size: 18px; font-weight: 600; color: var(--rw-text); line-height: 1.3; }
.rw-ocir-sub { margin: 4px 0 0; font-size: 12.5px; color: var(--rw-text-muted); line-height: 1.5; }
.rw-ocir-chips { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; margin-top: 8px; font-size: 12px; }
.rw-meta-chip {
  display: inline-flex; align-items: center; padding: 2px 8px; border-radius: 3px;
  background: var(--rw-pine-bg); border: 1px solid var(--rw-pine-border); color: var(--rw-pine); font-weight: 600;
}
.rw-inline-kv { display: inline-flex; align-items: center; gap: 4px; }
.rw-ocir-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }

.rw-kpi-grid { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 12px; }
.rw-kpi-card {
  padding: 14px 16px; border: 1px solid var(--rw-border); border-radius: 6px; background: var(--rw-surface);
  display: flex; flex-direction: column; gap: 6px;
}
.rw-kpi-label { font-size: 12px; font-weight: 600; color: var(--rw-text-muted); }
.rw-kpi-value { font-size: 22px; font-weight: 700; color: var(--rw-text); line-height: 1.2; }
.rw-kpi-sub { font-size: 12px; color: var(--rw-text-muted); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.rw-kpi-switch-row { display: flex; align-items: center; gap: 10px; min-height: 26px; }
.rw-kpi-switch-txt { font-size: 13px; font-weight: 600; color: var(--rw-text); }

.rw-quota-track { height: 6px; border-radius: 3px; background: var(--rw-banner); border: 1px solid var(--rw-border); overflow: hidden; margin-top: 2px; }
.rw-quota-fill { height: 100%; background: var(--rw-pine); transition: width 240ms ease; }

.rw-err-banner {
  display: flex; align-items: center; gap: 8px; padding: 10px 14px; border-radius: 4px;
  border: 1px solid rgba(196, 54, 37, 0.3); background: rgba(196, 54, 37, 0.06); color: #c43625; font-size: 13px;
}
.rw-err-banner > span { flex: 1; }
.rw-pane-err { margin: 12px 16px; }

.rw-card {
  border: 1px solid var(--rw-border); border-radius: 6px; background: var(--rw-surface);
  display: flex; flex-direction: column; min-width: 0; overflow: hidden;
}
.rw-empty-card { align-items: center; justify-content: center; text-align: center; padding: 48px 24px; gap: 8px; }
.rw-empty-card strong { font-size: 15px; color: var(--rw-text); }
.rw-empty-card p { margin: 0; font-size: 13px; color: var(--rw-text-muted); max-width: 520px; }

.rw-ocir-split { display: grid; grid-template-columns: 330px minmax(0, 1fr); gap: 16px; align-items: stretch; min-height: 480px; }
.rw-card-head {
  display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap;
  padding: 12px 16px; border-bottom: 1px solid var(--rw-divider); background: var(--rw-banner);
}
.rw-head-title-wrap { display: inline-flex; align-items: center; gap: 8px; min-width: 0; }
.rw-card-head h3 { margin: 0; font-size: 14px; font-weight: 600; color: var(--rw-text); }
.rw-count-badge {
  padding: 1px 7px; border-radius: 999px; background: var(--rw-pine-bg); color: var(--rw-pine); font-size: 11.5px; font-weight: 600;
}

.rw-seg-pills { display: inline-flex; align-items: center; border: 1px solid var(--rw-border); border-radius: 4px; overflow: hidden; background: var(--rw-surface); }
.rw-seg-btn {
  border: 0; background: transparent; color: var(--rw-text-2); padding: 3px 8px; font: inherit; font-size: 11.5px; font-weight: 600; cursor: pointer;
}
.rw-seg-btn.active { background: var(--rw-pine); color: #fff; }

.rw-repo-search {
  display: flex; align-items: center; gap: 8px; padding: 8px 12px; border-bottom: 1px solid var(--rw-divider);
}
.rw-repo-search i { color: var(--rw-text-muted); font-size: 16px; }
.rw-repo-search input { flex: 1; min-width: 0; border: 0; background: transparent; color: var(--rw-text); font: inherit; font-size: 13px; outline: none; }

.rw-repo-list { flex: 1; overflow-y: auto; max-height: 540px; }
.rw-repo-item {
  display: flex; align-items: center; border-bottom: 1px solid var(--rw-divider); border-left: 3px solid transparent;
  transition: background-color 140ms ease;
}
.rw-repo-item:hover { background: var(--rw-hover); }
.rw-repo-item.active { background: var(--rw-pine-bg); border-left-color: var(--rw-pine); }
.rw-repo-main {
  flex: 1; min-width: 0; padding: 11px 12px; border: 0; background: transparent; text-align: left; cursor: pointer;
  display: flex; flex-direction: column; gap: 5px;
}
.rw-repo-top { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.rw-repo-name { font-size: 13px; font-weight: 600; color: var(--rw-text); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.rw-repo-meta { display: flex; align-items: center; justify-content: space-between; font-size: 11.5px; color: var(--rw-text-muted); }

.rw-image-title { display: flex; flex-direction: column; gap: 4px; min-width: 0; }
.rw-repo-uri-line { font-size: 12px; }
.rw-image-tools { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.rw-search-box {
  display: inline-flex; align-items: center; gap: 6px; height: 28px; padding: 0 9px;
  border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-surface);
}
.rw-search-box i { color: var(--rw-text-muted); font-size: 15px; }
.rw-search-box input { border: 0; background: transparent; color: var(--rw-text); font: inherit; font-size: 12.5px; width: 160px; outline: none; }

.rw-table-wrap { flex: 1; overflow-x: auto; }
.rw-data-table { width: 100%; border-collapse: collapse; font-size: 13px; }
.rw-data-table th {
  text-align: left; padding: 10px 14px; font-size: 12px; font-weight: 600; color: var(--rw-text-2);
  border-bottom: 1px solid var(--rw-border); background: var(--rw-banner); white-space: nowrap;
}
.rw-data-table td {
  padding: 10px 14px; border-bottom: 1px solid var(--rw-divider); color: var(--rw-text); vertical-align: middle;
}
.rw-data-table tbody tr:hover { background: var(--rw-hover); }
.rw-data-table .num { text-align: right; white-space: nowrap; }
.rw-data-table .act { text-align: right; white-space: nowrap; }
.rw-compact-table th, .rw-compact-table td { padding: 8px 10px; font-size: 12.5px; }

.rw-img-tag-cell { display: flex; flex-direction: column; gap: 4px; align-items: flex-start; }
.rw-tag-pill {
  display: inline-flex; align-items: center; padding: 2px 8px; border-radius: 3px; font-size: 12px; font-weight: 600;
  background: var(--rw-pine-bg); border: 1px solid var(--rw-pine-border); color: var(--rw-pine);
}
.rw-row-acts { display: inline-flex; align-items: center; gap: 6px; }

.rw-pill {
  display: inline-flex; align-items: center; padding: 1px 7px; border-radius: 3px; font-size: 11px; font-weight: 600; white-space: nowrap;
  border: 1px solid var(--rw-border); background: var(--rw-surface); color: var(--rw-text-2);
}
.rw-pill.warn { border-color: rgba(180, 83, 9, 0.35); background: rgba(180, 83, 9, 0.1); color: #b45309; }
.rw-pill.ok { border-color: rgba(26, 127, 55, 0.35); background: rgba(26, 127, 55, 0.1); color: #1a7f37; }
.rw-danger-text { color: #c43625; }

.rw-btn {
  display: inline-flex; align-items: center; justify-content: center; gap: 5px;
  border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-surface); color: var(--rw-text);
  font: inherit; font-weight: 600; cursor: pointer; text-decoration: none; white-space: nowrap;
}
.rw-btn:hover:not(:disabled) { border-color: var(--rw-text-2); background: var(--rw-hover); }
.rw-btn:disabled { opacity: 0.5; cursor: not-allowed; }
.rw-btn-sm { height: 32px; padding: 0 12px; font-size: 13px; }
.rw-btn-xs { height: 26px; padding: 0 9px; font-size: 12px; }
.rw-btn-primary { background: var(--rw-pine); border-color: var(--rw-pine); color: #fff; }
.rw-btn-primary:hover:not(:disabled) { background: var(--rw-pine-hover, #005471); border-color: var(--rw-pine-hover, #005471); color: #fff; }
.rw-btn-pine-outline { border-color: var(--rw-pine-border); color: var(--rw-pine); background: var(--rw-pine-bg); }

.rw-icon-act {
  width: 28px; height: 28px; display: grid; place-items: center; margin-right: 6px;
  border: 0; border-radius: 4px; background: transparent; color: var(--rw-text-muted); cursor: pointer;
}
.rw-icon-act:hover { background: var(--rw-hover); color: var(--rw-text); }

.rw-sub-empty { display: flex; align-items: center; justify-content: center; padding: 28px 16px; color: var(--rw-text-muted); font-size: 13px; flex: 1; }
.rw-sub-empty-col { flex-direction: column; gap: 8px; text-align: center; }
.rw-empty-lg { padding: 52px 18px; }
.rw-empty-ic { font-size: 32px; color: var(--rw-text-muted); opacity: 0.7; }
.rw-mono { font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace; }
.rw-muted { color: var(--rw-text-muted); }
.rw-spin { animation: rw-spin-rot 0.9s linear infinite; }
@keyframes rw-spin-rot { from { transform: rotate(0deg); } to { transform: rotate(360deg); } }

.rw-drawer-form { display: flex; flex-direction: column; gap: 16px; }
.rw-field { display: flex; flex-direction: column; gap: 6px; }
.rw-field label { font-size: 13px; font-weight: 600; color: var(--rw-text); }
.rw-field-hint { font-size: 12px; color: var(--rw-text-muted); line-height: 1.5; }
.rw-switch-field { flex-direction: row; align-items: center; justify-content: space-between; gap: 12px; }
.rw-uri-preview {
  display: flex; flex-direction: column; gap: 4px; padding: 10px 12px; border-radius: 4px;
  border: 1px solid var(--rw-border); background: var(--rw-banner); font-size: 12px;
}
.rw-uri-preview code { color: var(--rw-pine); font-weight: 600; word-break: break-all; }
.rw-drawer-foot { display: flex; align-items: center; justify-content: flex-end; gap: 8px; padding-top: 12px; border-top: 1px solid var(--rw-divider); }

.rw-guide-body { display: flex; flex-direction: column; gap: 14px; }
.rw-guide-tip {
  display: flex; align-items: flex-start; gap: 10px; padding: 12px 14px; border-radius: 6px;
  border: 1px solid var(--rw-pine-border); background: var(--rw-pine-bg); color: var(--rw-text); font-size: 12.5px; line-height: 1.5;
}
.rw-guide-tip > i { font-size: 18px; color: var(--rw-pine); margin-top: 2px; flex: none; }
.rw-guide-tip p { margin: 4px 0 8px; color: var(--rw-text-2); }
.rw-cmd-card { display: flex; flex-direction: column; gap: 6px; }
.rw-cmd-head { display: flex; align-items: center; justify-content: space-between; font-size: 12.5px; font-weight: 600; color: var(--rw-text); }
.rw-code-block {
  margin: 0; padding: 10px 12px; border-radius: 4px; border: 1px solid var(--rw-border);
  background: var(--rw-banner); color: var(--rw-text); font-size: 12px; white-space: pre-wrap; word-break: break-all;
}

.rw-detail-drawer { display: flex; flex-direction: column; gap: 18px; min-height: 220px; }
.rw-kv-list { margin: 0; display: flex; flex-direction: column; gap: 10px; }
.rw-kv-list > div { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding-bottom: 8px; border-bottom: 1px solid var(--rw-divider); }
.rw-kv-list dt { font-size: 12.5px; color: var(--rw-text-muted); }
.rw-kv-list dd { margin: 0; font-size: 13px; color: var(--rw-text); text-align: right; }
.rw-layers-section { display: flex; flex-direction: column; gap: 8px; }
.rw-layers-section h4 { margin: 0; font-size: 13.5px; font-weight: 600; color: var(--rw-text); }

@media (max-width: 1100px) {
  .rw-kpi-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .rw-ocir-split { grid-template-columns: 1fr; }
}
@media (max-width: 640px) {
  .rw-kpi-grid { grid-template-columns: 1fr; }
}
</style>
