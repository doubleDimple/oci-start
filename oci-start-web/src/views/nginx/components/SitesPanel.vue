<script setup lang="ts">
import { reactive } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { deleteSite, nginxErrorMessage, nginxValidationFailure, probeSite, toggleSite, type Site } from '@/api/nginx'
import GhostBtn from '@/components/GhostBtn.vue'
import MobileRecordCard from '@/components/MobileRecordCard.vue'
import MobileRecordList from '@/components/MobileRecordList.vue'
import { mobileTone, useNginx, useNginxText, type Tone } from '../useNginx'

defineProps<{ items: Site[]; loading: boolean; loaded: boolean; filtered: boolean; compact: boolean }>()
const { n, text, siteTone, daysTone, enumLabel } = useNginxText()
const store = useNginx()
const busy = reactive<Record<number, 'toggle' | 'probe' | 'delete' | undefined>>({})
const probes = reactive<Record<number, { label: string; tone: Tone }>>({})
const typeIcon = { PROXY: 'i-mdi-swap-horizontal', STATIC: 'i-mdi-folder-outline', REDIRECT: 'i-mdi-arrow-top-right' } as const

function url(site: Site) { return `${site.httpsEnabled ? 'https' : 'http'}://${site.domain.replace(/^\*\./, 'www.')}` }
function target(site: Site) {
  if (site.siteType === 'STATIC') return site.staticRoot || n('siteType.STATIC')
  if (site.siteType === 'REDIRECT') return `${site.redirectCode} → ${text(site.redirectUrl)}`
  if (site.loadBalance?.enabled) return n('sites.balanced', { count: site.loadBalance.servers.length, method: enumLabel('method', site.loadBalance.method) })
  return text(site.targetUrl)
}
function https(site: Site): { label: string; tone: Tone } {
  if (!site.httpsEnabled) return { label: n('sites.httpsOff'), tone: 'neutral' }
  const cert = site.certificate
  if (!cert || cert.status === 'ERROR' || cert.status === 'EXPIRED' || cert.status === 'PENDING') return { label: n('sites.certProblem'), tone: 'danger' }
  return { label: cert.daysLeft != null ? n('certs.daysLeft', { days: cert.daysLeft }) : n('sites.httpsOn'), tone: daysTone(cert.daysLeft) }
}
function cloudflare(site: Site) {
  return site.cfProxied === true ? n('sites.cfProxied') : site.cfProxied === false ? n('sites.cfDnsOnly') : '—'
}
function failureText(cause: unknown) {
  const failure = nginxValidationFailure(cause)
  return failure ? `${n('validation.title')}: ${failure.errorLine?.message || failure.nginxOutput.split('\n')[0]}` : nginxErrorMessage(cause, n('common.failed'))
}

async function toggle(site: Site, enabled: boolean) {
  if (busy[site.id]) return
  busy[site.id] = 'toggle'
  const previous = { ...site }
  store.upsertSite({ ...site, enabled, status: enabled ? 'PENDING' : 'DISABLED' }) // optimistic
  try {
    store.upsertSite(await toggleSite(site.id, enabled, { silent: true }))
    ElMessage.success(n(enabled ? 'sites.enabledToast' : 'sites.disabledToast', { domain: site.domain }))
  } catch (cause) {
    store.upsertSite(previous)
    ElMessage.error(failureText(cause))
  } finally { busy[site.id] = undefined }
}
async function probe(site: Site) {
  if (busy[site.id]) return
  busy[site.id] = 'probe'
  try {
    const result = await probeSite(site.id, { silent: true })
    const label = result.reachable
      ? n('sites.probeOk', { ms: result.latencyMs ?? '—', code: result.statusCode ?? '—' })
      : n('sites.probeFail', { error: result.error || '—' })
    probes[site.id] = { label, tone: result.reachable ? ((result.latencyMs ?? 0) > 800 ? 'warning' : 'success') : 'danger' }
    ;(result.reachable ? ElMessage.success : ElMessage.warning)(`${site.domain} · ${label}`)
  } catch (cause) {
    ElMessage.error(nginxErrorMessage(cause, n('common.failed')))
  } finally { busy[site.id] = undefined }
}
async function remove(site: Site) {
  try {
    await ElMessageBox.confirm(n('sites.deleteConfirm', { domain: site.domain }), n('sites.deleteTitle'), {
      type: 'warning', confirmButtonText: n('common.delete'), cancelButtonText: n('common.cancel'), confirmButtonClass: 'el-button--danger',
    })
  } catch { return }
  busy[site.id] = 'delete'
  try {
    await deleteSite(site.id, { silent: true })
    store.removeSite(site.id)
    ElMessage.success(n('sites.deleted', { domain: site.domain }))
  } catch (cause) {
    ElMessage.error(failureText(cause))
  } finally { busy[site.id] = undefined }
}
</script>

<template>
  <div class="nginx-panel">
    <div v-if="loaded && !items.length" class="nginx-empty" role="status">
      <div class="nginx-empty-art" aria-hidden="true"><i class="i-mdi-web" /></div>
      <p>{{ n(filtered ? 'sites.noMatches' : 'sites.empty') }}</p>
      <small v-if="!filtered">{{ n('sites.emptyHint') }}</small>
      <div v-if="!filtered" class="nginx-starter-grid">
        <button type="button" class="nginx-starter-card is-accent" @click="store.openProvision()">
          <span class="nginx-starter-icon" aria-hidden="true"><i class="i-mdi-lightning-bolt" /></span>
          <span class="nginx-starter-copy">
            <strong>{{ n('sites.starter.provisionTitle') }}</strong>
            <small>{{ n('sites.starter.provisionDesc') }}</small>
          </span>
          <i class="i-mdi-arrow-right nginx-starter-arrow" aria-hidden="true" />
        </button>
        <button type="button" class="nginx-starter-card" @click="store.openSite(null, 'PROXY')">
          <span class="nginx-starter-icon" aria-hidden="true"><i class="i-mdi-swap-horizontal" /></span>
          <span class="nginx-starter-copy">
            <strong>{{ n('sites.starter.proxyTitle') }}</strong>
            <small>{{ n('sites.starter.proxyDesc') }}</small>
          </span>
          <i class="i-mdi-arrow-right nginx-starter-arrow" aria-hidden="true" />
        </button>
        <button type="button" class="nginx-starter-card" @click="store.openSite(null, 'STATIC')">
          <span class="nginx-starter-icon" aria-hidden="true"><i class="i-mdi-folder-zip-outline" /></span>
          <span class="nginx-starter-copy">
            <strong>{{ n('sites.starter.staticTitle') }}</strong>
            <small>{{ n('sites.starter.staticDesc') }}</small>
          </span>
          <i class="i-mdi-arrow-right nginx-starter-arrow" aria-hidden="true" />
        </button>
      </div>
    </div>

    <MobileRecordList v-else-if="compact" drilldown list-id="nginx-sites" :record-keys="items.map(site => site.id)" :loading="loading">
      <MobileRecordCard v-for="site in items" :key="site.id" :record-key="site.id" :summary-title="site.domain" :summary-meta="target(site)"
        :summary-status="n(`siteStatus.${site.status}`)" :summary-tone="mobileTone(siteTone(site.status))">
        <template #identity><h3 class="mobile-record-title"><i :class="typeIcon[site.siteType]" aria-hidden="true" /> {{ site.domain }}</h3></template>
        <template #actions><el-switch :model-value="site.enabled" :loading="busy[site.id] === 'toggle'" :aria-label="n('sites.enabled')" @update:model-value="value => toggle(site, !!value)" /></template>
        <dl class="mobile-record-fields">
          <div class="mobile-record-wide"><dt>{{ n('sites.type') }}</dt><dd>{{ n(`siteType.${site.siteType}`) }}</dd></div>
          <div class="mobile-record-wide"><dt>{{ n('sites.target') }}</dt><dd class="nginx-mono">{{ target(site) }}</dd></div>
          <div v-if="site.aliases.length" class="mobile-record-wide"><dt>{{ n('sites.aliases') }}</dt><dd>{{ site.aliases.join(', ') }}</dd></div>
          <div><dt>HTTPS</dt><dd><span class="nginx-badge" :class="`is-${https(site).tone}`">{{ https(site).label }}</span></dd></div>
          <div><dt>Cloudflare</dt><dd>{{ cloudflare(site) }}</dd></div>
          <div><dt>{{ n('sites.status') }}</dt><dd><span class="nginx-status" :class="`is-${siteTone(site.status)}`">{{ n(`siteStatus.${site.status}`) }}</span></dd></div>
          <div v-if="probes[site.id]"><dt>{{ n('sites.probe') }}</dt><dd><span class="nginx-badge" :class="`is-${probes[site.id]!.tone}`">{{ probes[site.id]!.label }}</span></dd></div>
          <div v-if="site.remark" class="mobile-record-wide"><dt>{{ n('siteForm.remark') }}</dt><dd>{{ site.remark }}</dd></div>
        </dl>
        <template #footer>
          <div class="nginx-row-actions is-wrap">
            <a class="nginx-link-btn" :href="url(site)" target="_blank" rel="noopener noreferrer"><i class="i-mdi-open-in-new" aria-hidden="true" />{{ n('sites.open') }}</a>
            <GhostBtn @click="store.openSite(site)"><i class="i-mdi-pencil-outline" aria-hidden="true" />{{ n('common.edit') }}</GhostBtn>
            <GhostBtn @click="store.openSiteLogs(site)"><i class="i-mdi-text-box-outline" aria-hidden="true" />{{ n('sites.logs') }}</GhostBtn>
            <GhostBtn v-if="site.siteType === 'PROXY'" :loading="busy[site.id] === 'probe'" @click="probe(site)"><i class="i-mdi-pulse" aria-hidden="true" />{{ n('sites.probe') }}</GhostBtn>
            <GhostBtn danger :loading="busy[site.id] === 'delete'" @click="remove(site)"><i class="i-mdi-trash-can-outline" aria-hidden="true" />{{ n('common.delete') }}</GhostBtn>
          </div>
        </template>
      </MobileRecordCard>
    </MobileRecordList>

    <div v-else class="nginx-table-wrap">
      <table class="nginx-table is-sites" :aria-label="n('tabs.sites')">
        <thead><tr>
          <th scope="col">{{ n('sites.domain') }}</th><th scope="col">{{ n('sites.target') }}</th><th scope="col">HTTPS</th>
          <th scope="col">Cloudflare</th><th scope="col">{{ n('sites.status') }}</th><th scope="col">{{ n('sites.enabled') }}</th><th scope="col">{{ n('common.actions') }}</th>
        </tr></thead>
        <tbody v-if="!loaded && loading">
          <tr v-for="row in 4" :key="row" class="is-skeleton" aria-hidden="true"><td v-for="cell in 7" :key="cell"><span class="nginx-skeleton" /></td></tr>
        </tbody>
        <TransitionGroup v-else tag="tbody" name="nginx-row">
          <tr v-for="site in items" :key="site.id" data-motion-row :class="{ 'is-disabled': !site.enabled }">
            <td>
              <div class="nginx-domain">
                <i class="nginx-type-icon" :class="typeIcon[site.siteType]" :title="n(`siteType.${site.siteType}`)" aria-hidden="true" />
                <span class="nginx-truncate" :title="site.domain">{{ site.domain }}</span>
                <span v-if="site.aliases.length" class="nginx-count" :title="site.aliases.join('\n')">+{{ site.aliases.length }}</span>
                <a class="nginx-icon-btn is-ghost" :href="url(site)" target="_blank" rel="noopener noreferrer" :title="n('sites.open')" :aria-label="`${n('sites.open')} ${site.domain}`"><i class="i-mdi-open-in-new" aria-hidden="true" /></a>
              </div>
              <small v-if="site.remark" class="nginx-sub nginx-truncate" :title="site.remark">{{ site.remark }}</small>
            </td>
            <td>
              <span class="nginx-truncate nginx-mono" :title="target(site)">{{ target(site) }}</span>
              <Transition name="nginx-fade"><small v-if="probes[site.id]" class="nginx-badge" :class="`is-${probes[site.id]!.tone}`">{{ probes[site.id]!.label }}</small></Transition>
            </td>
            <td><span class="nginx-badge" :class="`is-${https(site).tone}`">{{ https(site).label }}</span></td>
            <td><span :class="{ 'nginx-cf-proxied': site.cfProxied === true }">{{ cloudflare(site) }}</span></td>
            <td><span class="nginx-status" :class="`is-${siteTone(site.status)}`">{{ n(`siteStatus.${site.status}`) }}</span></td>
            <td><el-switch :model-value="site.enabled" :loading="busy[site.id] === 'toggle'" :aria-label="`${n('sites.enabled')} ${site.domain}`" @update:model-value="value => toggle(site, !!value)" /></td>
            <td>
              <div class="nginx-row-actions">
                <button type="button" class="nginx-text-btn" @click="store.openSite(site)">{{ n('common.edit') }}</button>
                <button type="button" class="nginx-text-btn" @click="store.openSiteLogs(site)">{{ n('sites.logs') }}</button>
                <button v-if="site.siteType === 'PROXY'" type="button" class="nginx-text-btn" :disabled="!!busy[site.id]" @click="probe(site)"><span v-if="busy[site.id] === 'probe'" class="nginx-spinner" aria-hidden="true" />{{ n('sites.probe') }}</button>
                <button type="button" class="nginx-text-btn is-danger" :disabled="!!busy[site.id]" @click="remove(site)">{{ n('common.delete') }}</button>
              </div>
            </td>
          </tr>
        </TransitionGroup>
      </table>
    </div>
  </div>
</template>
