import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import test from 'node:test'

test('App.vue configures global ElMessage placement to top-right with close button', async () => {
  const appSource = await readFile(new URL('../src/App.vue', import.meta.url), 'utf8')
  const mainSource = await readFile(new URL('../src/main.ts', import.meta.url), 'utf8')
  const toastCss = await readFile(new URL('../src/styles/toast.scss', import.meta.url), 'utf8')

  assert.match(appSource, /<ElConfigProvider[^>]*:message="elMessageConfig"/)
  assert.match(appSource, /placement:\s*'top-right'/)
  assert.match(appSource, /duration:\s*1800/)
  assert.match(appSource, /showClose:\s*true/)
  assert.match(mainSource, /import\s+'\.\/styles\/toast\.scss'/)

  assert.match(toastCss, /html:root\s+\.el-message\s*\{[\s\S]*width:\s*380px[\s\S]*height:\s*56px/)
  assert.match(toastCss, /-webkit-line-clamp:\s*2/)
  assert.match(toastCss, /\.el-message\.is-right[\s\S]*right:\s*18px/)
  assert.match(toastCss, /\.el-message-fade-enter-from\.is-right[\s\S]*translate3d\(calc\(100%\s*\+\s*28px\),\s*0,\s*0\)/)
  assert.match(toastCss, /@keyframes toast-slide-in-right/)
  assert.match(toastCss, /@keyframes toast-slide-out-right/)
  assert.match(toastCss, /\.el-message\.is-right\.el-message-fade-enter-active[\s\S]*animation:\s*toast-slide-in-right/)
  assert.match(toastCss, /\.el-message\.is-right\.el-message-fade-leave-active[\s\S]*animation:\s*toast-slide-out-right/)
  assert.match(toastCss, /\.el-message__icon[\s\S]*border-right:/)
  assert.match(toastCss, /\.el-message__content/)
})

test('message boxes keep the Element Plus width and shrink to the viewport', async () => {
  const styles = await readFile(new URL('../src/styles/motion.scss', import.meta.url), 'utf8')
  const box = styles.match(/html:root\s+\.el-message-box\s*\{([^}]*)\}/)?.[1] ?? ''
  assert.match(box, /\bwidth:\s*var\(--el-messagebox-width,\s*420px\)/)
  assert.match(box, /max-width:\s*calc\(100vw - 32px\)/)
  assert.match(box, /overflow-y:\s*auto/)
})

test('page errors announce changed text once and leave retry controls in the popover', async () => {
  const { h, Fragment, createTextVNode, createCommentVNode } = await import('vue')
  const { default: ts } = await import('typescript')
  const notice = await readFile(new URL('../src/components/PageErrorNotice.vue', import.meta.url), 'utf8')
  assert.match(notice, /v-error-toast="[^"]*errorText\(\$slots.default/)
  const source = await readFile(new URL('../src/utils/errorToast.ts', import.meta.url), 'utf8')
  const code = source
    .replace("from 'vue'", "from '" + import.meta.resolve('vue') + "'")
    .replace("import { ElMessage } from 'element-plus'", `
      export const messages = []
      const ElMessage = { error: options => messages.push(options) }
      class HTMLElement {}
      const document = { body: {}, fullscreenElement: null }
    `)
  const js = ts.transpileModule(code, {
    compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 },
  }).outputText
  const { errorText, vErrorToast, messages } = await import('data:text/javascript;base64,' + Buffer.from(js).toString('base64'))

  const value = errorText([
    h(Fragment, [createCommentVNode('v-if'), h('p', [createTextVNode('创建失败'), h('span', '区域配额不足')])]),
    h('button', '重试'), h({ name: 'GhostBtn' }, null, { default: () => '刷新' }),
  ])
  assert.equal(value, '创建失败 区域配额不足')
  const element = { closest: () => null }
  vErrorToast(element, { value })
  vErrorToast(element, { value, oldValue: value })
  vErrorToast(element, { value: '', oldValue: value })
  const modal = {}
  vErrorToast({ closest: () => modal }, { value: '验证码发送失败', oldValue: '' })
  assert.deepEqual(messages.map(item => item.message), [value, '验证码发送失败'])
  assert.equal(messages[0].grouping, true)
  assert.equal(messages[1].appendTo, modal)
})
