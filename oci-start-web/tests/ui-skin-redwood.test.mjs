import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import test from 'node:test'
import ts from 'typescript'

function transpileToDataUrl(source) {
  const { outputText } = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 },
  })
  return `data:text/javascript;base64,${Buffer.from(outputText).toString('base64')}`
}

test('useUiSkin defaults to oci-redwood, persists default, and cleanly toggles data-ui-skin attribute', async () => {
  const raw = await readFile(new URL('../src/composables/useUiSkin.ts', import.meta.url), 'utf8')
  const patched = raw.replace(
    /import\s*\{[^}]*\}\s*from\s*['"]vue['"]/,
    'const ref = v => ({ value: v }); const computed = fn => ({ get value() { return fn() } });',
  )

  const attrs = new Map()
  const storage = new Map()
  globalThis.document = {
    documentElement: {
      setAttribute(k, v) { attrs.set(k, v) },
      removeAttribute(k) { attrs.delete(k) },
    },
  }
  globalThis.localStorage = {
    getItem(k) { return storage.has(k) ? storage.get(k) : null },
    setItem(k, v) { storage.set(k, String(v)) },
  }

  const mod = await import(transpileToDataUrl(patched))
  assert.equal(mod.normalizeUiSkin('unknown'), 'oci-redwood')
  assert.equal(mod.normalizeUiSkin('default'), 'default')
  assert.equal(mod.normalizeUiSkin('oci-redwood'), 'oci-redwood')

  mod.applyStoredUiSkin()
  assert.equal(mod.uiSkin.value, 'oci-redwood')
  assert.equal(mod.isRedwoodSkin.value, true)
  assert.equal(attrs.get('data-ui-skin'), 'oci-redwood')

  mod.setUiSkin('default')
  assert.equal(mod.uiSkin.value, 'default')
  assert.equal(mod.isRedwoodSkin.value, false)
  assert.equal(attrs.has('data-ui-skin'), false)
  assert.equal(storage.get('oci_ui_skin'), 'default')

  mod.setUiSkin('oci-redwood')
  assert.equal(mod.uiSkin.value, 'oci-redwood')
  assert.equal(mod.isRedwoodSkin.value, true)
  assert.equal(attrs.get('data-ui-skin'), 'oci-redwood')
  assert.equal(storage.get('oci_ui_skin'), 'oci-redwood')
})

test('redwood pagination and home/extra region splitter enforce strict 5-per-page pagination', async () => {
  const raw = await readFile(
    new URL('../src/skins/oci-redwood/stores/useRedwoodScope.ts', import.meta.url),
    'utf8',
  )
  const stripped = raw
    .replace(/import[\s\S]*?from\s*['"][^'"]+['"]\s*\n/g, '')
    .replace(/export const useRedwoodScopeStore[\s\S]*$/m, '')
  const mod = await import(transpileToDataUrl(stripped))

  const parent = { id: '101', tenantId: 't1', userName: 'PAYG-Main', tenancyName: 'prod', region: 'ap-tokyo-1' }
  const regions = [
    parent,
    { id: '102', tenantId: 't1', userName: 'PAYG-Main', tenancyName: 'prod', region: 'ap-osaka-1' },
    { id: '103', tenantId: 't1', userName: 'PAYG-Main', tenancyName: 'prod', region: 'ap-singapore-1' },
    { id: '104', tenantId: 't1', userName: 'PAYG-Main', tenancyName: 'prod', region: 'us-sanjose-1' },
    { id: '105', tenantId: 't1', userName: 'PAYG-Main', tenancyName: 'prod', region: 'eu-frankfurt-1' },
    { id: '106', tenantId: 't1', userName: 'PAYG-Main', tenancyName: 'prod', region: 'uk-london-1' },
    { id: '107', tenantId: 't1', userName: 'PAYG-Main', tenancyName: 'prod', region: 'ap-seoul-1' },
  ]

  const split = mod.splitAccountRegions(parent, regions)
  assert.equal(split.home.id, '101')
  assert.equal(split.extras.length, 6)

  const page1 = mod.paginateFive(split.extras, 1)
  assert.equal(page1.paginated, true)
  assert.equal(page1.totalPages, 2)
  assert.equal(page1.items.length, 5)
  assert.equal(page1.items[0].region, 'ap-osaka-1')

  const page2 = mod.paginateFive(split.extras, 2)
  assert.equal(page2.items.length, 1)
  assert.equal(page2.items[0].region, 'ap-seoul-1')

  const small = mod.paginateFive(split.extras.slice(0, 5), 1)
  assert.equal(small.paginated, false)
  assert.equal(small.totalPages, 1)
  assert.equal(small.items.length, 5)

  assert.equal(
    mod.resolveKnownParentId('105', [parent], { '101': regions }, {}),
    '101',
    'child region id in regionsMap must resolve back to parent account id',
  )
  assert.equal(
    mod.resolveKnownParentId('999', [parent], {}, { '999': { id: '999', parenId: '101' } }),
    '101',
    'child region id in tenantDetailCache must resolve via parenId',
  )
  assert.equal(mod.resolveKnownParentId('101', [parent], {}, {}), '101')

  // Guard against JS Number rounding of 19-digit Java Snowflake Long parenId
  const snowParent = { id: '2121591346445783041', tenantId: 'ocid1.tenancy.oc1..abc', userName: 'dropshipgo', tenancyName: 'dropshipgo', region: '凤凰城' }
  const roundedNumber = Number('2121591346445783041') // 2121591346445783000 (unsafe)
  assert.equal(
    mod.resolveKnownParentId(
      '2121591346479337985',
      [snowParent],
      {},
      { '2121591346479337985': { id: '2121591346479337985', parenId: roundedNumber, tenantId: 'ocid1.tenancy.oc1..abc' } },
    ),
    '2121591346445783041',
    'must ignore unsafe rounded numeric parenId and resolve via tenancy OCID',
  )
  assert.equal(
    mod.resolveKnownParentId(
      '2121591346479337985',
      [snowParent],
      {},
      { '2121591346479337985': { id: '2121591346479337985', parenId: roundedNumber, parenIdStr: '2121591346445783041' } },
    ),
    '2121591346445783041',
    'must prefer lossless parenIdStr over unsafe numeric parenId',
  )
})

test('redwood skin SCSS is strictly scoped under html[data-ui-skin] and contains zero third-party trademarks', async () => {
  const scss = await readFile(
    new URL('../src/skins/oci-redwood/styles/redwood-skin.scss', import.meta.url),
    'utf8',
  )
  const strippedComments = scss.replace(/\/\*[\s\S]*?\*\//g, '').trim()
  assert.ok(strippedComments.startsWith("html[data-ui-skin='oci-redwood']"), 'All rules must be scoped under html[data-ui-skin]')

  // Verify zero Oracle/甲骨文 strings across all new Redwood skin files
  const filesToCheck = [
    '../src/composables/useUiSkin.ts',
    '../src/i18n/redwood.ts',
    '../src/layouts/ShellHost.vue',
    '../src/skins/oci-redwood/OciRedwoodShell.vue',
    '../src/skins/oci-redwood/styles/redwood-skin.scss',
    '../src/skins/oci-redwood/nav/redwoodNav.ts',
    '../src/skins/oci-redwood/stores/useRedwoodScope.ts',
    '../src/skins/oci-redwood/components/RedwoodTopbar.vue',
    '../src/skins/oci-redwood/components/RedwoodGlobalSearch.vue',
    '../src/skins/oci-redwood/components/RedwoodSidebar.vue',
    '../src/skins/oci-redwood/components/RedwoodTenantTabsBar.vue',
    '../src/skins/oci-redwood/components/RedwoodMegaMenu.vue',
    '../src/skins/oci-redwood/components/RedwoodCopyValue.vue',
    '../src/skins/oci-redwood/components/RedwoodLimitsIncreaseDrawer.vue',
    '../src/skins/oci-redwood/components/RedwoodBillingInvoicesCharts.vue',
    '../src/skins/oci-redwood/components/RedwoodBillingCreditsCharts.vue',
    '../src/skins/oci-redwood/views/RedwoodTenantsView.vue',
    '../src/skins/oci-redwood/views/RedwoodTenantDetailView.vue',
    '../src/skins/oci-redwood/views/RedwoodInstancesView.vue',
    '../src/skins/oci-redwood/views/RedwoodInstanceDetailView.vue',
    '../src/skins/oci-redwood/views/RedwoodBootListView.vue',
    '../src/skins/oci-redwood/views/RedwoodTenantRegionsView.vue',
    '../src/skins/oci-redwood/views/RedwoodBillingInvoicesView.vue',
    '../src/skins/oci-redwood/views/RedwoodBillingCreditsView.vue',
    '../src/skins/oci-redwood/views/RedwoodNetworkView.vue',
    '../src/skins/oci-redwood/views/RedwoodBlockStorageView.vue',
    '../src/skins/oci-redwood/views/RedwoodContainerRegistryView.vue',
    '../src/skins/oci-redwood/views/RedwoodNlbView.vue',
    '../src/skins/oci-redwood/views/RedwoodMonitoringView.vue',
    '../src/skins/oci-redwood/views/RedwoodTrafficView.vue',
    '../src/skins/oci-redwood/components/RedwoodRunCommandPanel.vue',
    '../src/skins/oci-redwood/views/RedwoodAnnouncementsView.vue',
    '../src/skins/oci-redwood/views/RedwoodStorageView.vue',
    '../src/skins/oci-redwood/views/RedwoodEmailView.vue',
    '../src/skins/oci-redwood/views/RedwoodAiModelsView.vue',
    '../src/components/LoginTenancyGatePrompt.vue',
    '../src/components/SecurityOnboardingModal.vue',
    '../src/views/auth/LoginView.vue',
    '../src/views/auth/login.scss',
    '../src/views/auth/copy.ts',
  ]
  for (const rel of filesToCheck) {
    const content = await readFile(new URL(rel, import.meta.url), 'utf8')
    assert.doesNotMatch(content, /oracle|甲骨文/i, `${rel} must not contain third-party trademark strings`)
  }

  const shellContent = await readFile(
    new URL('../src/skins/oci-redwood/OciRedwoodShell.vue', import.meta.url),
    'utf8',
  )
  assert.match(shellContent, /class="rw-unified-back"/, 'Redwood shell must render unified back button across all pages')
  assert.match(shellContent, /delete nextQuery\.page/, 'Redwood shell must strip stale page param when switching account or region')

  const scopeContent = await readFile(
    new URL('../src/skins/oci-redwood/stores/useRedwoodScope.ts', import.meta.url),
    'utf8',
  )
  assert.match(scopeContent, /activeIsValidParent && activeAccountId\.value === id[\s\S]*?selectRegion\(id\)/, 'syncFromRouteTenantId must reset activeRegionId when returning to Home Region')

  const tenantsViewContent = await readFile(
    new URL('../src/skins/oci-redwood/views/RedwoodTenantsView.vue', import.meta.url),
    'utf8',
  )
  assert.match(tenantsViewContent, /scope\.activeAccountId/, 'RedwoodTenantsView must react to topbar selected account')
  assert.match(tenantsViewContent, /fetchScopedTenantRow/, 'RedwoodTenantsView must filter list to scoped tenant when selected')
  assert.match(tenantsViewContent, /clearTenantScope/, 'RedwoodTenantsView must allow clearing tenant scope back to fleet list')
})

test('redwood navigation routes tenancy workspace tabs and instance detail paths cleanly', async () => {
  const raw = await readFile(
    new URL('../src/skins/oci-redwood/nav/redwoodNav.ts', import.meta.url),
    'utf8',
  )
  const stripped = raw.replace(/import[\s\S]*?from\s*['"][^'"]+['"]\s*\n/g, '')
  const mod = await import(transpileToDataUrl(stripped))

  assert.equal(mod.isRedwoodTenantPath('/redwood/tenant/:id'), true)
  assert.equal(mod.isRedwoodTenantPath('/redwood/tenant/123'), true)
  assert.equal(mod.isRedwoodTenantPath('/tenants/list'), false)

  assert.equal(mod.isRedwoodInstancePath('/redwood/instance/:id'), true)
  assert.equal(mod.isRedwoodInstancePath('/redwood/instance/456'), true)
  assert.equal(mod.isRedwoodInstancePath('/oci/list'), false)

  assert.equal(mod.isTenantTabPath('/redwood/tenant/:id'), true)
  assert.equal(mod.isTenantTabPath('/tenants/regionList'), true)
  assert.equal(mod.isTenantTabPath('/tenants/regionSubList'), true)
  assert.equal(mod.isTenantTabPath('/tenants/users'), true)
  assert.equal(mod.isTenantTabPath('/redwood/billing/invoices'), true)
  assert.equal(mod.isTenantTabPath('/redwood/billing/credits'), true)
  assert.equal(mod.isTenantTabPath('/tenants/auditPage'), true)
  // Regional cloud services live in the left sidebar rather than cluttering the account-level tab bar
  assert.equal(mod.isTenantTabPath('/redwood/network'), false)
  assert.equal(mod.isTenantTabPath('/redwood/block-storage'), false)
  assert.equal(mod.isTenantTabPath('/redwood/container-registry'), false)
  assert.equal(mod.isTenantTabPath('/redwood/nlb'), false)
  assert.equal(mod.isTenantTabPath('/redwood/monitoring'), false)
  assert.equal(mod.isTenantTabPath('/monitor/homePage'), false)
  assert.equal(mod.isTenantTabPath('/redwood/announcements'), false)
  assert.equal(mod.isTenantTabPath('/oci/list'), false)

  assert.deepEqual(
    mod.buildScopedLocation({ href: '/redwood/tenant', scopedTenantQuery: true, tabParam: 'info' }, '101'),
    { path: '/redwood/tenant/101', query: { tab: 'info' } },
  )
  assert.deepEqual(
    mod.buildScopedLocation({ href: '/redwood/tenant', scopedTenantQuery: true, tabParam: 'manage' }, '101'),
    { path: '/redwood/tenant/101', query: { tab: 'manage' } },
  )
  assert.deepEqual(
    mod.buildScopedLocation({ href: '/redwood/tenant', scopedTenantQuery: true, tabParam: 'info' }, ''),
    { path: '/tenants/list' },
  )
  assert.deepEqual(
    mod.buildScopedLocation({ href: '/cost/costPage', scopedTenantQuery: true }, '101'),
    { path: '/cost/costPage', query: { tenantId: '101', cloudType: '1' } },
  )
  assert.deepEqual(
    mod.buildScopedLocation({ href: '/redwood/billing/invoices', scopedTenantQuery: true }, '101'),
    { path: '/redwood/billing/invoices', query: { tenantId: '101', cloudType: '1' } },
  )
  assert.deepEqual(
    mod.buildScopedLocation({ href: '/redwood/billing/credits', scopedTenantQuery: true }, '101'),
    { path: '/redwood/billing/credits', query: { tenantId: '101', cloudType: '1' } },
  )
  assert.deepEqual(
    mod.buildScopedLocation({ href: '/redwood/announcements', scopedTenantQuery: true }, '101'),
    { path: '/redwood/announcements', query: { tenantId: '101', cloudType: '1' } },
  )

  // Delay test moved into Platform Ops; storage / email / ai models are tenant-scoped
  assert.equal(mod.isPlatformPath('/delayTest'), true)
  const opsHrefs = mod.PLATFORM_OPS_GROUPS.flatMap(g => g.items.map(i => i.href))
  const sidebarHrefs = mod.PLATFORM_SIDEBAR_GROUPS.flatMap(g => g.items.map(i => i.href))
  assert.deepEqual(sidebarHrefs, opsHrefs.filter(href => href !== '#security-onboarding'))
  assert.ok(sidebarHrefs.includes('/system/settings'))
  const singleHrefs = mod.SINGLE_ACCOUNT_GROUPS.flatMap(g => g.items.map(i => i.href))
  assert.equal(opsHrefs.includes('/delayTest'), true)
  assert.equal(singleHrefs.includes('/delayTest'), false)
  for (const scopedPath of ['/oci/storage/page', '/email/management', '/system/ai/models']) {
    assert.equal(mod.TENANT_SCOPED_PATHS.has(scopedPath), true, `${scopedPath} must be tenant-scoped`)
  }
})

test('cloud console sign-in URL resolves Chinese region labels and encodes tenant & email cleanly', async () => {
  const raw = await readFile(
    new URL('../src/utils/cloudConsoleLinks.ts', import.meta.url),
    'utf8',
  )
  const mod = await import(transpileToDataUrl(raw))

  assert.equal(mod.resolveOciRegionCode({ region: '凤凰城' }), 'us-phoenix-1')
  assert.equal(mod.resolveOciRegionCode({ regionEn: 'ap-tokyo-1', region: '东京' }), 'ap-tokyo-1')
  assert.equal(
    mod.buildCloudConsoleSignInUrl({
      regionEn: 'ap-tokyo-1',
      tenancyName: 'mayhewledo',
      registerDetail: { emailAddress: 'mayhewledo@gmail.com' },
    }),
    'https://cloud.oracle.com/?region=ap-tokyo-1&tenant=mayhewledo&username=mayhewledo%40gmail.com',
  )
  assert.equal(
    mod.buildCloudConsoleSignInUrl({
      region: '凤凰城',
      tenancyName: 'hubbuildings',
    }),
    'https://cloud.oracle.com/?region=us-phoenix-1&tenant=hubbuildings',
  )
  assert.equal(mod.CLOUD_SUPPORT_PORTAL_URL, 'https://support.oracle.com/')
  assert.equal(
    mod.buildCloudPaymentMethodsUrl({
      regionEn: 'ap-tokyo-1',
      tenancyName: 'mayhewledo',
      registerDetail: { emailAddress: 'mayhewledo@gmail.com' },
    }),
    'https://cloud.oracle.com/billing/payment-methods?region=ap-tokyo-1&tenant=mayhewledo&username=mayhewledo%40gmail.com',
  )
  assert.equal(
    mod.buildCloudSubscriptionsUrl({ regionEn: 'ap-tokyo-1', tenancyName: 'mayhewledo' }),
    'https://cloud.oracle.com/billing/subscriptions?region=ap-tokyo-1&tenant=mayhewledo',
  )
  assert.equal(
    mod.buildCloudAnnouncementsUrl({ regionEn: 'ap-tokyo-1', tenancyName: 'mayhewledo' }),
    'https://cloud.oracle.com/announcements?region=ap-tokyo-1&tenant=mayhewledo',
  )
})
