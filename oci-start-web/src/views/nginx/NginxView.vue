<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import GhostBtn from '@/components/GhostBtn.vue'
import PrimaryBtn from '@/components/PrimaryBtn.vue'
import { useCompactViewport } from '@/composables/useCompactViewport'
import { usePageMotion } from '@/composables/usePageMotion'
import { createNginxStore, NGINX_TABS, provideNginx, useNginxText, type NginxTab } from './useNginx'
import AcmeSettingsDialog from './components/AcmeSettingsDialog.vue'
import CertificateDialog from './components/CertificateDialog.vue'
import CertificatesPanel from './components/CertificatesPanel.vue'
import LogViewer from './components/LogViewer.vue'
import NginxBetaDialog from './components/NginxBetaDialog.vue'
import NginxSetupCard from './components/NginxSetupCard.vue'
import NginxStatusStrip from './components/NginxStatusStrip.vue'
import ProvisionDrawer from './components/ProvisionDrawer.vue'
import ServicePanel from './components/ServicePanel.vue'
import SiteDrawer from './components/SiteDrawer.vue'
import SitesPanel from './components/SitesPanel.vue'
import StreamDrawer from './components/StreamDrawer.vue'
import StreamsPanel from './components/StreamsPanel.vue'
import './nginx.scss'

const props = defineProps<{ tab?: NginxTab }>()
const route = useRoute()
const router = useRouter()
const compact = useCompactViewport()
const store = createNginxStore()
provideNginx(store)
const { n } = useNginxText()

const root = ref<HTMLElement | null>(null)
const servicePanel = ref<InstanceType<typeof ServicePanel> | null>(null)
const betaDialog = ref<InstanceType<typeof NginxBetaDialog> | null>(null)
const { revealRows } = usePageMotion(root)

function parseTab(raw: unknown): NginxTab {
  const value = Array.isArray(raw) ? raw[0] : raw
  return typeof value === 'string' && (NGINX_TABS as string[]).includes(value) ? (value as NginxTab) : 'sites'
}

const activeTab = computed<NginxTab>(() => props.tab ?? parseTab(route.query.tab))
const siteQuery = ref('')
const certQuery = ref('')
const certFilter = ref<'all' | 'expiring'>(route.query.filter === 'expiring' ? 'expiring' : 'all')
const streamQuery = ref('')
const acmeOpen = ref(false)

const status = computed(() => store.status.value)
const needsSetup = computed(() => !!status.value && (!status.value.installed || !!status.value.problem))
const showRuntimeBanner = computed(() => needsSetup.value && activeTab.value !== 'certs')
const setupHasPrimary = computed(() => {
  const current = status.value
  if (!current || !showRuntimeBanner.value) return false
  return current.problem === 'CONTAINER_EXITED'
    || current.problem === 'INCLUDE_MISSING'
    || (!current.installed && current.canInstall)
})

const expiringCount = computed(() => {
  if (store.certificatesState.value.loaded) {
    return store.certificates.value.filter(cert =>
      cert.status === 'EXPIRING_SOON' || cert.status === 'EXPIRED' || (cert.daysLeft != null && cert.daysLeft < 30),
    ).length
  }
  return status.value?.expiringCertificates ?? 0
})

const filteredSites = computed(() => {
  const needle = siteQuery.value.trim().toLowerCase()
  if (!needle) return store.sites.value
  return store.sites.value.filter(site => [
    site.domain,
    ...site.aliases,
    site.targetUrl || '',
    site.staticRoot || '',
    site.redirectUrl || '',
    site.remark || '',
  ].some(field => field.toLowerCase().includes(needle)))
})

const filteredCerts = computed(() => {
  const needle = certQuery.value.trim().toLowerCase()
  return store.certificates.value.filter(cert => {
    if (certFilter.value === 'expiring') {
      const expiring = cert.status === 'EXPIRING_SOON' || cert.status === 'EXPIRED' || (cert.daysLeft != null && cert.daysLeft < 30)
      if (!expiring) return false
    }
    if (!needle) return true
    return [cert.domain, ...cert.domains, cert.issuer || ''].some(field => field.toLowerCase().includes(needle))
  })
})

const filteredStreams = computed(() => {
  const needle = streamQuery.value.trim().toLowerCase()
  if (!needle) return store.streams.value
  return store.streams.value.filter(rule => [
    rule.name,
    String(rule.listenPort),
    rule.protocol,
    ...rule.servers.map(server => server.address),
    rule.remark || '',
  ].some(field => field.toLowerCase().includes(needle)))
})

const activeRefreshing = computed(() => {
  if (activeTab.value === 'sites') return store.sitesState.value.loading
  if (activeTab.value === 'certs') return store.certificatesState.value.loading
  if (activeTab.value === 'streams') return store.streamsState.value.loading
  return store.statusLoading.value
})

async function ensureTabLoaded(tab: NginxTab) {
  if (tab === 'sites' && !store.sitesState.value.loaded && !store.sitesState.value.loading) {
    await store.reloadSites()
    revealRows()
  } else if (tab === 'certs' && !store.certificatesState.value.loaded && !store.certificatesState.value.loading) {
    await store.reloadCertificates()
    revealRows()
  } else if (tab === 'streams' && !store.streamsState.value.loaded && !store.streamsState.value.loading) {
    await store.reloadStreams()
    revealRows()
  }
}

function handleJump(target: 'sites' | 'certs' | 'expiring' | 'service') {
  if (target === 'sites') void router.push('/ssl/nginx/sites')
  else if (target === 'service') void router.push('/ssl/nginx/service')
  else if (target === 'certs') {
    certFilter.value = 'all'
    void router.push('/ssl/nginx/certs')
  } else {
    certFilter.value = 'expiring'
    void router.push({ path: '/ssl/nginx/certs', query: { filter: 'expiring' } })
  }
}

async function refreshCurrent() {
  const tasks: Promise<unknown>[] = [store.refreshStatus()]
  if (activeTab.value === 'sites') tasks.push(store.reloadSites())
  else if (activeTab.value === 'certs') tasks.push(store.reloadCertificates())
  else if (activeTab.value === 'streams') tasks.push(store.reloadStreams())
  else servicePanel.value?.reload()
  await Promise.all(tasks)
  revealRows()
}

function openAcme() {
  if (acmeOpen.value) return
  acmeOpen.value = true
  store.extraOverlays.value += 1
}
function closeAcme() {
  if (!acmeOpen.value) return
  acmeOpen.value = false
  store.extraOverlays.value = Math.max(0, store.extraOverlays.value - 1)
}

watch(() => route.query.filter, value => {
  certFilter.value = value === 'expiring' ? 'expiring' : 'all'
})

watch(activeTab, tab => {
  void ensureTabLoaded(tab)
})

watch(needsSetup, (blocked, wasBlocked) => {
  if (wasBlocked && !blocked) {
    if (activeTab.value === 'streams') void store.reloadStreams()
    else if (activeTab.value === 'service') servicePanel.value?.reload()
  }
})

onMounted(async () => {
  await Promise.all([
    store.refreshStatus(),
    ensureTabLoaded(activeTab.value),
  ])
  revealRows()
})
</script>

<template>
  <section ref="root" class="nginx-page" :class="{ 'nginx-sites-page': activeTab === 'sites' }" :aria-label="n(`tabs.${activeTab}`)">
    <header class="nginx-bar">
      <div class="nginx-bar-left">
        <template v-if="activeTab === 'sites'">
          <label class="nginx-search">
            <i class="i-mdi-magnify" aria-hidden="true" />
            <input v-model="siteQuery" type="search" :placeholder="n('toolbar.searchSites')" :aria-label="n('toolbar.searchSites')" autocomplete="off" spellcheck="false">
            <button v-if="siteQuery" type="button" class="nginx-search-clear" :title="n('toolbar.clearSearch')" :aria-label="n('toolbar.clearSearch')" @click="siteQuery = ''">
              <i class="i-mdi-close" aria-hidden="true" />
            </button>
          </label>
        </template>

        <template v-else-if="activeTab === 'certs'">
          <label class="nginx-search">
            <i class="i-mdi-magnify" aria-hidden="true" />
            <input v-model="certQuery" type="search" :placeholder="n('toolbar.searchCerts')" :aria-label="n('toolbar.searchCerts')" autocomplete="off" spellcheck="false">
            <button v-if="certQuery" type="button" class="nginx-search-clear" :title="n('toolbar.clearSearch')" :aria-label="n('toolbar.clearSearch')" @click="certQuery = ''">
              <i class="i-mdi-close" aria-hidden="true" />
            </button>
          </label>
          <button
            type="button"
            class="nginx-filter-pill"
            :class="{ 'is-warning': expiringCount > 0 }"
            :aria-pressed="certFilter === 'expiring'"
            @click="certFilter = certFilter === 'expiring' ? 'all' : 'expiring'"
          >
            <i class="i-mdi-clock-alert-outline" aria-hidden="true" />
            {{ expiringCount > 0 ? n('toolbar.filterExpiringCount', { count: expiringCount }) : n('toolbar.filterExpiring') }}
          </button>
        </template>

        <template v-else-if="activeTab === 'streams'">
          <label class="nginx-search">
            <i class="i-mdi-magnify" aria-hidden="true" />
            <input v-model="streamQuery" type="search" :placeholder="n('toolbar.searchStreams')" :aria-label="n('toolbar.searchStreams')" autocomplete="off" spellcheck="false">
            <button v-if="streamQuery" type="button" class="nginx-search-clear" :title="n('toolbar.clearSearch')" :aria-label="n('toolbar.clearSearch')" @click="streamQuery = ''">
              <i class="i-mdi-close" aria-hidden="true" />
            </button>
          </label>
        </template>

        <template v-else>
          <NginxStatusStrip @jump="handleJump" />
          <button
            type="button"
            class="nginx-beta-trigger"
            :title="n('beta.chipTitle')"
            :aria-label="n('beta.chipTitle')"
            @click="betaDialog?.open()"
          >
            <svg class="nginx-beta-svg" viewBox="0 0 18 18" fill="none" aria-hidden="true">
              <path d="M6.75 3.25H11.25M7.5 3.25V7L4.2 12.6C3.78 13.32 4.3 14.25 5.14 14.25H12.86C13.7 14.25 14.22 13.32 13.8 12.6L10.5 7V3.25" stroke="currentColor" stroke-width="1.45" stroke-linecap="round" stroke-linejoin="round" />
              <path d="M5.6 10.95C7.1 10.2 8.7 11.55 10.2 10.95C11.15 10.55 11.9 10.6 12.4 10.95L13.15 12.25C13.4 12.68 13.09 13.2 12.6 13.2H5.4C4.91 13.2 4.6 12.68 4.85 12.25L5.6 10.95Z" fill="currentColor" fill-opacity="0.28" />
            </svg>
            <span>{{ n('beta.chip') }}</span>
          </button>
        </template>
      </div>

      <div class="nginx-bar-right">
        <button
          v-if="activeTab === 'certs' || activeTab === 'streams'"
          type="button"
          class="nginx-beta-trigger"
          :title="n('beta.chipTitle')"
          :aria-label="n('beta.chipTitle')"
          @click="betaDialog?.open()"
        >
          <svg class="nginx-beta-svg" viewBox="0 0 18 18" fill="none" aria-hidden="true">
            <path d="M6.75 3.25H11.25M7.5 3.25V7L4.2 12.6C3.78 13.32 4.3 14.25 5.14 14.25H12.86C13.7 14.25 14.22 13.32 13.8 12.6L10.5 7V3.25" stroke="currentColor" stroke-width="1.45" stroke-linecap="round" stroke-linejoin="round" />
            <path d="M5.6 10.95C7.1 10.2 8.7 11.55 10.2 10.95C11.15 10.55 11.9 10.6 12.4 10.95L13.15 12.25C13.4 12.68 13.09 13.2 12.6 13.2H5.4C4.91 13.2 4.6 12.68 4.85 12.25L5.6 10.95Z" fill="currentColor" fill-opacity="0.28" />
          </svg>
          <span>{{ n('beta.chip') }}</span>
        </button>
        <template v-if="activeTab === 'certs' || activeTab === 'streams'">
          <NginxStatusStrip @jump="handleJump" />
          <span class="nginx-bar-divider" aria-hidden="true" />
        </template>

        <div class="nginx-toolbar">
          <button
            type="button"
            class="nginx-icon-btn"
            :disabled="activeRefreshing"
            :title="n('common.refresh')"
            :aria-label="n('common.refresh')"
            @click="refreshCurrent"
          >
            <span v-if="activeRefreshing" class="nginx-spinner" aria-hidden="true" />
            <i v-else class="i-mdi-refresh" aria-hidden="true" />
          </button>

          <div v-if="activeTab === 'sites'" class="nginx-site-actions">
            <GhostBtn @click="store.openProvision()">
              <i class="i-mdi-lightning-bolt" aria-hidden="true" />{{ n('toolbar.provision') }}
            </GhostBtn>
            <component :is="setupHasPrimary ? GhostBtn : PrimaryBtn" @click="store.openSite(null)">
              <i class="i-mdi-plus" aria-hidden="true" />{{ n('toolbar.newSite') }}
            </component>
          </div>

          <template v-else-if="activeTab === 'certs'">
            <GhostBtn @click="openAcme">
              <i class="i-mdi-cog-outline" aria-hidden="true" />{{ n('toolbar.acmeSettings') }}
            </GhostBtn>
            <PrimaryBtn @click="store.openCertificate({ domains: [] })">
              <i class="i-mdi-plus" aria-hidden="true" />{{ n('toolbar.issueCert') }}
            </PrimaryBtn>
          </template>

          <template v-else-if="activeTab === 'streams'">
            <GhostBtn v-if="setupHasPrimary" :disabled="status?.installed && status?.streamSupported === false" @click="store.openStream(null)">
              <i class="i-mdi-plus" aria-hidden="true" />{{ n('toolbar.newStream') }}
            </GhostBtn>
            <PrimaryBtn v-else :disabled="status?.installed && status?.streamSupported === false" @click="store.openStream(null)">
              <i class="i-mdi-plus" aria-hidden="true" />{{ n('toolbar.newStream') }}
            </PrimaryBtn>
          </template>
        </div>
      </div>
    </header>

    <!-- Scrollable full-height body -->
    <div class="nginx-body">
      <NginxSetupCard v-if="showRuntimeBanner && status" :status="status" />

      <div v-if="activeTab === 'sites'" v-loading="store.sitesState.value.loading" class="nginx-tab-pane">
        <div v-if="store.sitesState.value.error" class="nginx-banner-slot">
          <div class="nginx-inline-note is-error" role="alert">
            <i class="i-mdi-alert-circle-outline" aria-hidden="true" />
            <span>{{ store.sitesState.value.error }}</span>
            <GhostBtn @click="store.reloadSites()">{{ n('common.retry') }}</GhostBtn>
          </div>
        </div>
        <SitesPanel
          :items="filteredSites"
          :loading="store.sitesState.value.loading"
          :loaded="store.sitesState.value.loaded"
          :filtered="!!siteQuery.trim()"
          :compact="compact"
          @clear-search="siteQuery = ''"
        />
      </div>

      <div v-else-if="activeTab === 'certs'" v-loading="store.certificatesState.value.loading" class="nginx-tab-pane">
        <div v-if="store.certificatesState.value.error" class="nginx-banner-slot">
          <div class="nginx-inline-note is-error" role="alert">
            <i class="i-mdi-alert-circle-outline" aria-hidden="true" />
            <span>{{ store.certificatesState.value.error }}</span>
            <GhostBtn @click="store.reloadCertificates()">{{ n('common.retry') }}</GhostBtn>
          </div>
        </div>
        <CertificatesPanel
          :items="filteredCerts"
          :loading="store.certificatesState.value.loading"
          :loaded="store.certificatesState.value.loaded"
          :filtered="!!certQuery.trim() || certFilter === 'expiring'"
          :compact="compact"
        />
      </div>

      <div v-else-if="activeTab === 'streams'" v-loading="store.streamsState.value.loading" class="nginx-tab-pane">
        <div v-if="status?.installed && !status.streamSupported" class="nginx-banner-slot">
          <div class="nginx-inline-note is-warning" role="status">
            <i class="i-mdi-alert-outline" aria-hidden="true" />
            <span class="nginx-pre">{{ status.streamProblem || n('streams.unsupported') }}</span>
          </div>
        </div>
        <div v-if="store.streamsState.value.error" class="nginx-banner-slot">
          <div class="nginx-inline-note is-error" role="alert">
            <i class="i-mdi-alert-circle-outline" aria-hidden="true" />
            <span>{{ store.streamsState.value.error }}</span>
            <GhostBtn @click="store.reloadStreams()">{{ n('common.retry') }}</GhostBtn>
          </div>
        </div>
        <StreamsPanel
          :items="filteredStreams"
          :loading="store.streamsState.value.loading"
          :loaded="store.streamsState.value.loaded"
          :filtered="!!streamQuery.trim()"
          :compact="compact"
          :supported="!status?.installed || status?.streamSupported !== false"
        />
      </div>

      <div v-else class="nginx-tab-pane">
        <ServicePanel ref="servicePanel" :primary-taken="setupHasPrimary" />
      </div>
    </div>

    <footer v-if="activeTab === 'sites'" class="nginx-site-runtime">
      <NginxStatusStrip @jump="handleJump" />
      <button type="button" class="nginx-site-beta" :title="n('beta.chipTitle')" :aria-label="n('beta.chipTitle')" @click="betaDialog?.open()">
        <i class="i-mdi-flask-outline" aria-hidden="true" />{{ n('beta.chip') }}
      </button>
    </footer>

    <!-- Drawers & Dialogs -->
    <NginxBetaDialog ref="betaDialog" />
    <SiteDrawer
      v-if="store.siteDrawer.value"
      :site="store.siteDrawer.value.site"
      :initial-type="store.siteDrawer.value.initialType"
      :compact="compact"
      @closed="store.siteDrawer.value = null"
    />
    <ProvisionDrawer
      v-if="store.provisionOpen.value"
      :compact="compact"
      @closed="store.provisionOpen.value = false"
    />
    <CertificateDialog
      v-if="store.certificateDialog.value"
      :request="store.certificateDialog.value"
      @closed="store.certificateDialog.value = null"
    />
    <StreamDrawer
      v-if="store.streamDrawer.value"
      :rule="store.streamDrawer.value.rule"
      :compact="compact"
      @closed="store.streamDrawer.value = null"
    />
    <AcmeSettingsDialog
      v-if="acmeOpen"
      @closed="closeAcme"
    />
    <el-dialog
      :model-value="!!store.siteLogs.value"
      class="nginx-dialog is-logs"
      width="840px"
      align-center
      append-to-body
      :title="store.siteLogs.value ? n('sites.logsTitle', { domain: store.siteLogs.value.domain }) : ''"
      @update:model-value="open => { if (!open) store.siteLogs.value = null }"
    >
      <LogViewer v-if="store.siteLogs.value" :site-id="store.siteLogs.value.id" height="440px" />
    </el-dialog>
  </section>
</template>
