import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { readFile } from 'node:fs/promises'
import test from 'node:test'
import ts from 'typescript'
import { compileScript, compileTemplate, parse } from 'vue/compiler-sfc'
import { createRenderer, createSSRApp, h, nextTick, proxyRefs, ref } from 'vue'
import { renderToString } from 'vue/server-renderer'

const moduleUrl = source => `data:text/javascript;base64,${Buffer.from(ts.transpileModule(source, {
  compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 },
}).outputText).toString('base64')}`

const vueUrl = import.meta.resolve('vue')
const growthUrl = moduleUrl(await readFile(new URL('../src/utils/bootVolumeGrowth.ts', import.meta.url), 'utf8'))
const permissionUrl = moduleUrl((await readFile(new URL('../src/utils/tenantPermissions.ts', import.meta.url), 'utf8'))
  .replace(/^import .* from '@\/api\/tenant'/m, ''))

async function compileSfc(relativePath, id) {
  const source = await readFile(new URL(relativePath, import.meta.url), 'utf8')
  const { descriptor } = parse(source, { filename: relativePath })
  const script = compileScript(descriptor, { id })
  const code = script.content.replace(/import\s+([\s\S]*?)\s+from\s+(['"])([^'"]+)\2;?/g, (_s, bindings, _q, dep) => {
    if (dep === 'vue') return `import ${bindings} from '${vueUrl}'`
    if (dep === 'vue-router') return 'const useRouter = () => ({ push() {} })'
    if (dep === 'vue-i18n') return 'const useI18n = () => ({ t: key => key, n: val => String(val) })'
    if (dep === 'element-plus') return 'const ElMessage = { success() {}, error() {} }'
    if (dep === '@/api/tenant') return `
      const tenantError = err => err.message, tenantCsrfToken = () => ''
      const tenantPost = (path, body) => api.request('POST', path, body)
      const tenantPut = (path, body) => api.request('PUT', path, body)`
    if (dep === '@/api/bootTasks') return `
      const bootTaskError = err => ({ detail: err.message })
      const createResizePollingTask = body => api.request('POLL', 'resize', body)
      const createStartPollingTask = body => api.request('POLL', 'start', body)`
    if (dep === '@/utils/tenantPermissions') return `import ${bindings} from '${permissionUrl}'`
    if (dep === '@/utils/bootVolumeGrowth') return `import ${bindings} from '${growthUrl}'`
    if (dep === '@/utils/initialCredentials') return 'const copyCredentialText = command => api.copy(command)'
    if (dep === './BootVolumeGrowthGuide.vue') return `import { h as makeGuide } from '${vueUrl}'
      const BootVolumeGrowthGuide = { props: ['expanded'], render() { return makeGuide('div', { 'data-guide': String(this.expanded) }) } }`
    if (dep === '@/utils/session') return 'const checkSession = async () => {}'
    if (dep.startsWith('@/api/')) return 'const dummy = null'
    if (dep.endsWith('.vue')) return `const ${bindings.trim()} = { inheritAttrs: false, render() { return this.$slots.default?.() || null } }`
    throw new Error(`Unexpected dependency in ${relativePath}: ${dep}`)
  })
  const template = compileTemplate({
    source: descriptor.template.content,
    filename: relativePath,
    id,
    compilerOptions: { bindingMetadata: script.bindings, hoistStatic: false },
  })
  assert.deepEqual(template.errors, [])
  const { default: Component, api } = await import(moduleUrl('export const api = {}\n' + code))
  const { render } = await import(moduleUrl(template.code.replace(/from "vue"/g, `from '${vueUrl}'`)))
  const elementNames = [...new Set([...descriptor.template.content.matchAll(/<(el-[\w-]+)/g)].map(m => m[1]))]
  return { Component, render, elementNames, api }
}

async function renderSfc(sfc, props, fixture = {}) {
  const app = createSSRApp({
    ...sfc.Component, render: sfc.render,
    setup(props, context) {
      fixture.state ??= sfc.Component.setup(props, context)
      fixture.vm = proxyRefs(fixture.state)
      return fixture.state
    },
  }, props)
  app.component('el-drawer', {
    props: ['modelValue', 'direction', 'size', 'class'],
    render() {
      return h('div', {
        'data-widget': 'el-drawer',
        'data-direction': this.direction,
        'data-size': this.size,
        class: this.class,
      }, [this.$slots.header?.(), this.$slots.default?.(), this.$slots.footer?.()])
    },
  })
  app.component('el-dialog', {
    props: ['modelValue', 'title', 'class'],
    render() {
      return h('div', { 'data-widget': 'el-dialog', class: this.class }, [
        this.$slots.header?.(),
        this.$slots.default?.(),
        this.$slots.footer?.(),
      ])
    },
  })
  for (const name of sfc.elementNames) {
    if (name !== 'el-drawer' && name !== 'el-dialog') {
      app.component(name, { render() { return h('div', this.$slots.default?.()) } })
    }
  }
  return renderToString(app)
}

const networkSfc = await compileSfc('../src/views/instances/components/InstanceNetworkDialog.vue', 'network-drawer-test')
const reinstallSfc = await compileSfc('../src/views/instances/components/InstanceReinstallDialog.vue', 'reinstall-drawer-test')
const operationSfc = await compileSfc('../src/views/instances/components/InstanceOperationDialog.vue', 'operation-drawer-test')
const guideSfc = await compileSfc('../src/views/instances/components/BootVolumeGrowthGuide.vue', 'boot-volume-guide-test')

test('one Linux copy uses the chosen size and does not require a hard-coded device', async () => {
  const fixture = {}
  const html = await renderSfc(guideSfc, { expanded: true, targetGb: 180 }, fixture)
  assert.match(html, /<details[^>]* open/)
  assert.equal((html.match(/class="growth-copy"/g) || []).length, 1)
  const vm = fixture.vm
  const clipboard = []
  guideSfc.api.copy = async value => { clipboard.push(value); return true }
  await vm.copy()
  assert.deepEqual(clipboard, [vm.command])
  assert.equal(vm.copied, vm.command)
  assert.match(vm.command, /target=180;/)
  assert.match(vm.command, /oci-growfs -y/)
  assert.doesNotMatch(vm.command, /[\r\n]|\/dev\/sda|100G|read -r|growpart -N|curl |wget /)
  assert.ok(vm.command.length < 4096)
  vm.system = 'Windows'
  assert.equal(vm.command, 'diskmgmt.msc')
  for (const targetGb of [0, -1, 2.5, NaN, undefined]) {
    const invalid = await renderSfc(guideSfc, { expanded: true, targetGb })
    assert.doesNotMatch(invalid, /class="growth-copy"/)
  }
})

test('one Linux command detects the root disk, installs missing tools and avoids repeated partition changes', {
  skip: process.platform === 'win32',
}, async () => {
  const fixture = {}
  await renderSfc(guideSfc, { expanded: true, targetGb: 160 }, fixture)
  const command = fixture.vm.command
  assert.equal(spawnSync('/bin/bash', ['-n'], { input: command }).status, 0)
  const inner = command.match(/bash -c '(.+)'\)$/)[1]
  // No real devices or packages. All hardware paths go to a private fixture, with no executables on PATH.
  const tmp = mkdtempSync(join(tmpdir(), 'growth-'))
  const run = (env = {}) => {
    const disk = env.DISK || 'sda'
    const part = env.PART || 'sda2'
    const dir = join(tmp, disk)
    mkdirSync(join(dir, 'device'), { recursive: true })
    mkdirSync(join(dir, part), { recursive: true })
    writeFileSync(join(dir, 'device', 'rescan'), '')
    writeFileSync(join(dir, part, 'start'), '1048576')
    const mocks = `
      findmnt() { if [ "$2" = SOURCE ]; then echo /dev/$PART; else echo "$FS"; fi; }
      readlink() { echo "$2"; }
      lsblk() {
        if [ "$#" -eq 1 ]; then echo "lsblk $1"; return; fi
        case "$2" in
          TYPE) echo "$KIND" ;;
          TYPE,NAME) printf '%s %s\\ndisk %s\\n' "$KIND" "$PART" "$DISK" ;;
          SIZE) if [[ "$OLD" == yes && ! -s "$MOCK/$DISK/device/rescan" ]]; then echo 50465865728; else echo "$BYTES"; fi ;;
          *) echo "lsblk $1" ;;
        esac
      }
      sed() { /usr/bin/sed "$@"; }
      grep() { /usr/bin/grep "$@"; }
      cat() {
        case "$1" in
          */partition) echo "$NUM" ;;
          */start) echo 1048576 ;;
          */size) if [[ "$GROWN" == yes ]]; then echo 334495711; else echo 96662528; fi ;;
        esac
      }
      sleep() { :; }
      dd() { echo rescan; }
      apt-get() {
        echo "apt-get $*"
        if [[ $1 == install ]]; then growpart() { echo "growpart $*"; GROWN=yes; }; fi
      }
      if [[ $MISSING != yes ]]; then growpart() { echo "growpart $*"; GROWN=$AFTER; }; fi
      resize2fs() { echo "resize2fs $*"; }
      xfs_growfs() { echo "xfs_growfs $*"; }
      df() { echo "df $*"; }
    `
    const script = inner.replace('PATH=/usr/sbin:/usr/bin:/sbin:/bin', 'PATH=/dev/null')
      .replaceAll('/sys/class/block', '"$MOCK"').replaceAll('/etc/oracle-release', '"$MOCK/oracle-release"')
    assert.doesNotMatch(script, /\/sys\//)
    return spawnSync('/bin/bash', ['--noprofile', '--norc', '-c', mocks + script], {
      encoding: 'utf8', timeout: 3000,
      env: { PATH: '/dev/null', MOCK: tmp, PART: part, DISK: disk, KIND: 'part', NUM: '2', FS: 'ext4',
        BYTES: String(160 * 1024 ** 3), GROWN: 'no', AFTER: 'yes', OLD: 'no', MISSING: 'no', ...env },
    })
  }
  try {
    const debian = run({ MISSING: 'yes' })
    assert.equal(debian.status, 0, debian.stderr)
    assert.match(debian.stdout, /apt-get install -y cloud-guest-utils\ngrowpart \/dev\/sda 2\nresize2fs \/dev\/sda2/)
    assert.doesNotMatch(debian.stdout, /rescan/)
    const xfs = run({ DISK: 'nvme0n1', PART: 'nvme0n1p3', NUM: '3', FS: 'xfs', OLD: 'yes' })
    assert.equal(xfs.status, 0, xfs.stderr)
    assert.match(xfs.stdout, /rescan\ngrowpart \/dev\/nvme0n1 3\nxfs_growfs -d \//)
    const repeat = run({ GROWN: 'yes', MISSING: 'yes' })
    assert.equal(repeat.status, 0, repeat.stderr)
    assert.doesNotMatch(repeat.stdout, /apt-get|growpart/)
    assert.match(repeat.stdout, /resize2fs .*\nlsblk .*\ndf -hT \//)
    for (const env of [{ KIND: 'lvm' }, { FS: 'btrfs' }, { BYTES: String(120 * 1024 ** 3) }, { AFTER: 'no' }]) {
      const result = run(env)
      assert.equal(result.status, 1, result.stderr)
      assert.doesNotMatch(result.stdout, /resize2fs|xfs_growfs/)
    }
  } finally {
    rmSync(tmp, { recursive: true, force: true })
  }
})

const sampleRow = {
  id: '17', permissionContext: {},
  instanceId: 'ocid1.instance.oc1..demo',
  displayName: 'demo-vm',
  remark: '',
  ocpus: 2,
  memoryInGBs: 12,
  bootVolumeId: 'vol-1',
  bootVolumeSizeInGBs: 50,
  vpusPerGB: 10,
  tenantId: 't-1',
}

test('InstanceNetworkDialog renders inside an RTL el-drawer for ip and ipv6', async () => {
  for (const action of ['ip', 'ipv6']) {
    const html = await renderSfc(networkSfc, { row: sampleRow, action })
    assert.match(html, /data-widget="el-drawer"/)
    assert.match(html, /data-direction="rtl"/)
    assert.match(html, /instance-network-drawer/)
    assert.doesNotMatch(html, /data-widget="el-dialog"/)
  }
})

test('InstanceReinstallDialog renders inside an RTL el-drawer', async () => {
  const html = await renderSfc(reinstallSfc, { row: sampleRow })
  assert.match(html, /data-widget="el-drawer"/)
  assert.match(html, /data-direction="rtl"/)
  assert.match(html, /instance-reinstall-drawer/)
  assert.doesNotMatch(html, /data-widget="el-dialog"/)
})

test('InstanceOperationDialog uses RTL el-drawer for config edits and keeps el-dialog for power/delete confirmations', async () => {
  for (const action of ['name', 'remark', 'config', 'volume', 'vpu']) {
    const html = await renderSfc(operationSfc, { row: sampleRow, action })
    assert.match(html, /data-widget="el-drawer"/, `expected drawer for ${action}`)
    assert.match(html, /data-direction="rtl"/, `expected rtl direction for ${action}`)
    assert.match(html, /instance-operation-drawer/, `expected drawer class for ${action}`)
    assert.doesNotMatch(html, /data-widget="el-dialog"/, `did not expect dialog for ${action}`)
  }

  for (const action of ['start', 'stop', 'terminate', 'delete']) {
    const html = await renderSfc(operationSfc, { row: sampleRow, action })
    assert.match(html, /data-widget="el-dialog"/, `expected dialog for ${action}`)
    assert.match(html, /instance-operation-dialog/, `expected dialog class for ${action}`)
    assert.doesNotMatch(html, /data-widget="el-drawer"/, `did not expect drawer for ${action}`)
  }
})

async function resources(options = {}) {
  const { row = {}, action = 'config', request, resourceTabs = true } = options
  const calls = []
  operationSfc.api.request = async (...args) => {
    calls.push(args)
    return request ? request(...args) : { success: true, message: 'queued' }
  }
  const fixture = {}
  const props = { action, resourceTabs, row: { ...sampleRow, ...row } }
  const render = () => renderSfc(operationSfc, props, fixture)
  const html = await render()
  return { vm: fixture.vm, html, calls, render }
}

test('resource tabs submit only the current operation, keep drafts and prevent replay', async () => {
  const { vm, html, calls, render } = await resources()
  assert.match(html, /class="resource-tabs"/)
  assert.doesNotMatch(html, /data-guide=/)
  assert.deepEqual(vm.tabs, ['config', 'volume', 'vpu'])
  vm.cpu = 3
  vm.selectResource('volume')
  assert.match(await render(), /data-guide="false"/)
  vm.volume = 48
  await vm.submit()
  assert.equal(vm.errorKey, 'volume')
  vm.volume = 80
  await vm.submit()
  assert.equal(vm.state, 'success')
  assert.match(await render(), /data-guide="true"/)
  vm.selectResource('vpu')
  assert.doesNotMatch(await render(), /data-guide=/)
  vm.vpu = 20
  await vm.submit()
  vm.selectResource('config')
  await vm.submit()
  vm.selectResource('volume')
  assert.equal(vm.state, 'success')
  await vm.submit()
  assert.deepEqual(calls, [
    ['POST', '/oci/updateBootVolume', { instanceId: '17', bootVolumeSize: 80, expand: true }],
    ['PUT', '/tenants/update-volumes/vol-1', { instanceDetailId: '17', tenantId: 't-1', vpusPerGB: 20 }],
    ['POST', '/oci/updateConfig', { instanceId: '17', cpu: 3, memory: 12 }],
  ])
})

test('refreshing the same instance keeps the expansion result open until the instance changes', async () => {
  // A client-side watcher must stay active across updates from the detail page.
  const row = ref({ ...sampleRow })
  let vm
  const dialog = {
    ...operationSfc.Component,
    setup(props, context) {
      vm = proxyRefs(operationSfc.Component.setup(props, context))
      return () => null
    },
  }
  const renderer = createRenderer({ createComment: () => ({}), insert() {}, remove() {}, parentNode() {}, nextSibling() {} })
  operationSfc.api.request = async () => ({ success: true })
  const app = renderer.createApp({
    render: () => h(dialog, {
      row: row.value, action: 'volume',
      onChanged: () => { row.value = { ...sampleRow, bootVolumeSizeInGBs: 80 } },
    }),
  })
  app.mount({})
  try {
    vm.volume = 80
    await vm.submit()
    await nextTick()
    assert.equal(vm.currentVolume, 80)
    assert.equal(vm.state, 'success')
    row.value = { ...sampleRow, id: '18' }
    await nextTick()
    assert.equal(vm.state, 'idle')
    assert.equal(vm.volume, sampleRow.bootVolumeSizeInGBs)
  } finally {
    app.unmount()
  }
})

test('polling and its success message belong only to the compute tab', async () => {
  const { vm, calls } = await resources()
  vm.pollingMode = true
  vm.memory = 24
  await vm.submit()
  assert.equal(vm.pollingResult, 'queued')
  vm.selectResource('volume')
  assert.equal(vm.pollingResult, '')
  vm.volume = 80
  await vm.submit()
  vm.selectResource('config')
  await vm.submitPollingTask()
  assert.equal(vm.pollingResult, 'queued')
  assert.deepEqual(calls.map(([method]) => method), ['POLL', 'POST'])
})

test('pending or uncertain requests keep the active resource locked', async () => {
  const { vm, calls } = await resources({ request: async () => { throw new Error('timeout') } })
  vm.cpu = 3
  const pending = vm.submit()
  vm.selectResource('volume')
  assert.equal(vm.activeAction, 'config')
  await vm.submit()
  await pending
  assert.equal(vm.state, 'uncertain')
  vm.selectResource('vpu')
  assert.equal(vm.activeAction, 'config')
  await vm.submit()
  assert.equal(calls.length, 1)
})

test('resource tabs respect grants, missing boot metadata and independent detail actions', async () => {
  const grant = permission => ({ permissionContext: { permissionMode: 'managed-v1', permissionsJson: JSON.stringify(['BASIC_READ', permission]) } })
  const compute = await resources({ row: grant('INSTANCE_UPDATE') })
  assert.deepEqual(compute.vm.tabs, ['config'])
  compute.vm.selectResource('volume')
  assert.equal(compute.vm.activeAction, 'config')
  const disk = await resources({ action: 'volume', row: { ...grant('VOLUME_MANAGE'), bootVolumeSizeInGBs: null, bootVolumeId: '-1' } })
  assert.deepEqual(disk.vm.tabs, ['volume', 'vpu'])
  assert.equal(disk.vm.missingResource, true)
  disk.vm.selectResource('vpu')
  assert.equal(disk.vm.missingResource, true)
  disk.vm.vpu = 30
  await disk.vm.submit()
  assert.equal(disk.calls.length, 0)
  const detail = await resources({ action: 'volume', resourceTabs: false })
  assert.doesNotMatch(detail.html, /class="resource-tabs"/)
  assert.match(detail.html, /data-guide="false"/)
})
