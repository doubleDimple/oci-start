import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import test from 'node:test'
import ts from 'typescript'

const apiSource = await readFile(new URL('../src/api/ipWhitelistSettings.ts', import.meta.url), 'utf8')
const { outputText } = ts.transpileModule(apiSource, {
  compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 },
})
const ipWhitelistApi = await import(`data:text/javascript;base64,${Buffer.from(outputText).toString('base64')}`)

test('validateCidrInput accepts valid IPv4, IPv6, and CIDR notations', () => {
  for (const valid of [
    '203.0.113.10',
    '203.0.113.10/32',
    '198.51.100.0/24',
    '10.0.0.128/25',
    '127.0.0.1',
    '::1',
    '2001:db8::/48',
    '2001:0db8:0001::0005/64',
    '::ffff:192.0.2.15/128',
  ]) {
    assert.equal(ipWhitelistApi.validateCidrInput(valid), null, `expected valid: ${valid}`)
  }
})

test('validateCidrInput rejects empty, wildcard /0, malformed IPs, ports, and zone IDs', () => {
  assert.equal(ipWhitelistApi.validateCidrInput(''), 'empty')
  assert.equal(ipWhitelistApi.validateCidrInput('   '), 'empty')

  for (const wildcard of ['0.0.0.0/0', '::/0', '::ffff:192.0.2.1/96', '::ffff:192.0.2.1/80']) {
    assert.equal(ipWhitelistApi.validateCidrInput(wildcard), 'wildcard', `expected wildcard error: ${wildcard}`)
  }

  for (const invalid of [
    'localhost',
    'example.com',
    '203.0.113.10:9856',
    '256.0.0.1',
    '01.2.3.4',
    '203.0.113.10/33',
    '203.0.113.10/-1',
    '203.0.113.10/abc',
    '203.0.113.10/24/8',
    '[::1]',
    '::1%lo0',
    '2001:db8::/129',
  ]) {
    assert.equal(ipWhitelistApi.validateCidrInput(invalid), 'invalid', `expected invalid error: ${invalid}`)
  }
})

test('isValidIpLiteral matches single IPv4/IPv6 addresses without prefixes', () => {
  assert.equal(ipWhitelistApi.isValidIpLiteral('203.0.113.10'), true)
  assert.equal(ipWhitelistApi.isValidIpLiteral('2001:db8::1'), true)
  assert.equal(ipWhitelistApi.isValidIpLiteral('203.0.113.10/24'), false)
  assert.equal(ipWhitelistApi.isValidIpLiteral('unknown'), false)
})

test('security onboarding tracks all 4 hardening steps including ipWhitelist', async () => {
  const composable = await readFile(new URL('../src/composables/useSecurityOnboarding.ts', import.meta.url), 'utf8')
  const modal = await readFile(new URL('../src/components/SecurityOnboardingModal.vue', import.meta.url), 'utf8')
  const settingsView = await readFile(new URL('../src/views/settings/SecuritySettingsView.vue', import.meta.url), 'utf8')
  const topbar = await readFile(new URL('../src/skins/oci-redwood/components/RedwoodTopbar.vue', import.meta.url), 'utf8')
  const sidebar = await readFile(new URL('../src/skins/oci-redwood/components/RedwoodSidebar.vue', import.meta.url), 'utf8')
  const defaultLayout = await readFile(new URL('../src/layouts/DefaultLayout.vue', import.meta.url), 'utf8')

  assert.match(composable, /TOTAL_SECURITY_ONBOARDING_STEPS\s*=\s*4/)
  assert.match(composable, /SECURITY_ONBOARDING_MUTE_KEY/)
  assert.match(composable, /setSecurityOnboardingMuted/)
  assert.match(composable, /fetchIpWhitelistSummary/)
  assert.match(composable, /ipWhitelistEnabled/)

  assert.match(modal, /id:\s*'ipWhitelist'/)
  assert.match(modal, /order:\s*'04'/)
  assert.match(modal, /\/system\/settings\?section=ipWhitelist/)
  assert.match(modal, /dontRemindChecked/)
  assert.match(modal, /<dialog\b/)

  assert.match(settingsView, /SecurityIpWhitelistPanel/)
  assert.match(settingsView, /id:\s*'ipWhitelist'/)

  assert.match(sidebar, /PLATFORM_SIDEBAR_GROUPS/)
  assert.doesNotMatch(sidebar, /rw-onboard-pill|security-onboarding/)
  // Both avatar menus retain the live onboarding counter.
  for (const [name, src] of [
    ['RedwoodTopbar.vue', topbar],
    ['DefaultLayout.vue', defaultLayout],
  ]) {
    assert.match(src, /command="securityOnboarding"/)
    assert.doesNotMatch(src, /completedCount\.value\}\}\/3/, `${name} should use onboarding.totalSteps`)
    assert.match(src, /onboarding\.totalSteps/, `${name} should render dynamic onboarding.totalSteps`)
  }
})
