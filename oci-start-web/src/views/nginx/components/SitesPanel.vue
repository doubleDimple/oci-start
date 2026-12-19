<script setup lang="ts">
import { reactive } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { deleteSite, nginxErrorMessage, nginxValidationFailure, probeSite, toggleSite, type Site } from '@/api/nginx'
import GhostBtn from '@/components/GhostBtn.vue'
import MobileRecordCard from '@/components/MobileRecordCard.vue'
import MobileRecordList from '@/components/MobileRecordList.vue'
import { mobileTone, useNginx, useNginxText, type Tone } from '../useNginx'

defineProps<{ items: Site[]; loading: boolean; loaded: boolean; filtered: boolean; compact: boolean }>()
defineEmits<{ clearSearch: [] }>()
const { n, text, siteTone, daysTone, enumLabel } = useNginxText()
const store = useNginx()
const busy = reactive<Record<number, 'toggle' | 'probe' | 'delete' | undefined>>({})
const probes = reactive<Record<number, { label: string; tone: Tone }>>({})
const typeIcon = { PROXY: 'i-mdi-swap-horizontal', STATIC: 'i-mdi-folder-outline', REDIRECT: 'i-mdi-arrow-top-right' } as const
const siteTypes = ['PROXY', 'STATIC', 'REDIRECT'] as const

function onSiteAction(command: string, site: Site) {
  if (command === 'logs') store.openSiteLogs(site)
  if (command === 'probe' && site.siteType === 'PROXY') void probe(site)
  if (command === 'delete') void remove(site)
}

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
  <div class="nginx-sites-panel">
    <div v-if="loaded && !items.length" class="nginx-empty" role="status">
      <template v-if="filtered">
        <div class="nginx-empty-art" aria-hidden="true"><i class="i-mdi-magnify" /></div>
        <p>{{ n('sites.noMatches') }}</p>
        <button type="button" class="nginx-text-btn" @click="$emit('clearSearch')">{{ n('toolbar.clearSearch') }}</button>
      </template>
      <div v-else class="nginx-site-start">
        <p>{{ n('sites.empty') }}</p>
        <small>{{ n('sites.emptyHint') }}</small>
        <div class="nginx-starter-list">
          <button v-for="type in siteTypes" :key="type" type="button" class="nginx-starter" @click="store.openSite(null, type)">
            <i :class="typeIcon[type]" aria-hidden="true" />
            <span>
              <strong>{{ n(`siteType.${type}`) }}</strong>
              <small>{{ n(`sites.starter.${type}`) }}</small>
            </span>
            <i class="i-mdi-chevron-right" aria-hidden="true" />
          </button>
          <button type="button" class="nginx-starter" @click="store.openProvision()">
            <i class="i-mdi-lightning-bolt-outline" aria-hidden="true" />
            <span>
              <strong>{{ n('toolbar.provision') }}</strong>
              <small>{{ n('sites.starter.provisionDesc') }}</small>
            </span>
            <i class="i-mdi-chevron-right" aria-hidden="true" />
          </button>
        </div>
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
          <th scope="col">
            <div class="nginx-site-route"><span>{{ n('sites.domain') }}</span><span>{{ n('sites.target') }}</span></div>
          </th>
          <th scope="col">
            <div class="nginx-site-network"><span>HTTPS</span><span>Cloudflare</span></div>
          </th>
          <th scope="col">{{ n('sites.status') }}</th>
          <th scope="col">{{ n('sites.enabled') }}</th>
          <th scope="col">{{ n('common.actions') }}</th>
        </tr></thead>
        <tbody v-if="!loaded && loading">
          <tr v-for="row in 4" :key="row" class="is-skeleton" aria-hidden="true"><td v-for="cell in 5" :key="cell"><span class="nginx-skeleton" /></td></tr>
        </tbody>
        <TransitionGroup v-else tag="tbody" name="nginx-row">
          <tr v-for="site in items" :key="site.id" data-motion-row :class="{ 'is-disabled': !site.enabled }">
            <td>
              <div class="nginx-site-route">
                <div class="nginx-site-identity">
                  <i class="nginx-type-icon" :class="typeIcon[site.siteType]" aria-hidden="true" />
                  <div class="nginx-site-name">
                    <div class="nginx-domain">
                      <a :href="url(site)" target="_blank" rel="noopener noreferrer" :title="site.domain" :aria-label="`${n('sites.open')} ${site.domain}`">
                        <span class="nginx-truncate">{{ site.domain }}</span>
                        <i class="i-mdi-open-in-new" aria-hidden="true" />
                      </a>
                      <span v-if="site.aliases.length" class="nginx-count" :title="site.aliases.join('\n')">
                        +{{ site.aliases.length }}
                        <span class="nginx-visually-hidden">{{ n('sites.aliases') }} {{ site.aliases.join(', ') }}</span>
                      </span>
                    </div>
                    <small class="nginx-sub nginx-truncate" :title="site.remark || undefined">{{ n(`siteType.${site.siteType}`) }}<template v-if="site.remark"> · {{ site.remark }}</template></small>
                  </div>
                </div>
                <div class="nginx-site-target">
                  <span class="nginx-truncate nginx-mono" :title="target(site)">{{ target(site) }}</span>
                  <Transition name="nginx-fade">
                    <small v-if="probes[site.id]" class="nginx-badge" :class="`is-${probes[site.id]!.tone}`" :title="probes[site.id]!.label">{{ probes[site.id]!.label }}</small>
                  </Transition>
                </div>
              </div>
            </td>
            <td>
              <div class="nginx-site-network">
                <span class="nginx-site-https" :class="`is-${https(site).tone}`">
                  <i :class="site.httpsEnabled ? 'i-mdi-lock-outline' : 'i-mdi-lock-open-variant-outline'" aria-hidden="true" />
                  {{ https(site).label }}
                </span>
                <span class="nginx-site-cf">
                  <i v-if="site.cfProxied != null" :class="site.cfProxied ? 'i-mdi-cloud' : 'i-mdi-cloud-outline'" aria-hidden="true" />
                  {{ cloudflare(site) }}
                </span>
              </div>
            </td>
            <td><span class="nginx-status" :class="`is-${siteTone(site.status)}`">{{ n(`siteStatus.${site.status}`) }}</span></td>
            <td><el-switch :model-value="site.enabled" :loading="busy[site.id] === 'toggle'" :aria-label="`${n('sites.enabled')} ${site.domain}`" @update:model-value="value => toggle(site, !!value)" /></td>
            <td>
              <div class="nginx-row-actions">
                <button type="button" class="nginx-text-btn" @click="store.openSite(site)">{{ n('common.edit') }}</button>
                <el-dropdown trigger="click" placement="bottom-end" @command="onSiteAction($event, site)">
                  <button type="button" class="nginx-site-more" :title="n('sites.more')" :aria-label="`${n('sites.more')} ${site.domain}`">
                    <span v-if="busy[site.id] === 'probe' || busy[site.id] === 'delete'" class="nginx-spinner" aria-hidden="true" />
                    <i v-else class="i-mdi-dots-horizontal" aria-hidden="true" />
                  </button>
                  <template #dropdown>
                    <el-dropdown-menu class="nginx-site-menu">
                      <el-dropdown-item command="logs"><i class="i-mdi-text-box-outline" aria-hidden="true" />{{ n('sites.logs') }}</el-dropdown-item>
                      <el-dropdown-item v-if="site.siteType === 'PROXY'" command="probe" :disabled="!!busy[site.id]"><i class="i-mdi-pulse" aria-hidden="true" />{{ n('sites.probe') }}</el-dropdown-item>
                      <el-dropdown-item command="delete" class="nginx-site-delete" divided :disabled="!!busy[site.id]"><i class="i-mdi-trash-can-outline" aria-hidden="true" />{{ n('common.delete') }}</el-dropdown-item>
                    </el-dropdown-menu>
                  </template>
                </el-dropdown>
              </div>
            </td>
          </tr>
        </TransitionGroup>
      </table>
    </div>
  </div>
</template>
