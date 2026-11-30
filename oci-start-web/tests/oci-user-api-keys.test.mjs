import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'

const workspacePath = resolve(
  import.meta.dirname,
  '../src/views/tenants/components/TenantIdentityUsersWorkspace.vue',
)
const i18nPath = resolve(
  import.meta.dirname,
  '../src/i18n/tenants/identity.ts',
)

const workspaceSource = readFileSync(workspacePath, 'utf8')
const i18nSource = readFileSync(i18nPath, 'utf8')

test('identity workspace wires OCI user API key list, create, and revoke endpoints', () => {
  assert.match(workspaceSource, /tenantGet\(['"]\/tenants\/oracle-users\/api-keys['"]/)
  assert.match(workspaceSource, /tenantPost\(['"]\/tenants\/oracle-users\/api-keys\/create['"]/)
  assert.match(workspaceSource, /tenantPost\(['"]\/tenants\/oracle-users\/api-keys\/delete['"]/)
  assert.match(workspaceSource, /downloadCreatedPrivateKey/)
  assert.match(workspaceSource, /openApiKeys\(row\)/)
  assert.match(workspaceSource, /class="identity-drawer identity-apikeys-drawer"/)
})

test('identity workspace blocks revoking current active panel key and warns about extra keys', () => {
  assert.match(workspaceSource, /if \(!user\?\.id \|\| !item\?\.deletable \|\| item\.currentInUse\) return/)
  assert.match(workspaceSource, /extraPanelKeyCount > 0/)
  assert.match(workspaceSource, /tenantIdentity\.labels\.currentInUse/)
  assert.match(workspaceSource, /tenantIdentity\.labels\.protectedKey/)
})

test('identity workspace copy button meets accessible markup and live status region rules', () => {
  assert.match(workspaceSource, /type="button"[\s\S]*class="api-key-copy-btn"/)
  assert.match(workspaceSource, /min-inline-size:\s*28px/)
  assert.match(workspaceSource, /min-block-size:\s*28px/)
  assert.match(workspaceSource, /class="api-key-copy-tip"[\s\S]*role="status"/)
})

test('identity workspace collapses Key ID by default with copy and expand actions', () => {
  assert.match(workspaceSource, /v-if="item\.keyId && expandedKeyIds\[item\.fingerprint\]"/)
  assert.match(workspaceSource, /copyKeyId\(item\.fingerprint, item\.keyId\)/)
  assert.match(workspaceSource, /toggleKeyIdExpanded\(item\.fingerprint\)/)
  assert.match(workspaceSource, /:aria-expanded="!!expandedKeyIds\[item\.fingerprint\]"/)
})

test('identity i18n defines zh and en keys for OCI API key management', () => {
  for (const key of ['apiKeys:', 'createApiKey:', 'deleteApiKey:', 'downloadPrivateKey:', 'copyOciConfig:', 'copyKeyId:', 'expandKeyId:', 'collapseKeyId:', 'fingerprint:', 'currentInUse:', 'protectedKey:', 'extraKeysWarning:', 'apiKeyCreated:', 'apiKeyDeleted:']) {
    const matches = i18nSource.match(new RegExp(key, 'g')) || []
    assert.ok(matches.length >= 2, `Expected zh and en entries for ${key}`)
  }
})

test('identity workspace wires S3 secret keys, auth tokens, user capabilities, and IAM policy audit', () => {
  assert.match(workspaceSource, /tenantGet\(['"]\/tenants\/oracle-users\/credentials['"]/)
  assert.match(workspaceSource, /tenantPost\(['"]\/tenants\/oracle-users\/secret-keys\/create['"]/)
  assert.match(workspaceSource, /tenantPost\(['"]\/tenants\/oracle-users\/secret-keys\/delete['"]/)
  assert.match(workspaceSource, /tenantPost\(['"]\/tenants\/oracle-users\/auth-tokens\/create['"]/)
  assert.match(workspaceSource, /tenantPost\(['"]\/tenants\/oracle-users\/auth-tokens\/delete['"]/)
  assert.match(workspaceSource, /tenantPost\(['"]\/tenants\/oracle-users\/capabilities['"]/)
  assert.match(workspaceSource, /tenantGet\(['"]\/tenants\/oracle-policies['"]/)
})
