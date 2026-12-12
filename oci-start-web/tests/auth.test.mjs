import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { generateKeyPairSync, privateDecrypt, constants } from 'node:crypto'
import test from 'node:test'
import ts from 'typescript'

const source = await readFile(new URL('../src/api/auth.ts', import.meta.url), 'utf8')
const { outputText } = ts.transpileModule(source, { compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 } })
const auth = await import(`data:text/javascript;base64,${Buffer.from(outputText).toString('base64')}`)
const config = { siteLogoName: 'OCI', publicKey: 'key', allowRegister: false, githubEnabled: false, googleEnabled: false, turnstileEnabled: false, turnstileSiteKey: '', messageEnabled: false, mfaEnabled: false, locale: 'zh_CN' }
const values = { username: 'test', password: 'test-password', remember: true, method: 'message', verificationCode: 'AB12CD34', mfaCode: '123456', turnstileToken: 'challenge-token' }
const json = (body, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })

function response(t, result) { t.mock.method(globalThis, 'fetch', async () => result) }

test('all verification configurations submit only the selected enabled factor', () => {
  for (const messageEnabled of [false, true]) for (const mfaEnabled of [false, true]) for (const method of ['message', 'mfa']) {
    const body = auth.loginPayload({ ...values, method }, { ...config, messageEnabled, mfaEnabled }, () => 'encrypted')
    assert.equal(body.get('password'), 'encrypted')
    assert.equal(body.get('remember-me'), 'true')
    assert.equal(body.has('verificationCode'), messageEnabled && method === 'message')
    assert.equal(body.has('mfaCode'), mfaEnabled && method === 'mfa')
  }
})

test('message login codes accept eight ASCII letters/numbers, normalize lowercase, and leave MFA unchanged', () => {
  assert.equal(auth.normalizeLoginVerificationCode(' ab12cd34 '), 'AB12CD34')
  assert.equal(auth.isLoginVerificationCode(' ab12cd34 '), true)
  for (const code of ['654321', 'ABC1234', 'ABC123456', 'AB12-CD3', 'AB12 CD3', 'ＡＢ１２ＣＤ３４', '中文AB1234']) {
    assert.equal(auth.isLoginVerificationCode(code), false)
  }
  const message = auth.loginPayload({ ...values, verificationCode: ' ab12cd34 ' }, { ...config, messageEnabled: true }, () => 'encrypted')
  assert.equal(message.get('verificationCode'), 'AB12CD34')
  const mfa = auth.loginPayload({ ...values, method: 'mfa' }, { ...config, messageEnabled: true, mfaEnabled: true }, () => 'encrypted')
  assert.equal(mfa.get('mfaCode'), '123456')
  assert.equal(mfa.has('verificationCode'), false)
})

test('encryption failure never returns a plaintext payload; challenge token is included only when enabled', () => {
  assert.throws(() => auth.loginPayload(values, config, () => false), { key: 'encryption' })
  assert.equal(auth.loginPayload(values, config, () => 'encrypted').has('cf-turnstile-response'), false)
  assert.equal(auth.loginPayload(values, { ...config, turnstileEnabled: true }, () => 'encrypted').get('cf-turnstile-response'), 'challenge-token')
})

test('bundled RSA implementation encrypts a value that the server-compatible private key decrypts', async () => {
  const { publicKey, privateKey } = generateKeyPairSync('rsa', { modulusLength: 2048 })
  const originalWindow = globalThis.window
  globalThis.window = { crypto: globalThis.crypto, addEventListener() {}, removeEventListener() {} }
  try {
    const { default: JSEncrypt } = await import('../src/views/auth/vendor/jsencrypt.js')
    const rsa = new JSEncrypt()
    rsa.setPublicKey(publicKey.export({ type: 'spki', format: 'pem' }).toString())
    const ciphertext = rsa.encrypt('验证-password-123')
    assert.ok(ciphertext)
    // Inspect PKCS#1 v1.5 padding manually because current Node disables its privateDecrypt shortcut.
    const block = privateDecrypt({ key: privateKey, padding: constants.RSA_NO_PADDING }, Buffer.from(ciphertext, 'base64'))
    assert.equal(block[0], 0)
    assert.equal(block[1], 2)
    assert.equal(block.subarray(block.indexOf(0, 2) + 1).toString('utf8'), '验证-password-123')
  } finally { globalThis.window = originalWindow }
})

test('a 401 credential failure surfaces the JSON error without navigating', async t => {
  response(t, json({ success: false, message: 'Credentials rejected' }, 401))
  await assert.rejects(auth.signIn(new URLSearchParams()), { key: 'failed', detail: 'Credentials rejected' })
})

test('a followed HTML login redirect cannot be mistaken for successful authentication', async t => {
  response(t, new Response('<html><form>Login</form></html>', { status: 200 }))
  await assert.rejects(auth.signIn(new URLSearchParams()), { key: 'invalidResponse' })
})

test('successful login respects the server mobile destination', async t => {
  response(t, json({ success: true, redirectUrl: '/m/tenants' }))
  assert.equal(await auth.signIn(new URLSearchParams()), '/m/tenants')
})

test('redirect targets reject script, protocol-relative, backslash and login loop paths', () => {
  for (const value of ['javascript:alert(1)', '//external.example', '/\\external.example', '/login?error=true', '/m/login', '\r\n/index', null]) assert.equal(auth.safeLoginRedirect(value), '/index')
  assert.equal(auth.safeLoginRedirect('/main?path=%2Ftenants%2Flist'), '/main?path=%2Ftenants%2Flist')
})

test('registration preserves successful empty-body responses', async t => {
  response(t, new Response(null, { status: 200 }))
  await auth.registerAccount('account', 'password')
})

test('registration preserves plain-text backend error messages', async t => {
  response(t, new Response('Registration is disabled', { status: 400 }))
  await assert.rejects(auth.registerAccount('account', 'password'), { key: 'failed', detail: 'Registration is disabled' })
})

test('OAuth preserves remember-me and accepts the provider HTTPS redirect', async t => {
  const fetch = t.mock.method(globalThis, 'fetch', async () => new Response('https://github.com/login/oauth/authorize?state=example'))
  assert.equal(await auth.oauthLoginUrl('github', true), 'https://github.com/login/oauth/authorize?state=example')
  assert.equal(fetch.mock.calls[0].arguments[0], '/api/github/login/url?remember-me=on')
})

test('bootstrap refuses missing security flags or public keys', async t => {
  response(t, json({ ...config, publicKey: '' }))
  await assert.rejects(auth.fetchAuthBootstrap('zh'), { key: 'invalidResponse' })
})

test('hung authentication requests time out and remove their timeout handle', async t => {
  let fireTimeout, duration, cleared = false, requestSignal
  t.mock.method(globalThis, 'setTimeout', (callback, delay) => { fireTimeout = callback; duration = delay; return 'auth-timeout' })
  t.mock.method(globalThis, 'clearTimeout', handle => { assert.equal(handle, 'auth-timeout'); cleared = true })
  t.mock.method(globalThis, 'fetch', (_path, init) => {
    requestSignal = init.signal
    return new Promise((_resolve, reject) => init.signal.addEventListener('abort', () => reject(new DOMException('Aborted', 'AbortError')), { once: true }))
  })
  const request = auth.fetchAuthBootstrap('en')
  assert.equal(duration, 20000)
  fireTimeout()
  await assert.rejects(request, { key: 'network' })
  assert.equal(requestSignal.aborted, true)
  assert.equal(cleared, true)
})

test('unmount cancellation reaches fetch and retains AbortError instead of reporting a network failure', async t => {
  const controller = new AbortController()
  let requestSignal
  t.mock.method(globalThis, 'fetch', (_path, init) => {
    requestSignal = init.signal
    return new Promise((_resolve, reject) => init.signal.addEventListener('abort', () => reject(new DOMException('Aborted', 'AbortError')), { once: true }))
  })
  const request = auth.fetchAuthBootstrap('zh', controller.signal)
  controller.abort()
  await assert.rejects(request, { name: 'AbortError' })
  assert.equal(requestSignal.aborted, true)
})

test('disabled password recovery has no callable API client exports', () => {
  for (const name of ['sendResetCode', 'verifyResetCode', 'resetPassword']) assert.equal(name in auth, false)
})

test('bootstrap supports legacy payloads and validates optional server-wide login status fields', async t => {
  const fetch = t.mock.method(globalThis, 'fetch', async () => json(config))
  assert.equal((await auth.fetchAuthBootstrap('zh')).loginBlocked, undefined)
  const locked = { ...config, authenticated: false, loginBlocked: true, loginBlockedUntil: '2026-10-25T00:00+08:00', loginBlockedMessage: 'New logins paused' }
  fetch.mock.mockImplementation(async () => json(locked))
  assert.deepEqual(await auth.fetchAuthBootstrap('en'), locked)
  for (const invalid of [{ authenticated: 'true' }, { loginBlocked: 'false' }, { loginBlockedUntil: 123 }, { loginBlockedMessage: {} }]) {
    fetch.mock.mockImplementation(async () => json({ ...locked, ...invalid }))
    await assert.rejects(auth.fetchAuthBootstrap('zh'), { key: 'invalidResponse' })
  }
})

test('blocked login responses retain the status, deadline and safe message without redirecting', async t => {
  response(t, json({ success: false, message: 'New logins paused', loginBlocked: true, loginBlockedUntil: '2026-10-25T00:00+08:00' }, 403))
  await assert.rejects(auth.signIn(new URLSearchParams()), { key: 'failed', detail: 'New logins paused', status: 403, loginBlocked: true, loginBlockedUntil: '2026-10-25T00:00+08:00' })
})

test('OAuth and code-sending security failures preserve safe server text and HTTP status', async t => {
  const fetch = t.mock.method(globalThis, 'fetch', async () => new Response('Login state unavailable', { status: 503 }))
  await assert.rejects(auth.sendLoginCode('existing'), { key: 'failed', detail: 'Login state unavailable', status: 503 })
  fetch.mock.mockImplementation(async () => new Response('New logins paused', { status: 403 }))
  await assert.rejects(auth.oauthLoginUrl('google', false), { key: 'failed', detail: 'New logins paused', status: 403 })
  fetch.mock.mockImplementation(async () => json({ message: 'New logins paused' }, 403))
  await assert.rejects(auth.oauthLoginUrl('github', false), { key: 'failed', detail: 'New logins paused', status: 403 })
  fetch.mock.mockImplementation(async () => new Response('<html>Gateway error</html>', { status: 503 }))
  await assert.rejects(auth.oauthLoginUrl('google', false), { key: 'failed', detail: '', status: 503 })
})

test('bootstrap validates optional tenancy gate fields without leaking tenancy when unverified', async t => {
  const gated = { ...config, tenancyGateEnabled: true, tenancyVerified: false, verifiedTenancyName: '' }
  const fetch = t.mock.method(globalThis, 'fetch', async () => json(gated))
  assert.deepEqual(await auth.fetchAuthBootstrap('zh'), gated)
  for (const invalid of [{ tenancyGateEnabled: 'yes' }, { tenancyVerified: 1 }, { verifiedTenancyName: 42 }]) {
    fetch.mock.mockImplementation(async () => json({ ...gated, ...invalid }))
    await assert.rejects(auth.fetchAuthBootstrap('zh'), { key: 'invalidResponse' })
  }
})

test('verifyLoginTenancy, resetLoginTenancy and loginPayload handle tenancy gate cleanly', async t => {
  const fetch = t.mock.method(globalThis, 'fetch', async () => json({ success: true, verified: true, tenancyName: 'my-cloud-prod' }))
  const verified = await auth.verifyLoginTenancy('  my-cloud-prod  ')
  assert.deepEqual(verified, { verified: true, tenancyName: 'my-cloud-prod' })
  assert.equal(fetch.mock.calls[0].arguments[0], '/api/auth/verify-tenancy')
  assert.equal(JSON.parse(fetch.mock.calls[0].arguments[1].body).tenancyName, 'my-cloud-prod')

  fetch.mock.mockImplementation(async () => json({ success: false, message: '云账户（租户）名称无效，请核对后重试' }, 400))
  await assert.rejects(auth.verifyLoginTenancy('wrong-name'), { key: 'failed', detail: '云账户（租户）名称无效，请核对后重试', status: 400 })

  fetch.mock.mockImplementation(async () => json({ success: true }))
  await auth.resetLoginTenancy()
  assert.equal(fetch.mock.calls.at(-1).arguments[0], '/api/auth/reset-tenancy')

  const payloadWithoutTenancy = auth.loginPayload(values, config, () => 'encrypted')
  assert.equal(payloadWithoutTenancy.has('tenancyName'), false)
  const payloadWithTenancy = auth.loginPayload({ ...values, tenancyName: ' my-cloud-prod ' }, config, () => 'encrypted')
  assert.equal(payloadWithTenancy.get('tenancyName'), 'my-cloud-prod')
})

test('bootstrap and verifyLoginSecurityQuestion handle custom security question challenge cleanly', async t => {
  const locked = {
    ...config,
    securityQuestionRequired: true,
    securityQuestion: '我的第一只宠物叫什么？',
    securityQuestionRemainingAttempts: 2,
    securityQuestionMaxAttempts: 3,
  }
  const fetch = t.mock.method(globalThis, 'fetch', async () => json(locked))
  assert.deepEqual(await auth.fetchAuthBootstrap('zh'), locked)

  fetch.mock.mockImplementation(async () => json({
    success: false,
    code: 423,
    securityQuestionRequired: true,
    securityQuestion: '我的第一只宠物叫什么？',
    remainingAttempts: 2,
    maxAttempts: 3,
    message: '请先回答自定义安全问题',
  }, 423))
  await assert.rejects(auth.verifyLoginTenancy('bad'), {
    key: 'failed',
    status: 423,
    securityQuestionRequired: true,
    securityQuestion: '我的第一只宠物叫什么？',
    remainingAttempts: 2,
    maxAttempts: 3,
  })

  fetch.mock.mockImplementation(async () => json({ success: true, unlocked: true }))
  assert.deepEqual(await auth.verifyLoginSecurityQuestion('  旺财  '), { unlocked: true })
  assert.equal(fetch.mock.calls.at(-1).arguments[0], '/api/auth/verify-security-question')
  assert.equal(JSON.parse(fetch.mock.calls.at(-1).arguments[1].body).answer, '旺财')
})
