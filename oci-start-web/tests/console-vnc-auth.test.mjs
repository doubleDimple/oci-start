import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import test from 'node:test'
import ts from 'typescript'

const consoleSource = (await readFile(new URL('../src/api/console.ts', import.meta.url), 'utf8'))
  .replace("import { isAxiosError, isCancel } from 'axios'", 'const isAxiosError = () => false; const isCancel = () => false')
  .replace("import { tenantGet, tenantPost } from './tenant'", 'const tenantGet = async () => null; const tenantPost = async () => null')
const { outputText } = ts.transpileModule(consoleSource, {
  compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 },
})
const consoleApi = await import(`data:text/javascript;base64,${Buffer.from(outputText).toString('base64')}`)

test('isAuthenticatedVncPath only accepts strict /ws/vnc/{token} paths and rejects traversal or query strings', () => {
  const validToken = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdef0123456789_'
  assert.equal(consoleApi.isAuthenticatedVncPath(`/ws/vnc/${validToken}`), true)
  assert.equal(consoleApi.isAuthenticatedVncPath('/ws/vnc/short'), false)
  assert.equal(consoleApi.isAuthenticatedVncPath(`/ws/vnc/${validToken}?satoken=abc`), false)
  assert.equal(consoleApi.isAuthenticatedVncPath(`/ws/vnc/../${validToken}`), false)
  assert.equal(consoleApi.isAuthenticatedVncPath('/websockify/6080'), false)
  assert.equal(consoleApi.isAuthenticatedVncPath(null), false)
})

test('getAuthenticatedVncUrl builds same-origin ws/wss URL and rejects invalid paths', () => {
  const originalWindow = globalThis.window
  const validPath = '/ws/vnc/ABCDEFGHIJKLMNOPQRSTUVWXYZabcdef0123456789_'
  try {
    globalThis.window = { location: { protocol: 'https:', host: 'panel.example.com' } }
    assert.equal(
      consoleApi.getAuthenticatedVncUrl(validPath),
      `wss://panel.example.com${validPath}`,
    )

    globalThis.window = { location: { protocol: 'http:', host: '127.0.0.1:9856' } }
    assert.equal(
      consoleApi.getAuthenticatedVncUrl(validPath),
      `ws://127.0.0.1:9856${validPath}`,
    )

    assert.throws(() => consoleApi.getAuthenticatedVncUrl('/websockify/6080'))
  } finally {
    globalThis.window = originalWindow
  }
})

test('useConsoleSession prefers authenticated vncPath before falling back to legacy websockifyPort', async () => {
  const source = await readFile(new URL('../src/views/terminal/useConsoleSession.ts', import.meta.url), 'utf8')
  const authIdx = source.indexOf('if (isAuthenticatedVncPath(event.vncPath))')
  const legacyIdx = source.indexOf('getVncUrl(event.websockifyPort)')
  assert.ok(authIdx > 0, 'useConsoleSession should inspect event.vncPath')
  assert.ok(legacyIdx > authIdx, 'authenticated vncPath branch must execute before legacy websockifyPort fallback')
})
