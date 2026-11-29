import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import test from 'node:test'

const read = rel => readFile(new URL(`../src/${rel}`, import.meta.url), 'utf8')

test('mobile styles reset sibling el-button margins inside flex/grid containers and drawer footers', async () => {
  const indexScss = await read('styles/index.scss')
  assert.match(indexScss, /\.el-drawer__footer \.el-button/)
  assert.match(indexScss, /> \.el-button \+ \.el-button\s*\{\s*margin-left:\s*0;/)

  for (const drawerFile of [
    'views/instances/components/InstanceOperationDialog.vue',
    'views/instances/components/InstanceNetworkDialog.vue',
    'views/instances/components/InstanceReinstallDialog.vue',
    'views/tenants/components/TenantOperationDialogs.vue',
    'views/tenants/components/TenantRegionSecurityDialog.vue',
    'views/tenants/components/TenantRegionMysqlDialog.vue',
    'views/tenants/components/TenantRegionVolumesDialog.vue',
  ]) {
    const content = await read(drawerFile)
    assert.match(content, /margin-left:\s*0/, `${drawerFile} should reset Element Plus sibling margin-left`)
  }
})

test('mobile styles use unified compact button tokens and avoid oversized 44px visual buttons', async () => {
  const mobileIos = await read('styles/mobile-ios.scss')
  assert.match(mobileIos, /html:root,\s*html:root\[data-content-theme\]\s*\{/)
  assert.match(mobileIos, /--mobile-btn-r:\s*8px;/)
  assert.match(mobileIos, /--mobile-btn-h:\s*34px;/)
  assert.match(mobileIos, /--mobile-btn-footer-h:\s*36px;/)
  assert.match(mobileIos, /--mobile-icon-btn:\s*34px;/)
  assert.match(mobileIos, /button\.btn\s*\{\s*min-block-size:\s*var\(--mobile-btn-h\);/)
  assert.match(mobileIos, /\.el-button:not\(\.is-text\):not\(\.is-link\)\s*\{\s*min-block-size:\s*var\(--mobile-btn-h\);/)
  assert.match(mobileIos, /::after\s*\{\s*content:\s*'';\s*position:\s*absolute;\s*inset:\s*-4px;\s*\}/)
  assert.doesNotMatch(mobileIos, /\.el-dialog__headerbtn[^{]*\{\s*position:\s*relative;/)
  assert.match(mobileIos, /\.el-dialog__headerbtn\s*\{\s*position:\s*absolute;/)
  assert.doesNotMatch(mobileIos, /button\.btn\s*\{[^}]*min-height:\s*44px/)

  const primaryBtn = await read('components/PrimaryBtn.vue')
  assert.match(primaryBtn, /min-block-size:\s*var\(--mobile-btn-h,\s*34px\)/)
  const ghostBtn = await read('components/GhostBtn.vue')
  assert.match(ghostBtn, /min-block-size:\s*var\(--mobile-btn-h,\s*34px\)/)

  const speedTest = await read('views/tools/SpeedTestView.vue')
  assert.doesNotMatch(speedTest, /delay-run-status/)

  const loginScss = await read('views/auth/login.scss')
  assert.match(loginScss, /\.topbar\s*\{[^}]*height:\s*32px;/)
  assert.match(loginScss, /\.lang\s*\{\s*height:\s*32px;/)
  assert.match(loginScss, /\.icon-btn\s*\{\s*position:\s*relative;\s*width:\s*32px;\s*height:\s*32px;/)
})

test('mobile toolbars align compact button heights and wrapped rows cleanly across key pages', async () => {
  const tenantsScss = await read('views/tenants/tenants.scss')
  assert.doesNotMatch(tenantsScss, /\.tenant-import\s*\{[^}]*height:\s*32px\s*!important/)
  assert.match(tenantsScss, /\.toolbar-actions button\.btn\.tenant-import\s*\{\s*min-block-size:\s*var\(--mobile-btn-h,\s*34px\);\s*height:\s*auto;/)

  const instancesScss = await read('views/instances/instances.scss')
  assert.match(instancesScss, /\.list-toolbar button\.btn\.filter-submit,\s*\.list-toolbar button\.btn\.tenant-details-entry\s*\{\s*min-block-size:\s*var\(--mobile-btn-h,\s*34px\);\s*height:\s*auto;/)

  const bootList = await read('views/boot/BootListView.vue')
  assert.match(bootList, /\.toolbar-actions\s*\{\s*flex:\s*1 1 100%;\s*width:\s*100%;\s*justify-content:\s*flex-end;/)
  assert.doesNotMatch(bootList, /:has\(>\s*i:only-child\)/)
  assert.match(bootList, /class="batch-action-btn"/)
  assert.match(bootList, /class="toolbar-icon-btn"/)
  assert.match(bootList, /\.filters :deep\(button\.btn\.filter-action-btn\)\s*\{\s*flex:\s*1 1 calc\(50% - 4px\);/)
  assert.match(bootList, /\.filters :deep\(\.toolbar-actions button\.btn\.toolbar-icon-btn\),\s*\.icon-button\s*\{[^}]*min-inline-size:\s*var\(--mobile-icon-btn,\s*34px\);[^}]*min-block-size:\s*var\(--mobile-icon-btn,\s*34px\);/)

  const ociBoot = await read('views/boot/oci-boot.scss')
  assert.match(ociBoot, /\.boot-toolbar-actions :deep\(button\.btn:not\(\.page-back-button\)\)\s*\{\s*min-block-size:\s*var\(--mobile-btn-h,\s*34px\);\s*height:\s*auto;/)

  const vnicScss = await read('views/network/vnic.scss')
  assert.match(vnicScss, /\.vnic-toolbar \.el-button\s*\{\s*min-block-size:\s*var\(--mobile-btn-h,\s*34px\);\s*height:\s*auto;\s*\}/)
  assert.match(vnicScss, /\.vnic-toolbar \.vnic-icon-button\s*\{\s*width:\s*var\(--mobile-icon-btn,\s*34px\);\s*height:\s*var\(--mobile-icon-btn,\s*34px\);\s*\}/)
})
