import assert from 'node:assert/strict'
import { randomBytes } from 'node:crypto'
import { mkdir, writeFile } from 'node:fs/promises'
import { basename, resolve } from 'node:path'
import { chromium } from 'playwright'

if (process.env.PLAYWRIGHT_CDP_URL) {
  try {
    const endpoint = new URL(process.env.PLAYWRIGHT_CDP_URL)
    assert.ok(['http:', 'ws:'].includes(endpoint.protocol) && endpoint.hostname === '127.0.0.1'
      && !endpoint.username && !endpoint.password && !endpoint.search && !endpoint.hash)
  } catch { throw new Error('Use a task-owned loopback CDP endpoint') }
}

const [video, outputDirectory, action, ...extra] = process.argv.slice(2)
if (!video || !outputDirectory || (action && action !== '--analyze') || extra.length) {
  throw new Error('Usage: node scripts/acceptance/web-intake.mjs VIDEO NEW_OUTPUT_DIRECTORY [--analyze]')
}
const analyze = action === '--analyze'
const output = resolve(outputDirectory)
await mkdir(output)
const account = { username: `s12ui${randomBytes(6).toString('hex')}`, password: `S12${randomBytes(12).toString('hex')}` }
await writeFile(resolve(output, 'private-account.json'), JSON.stringify(account), { mode: 0o600 })
const evidence = { passed: false, boundary: analyze ? 'actual local upload, manual analysis submission and scoped report' : 'actual registration, login, local chunk upload and playback; no model operation',
  requests: [], blockedModelPaths: [], checks: [], errors: [] }
const browser = process.env.PLAYWRIGHT_CDP_URL
  ? await chromium.connectOverCDP(process.env.PLAYWRIGHT_CDP_URL)
  : await chromium.launch({ headless: true,
    ...(process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE ? { executablePath: process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE } : {}) })
let failure
let allowSubmission = false
try {
const page = process.env.PLAYWRIGHT_CDP_URL ? await browser.contexts()[0].newPage()
  : await browser.newPage({ viewport: { width: 1280, height: 900 }, reducedMotion: 'reduce' })
await page.setViewportSize({ width: 1280, height: 900 })
await page.emulateMedia({ reducedMotion: 'reduce' })
await page.bringToFront()
page.setDefaultTimeout(30000)
page.on('pageerror', error => evidence.errors.push(error.message))
page.on('request', request => {
  const url = new URL(request.url())
  evidence.requests.push({ origin: url.origin, path: url.pathname, method: request.method() })
})
// 不允许本地接入验收意外调用模型；遇到这类请求立即阻断并使验收失败，不伪造成功响应。
await page.route('**/*', async route => {
  const path = new URL(route.request().url()).pathname
  if (/^\/analysis\/(ai|route|agent-revise|follow-up|transcribe|evidence-search)$/.test(path)
      && !(allowSubmission && path === '/analysis/ai' && route.request().method() === 'POST')) {
    evidence.blockedModelPaths.push(path)
    await route.abort('blockedbyclient')
  } else await route.continue()
})
  await page.goto('http://127.0.0.1:15173/', { waitUntil: 'domcontentloaded' })
  await page.getByRole('button', { name: '登录 / 注册', exact: true }).click()
  await page.getByRole('button', { name: '去注册', exact: true }).click()
  await page.getByLabel('用户名', { exact: true }).fill(account.username)
  try {
    await page.getByLabel('密码', { exact: true }).fill(account.password)
  } catch {
    throw new Error('Credential input failed; original Playwright error omitted')
  }
  await page.getByLabel('昵称', { exact: true }).fill('S12 本地验收')
  await page.getByRole('button', { name: '提交注册', exact: true }).click()
  await page.getByText('注册成功，账号密码已保留，直接点“立即登录”即可', { exact: true }).waitFor()
  const listEvent = page.waitForResponse(response => new URL(response.url()).pathname === '/media/list' && response.status() === 200)
  const [loginResponse] = await Promise.all([
    page.waitForResponse(response => new URL(response.url()).pathname === '/user/login' && response.request().method() === 'POST'),
    page.getByRole('button', { name: '立即登录', exact: true }).click()
  ])
  const login = await loginResponse.json()
  assert.equal(login.code, 0)
  assert.equal(typeof login.data?.token, 'string')
  // UI token 必须在独立 API 的受保护入口有效，不能只凭页面访问地址认定代理目标正确。
  const dedicated = await page.request.get('http://127.0.0.1:19190/media/list', {
    headers: { Authorization: `Bearer ${login.data.token}` }
  })
  assert.equal(dedicated.status(), 200)
  const dedicatedList = await dedicated.json()
  assert.equal(dedicatedList.code, 0)
  assert.equal(dedicatedList.data.length, 0)
  evidence.dedicatedApi = 'http://127.0.0.1:19190'
  const list = await (await listEvent).json()
  assert.equal(list.code, 0)
  assert.deepEqual(list.data, [])
  await page.getByRole('button', { name: '退出登录', exact: true }).waitFor()
  evidence.checks.push('actual registration and login produce an empty account media library')
  await page.screenshot({ path: resolve(output, 'empty-library.png'), fullPage: true })
  await page.locator('#file-input').setInputFiles(resolve(video))
  const card = page.locator('.project-card').filter({ has: page.locator('.filename-mask', { hasText: basename(video) }) })
  await card.waitFor({ timeout: 180000 })
  assert.equal(await card.count(), 1)
  const playback = page.locator('video')
  await playback.waitFor()
  await page.waitForFunction(() => {
    const video = document.querySelector('video')
    return video && (video.readyState >= 1 || video.error)
  })
  assert.equal(await playback.evaluate(video => video.error === null && Number.isFinite(video.duration) && video.duration > 0), true)
  await playback.click()
  await page.waitForFunction(() => {
    const video = document.querySelector('video')
    return video && !video.paused && video.currentTime > 0.5
  })
  assert.deepEqual(evidence.blockedModelPaths, [])
  evidence.checks.push('UI chunk upload saves exactly one card; clicking real signed playback advances the video without a model submission')
  await writeFile(resolve(output, 'saved.aria.txt'), await page.locator('body').ariaSnapshot(), 'utf8')
  await page.screenshot({ path: resolve(output, 'saved-desktop.png'), fullPage: true })
  await page.setViewportSize({ width: 390, height: 844 })
  await page.screenshot({ path: resolve(output, 'saved-mobile.png'), fullPage: true })
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true)
  await page.keyboard.press('Escape')
  assert.equal(await page.locator('video').count(), 0)
  await page.reload({ waitUntil: 'domcontentloaded' })
  await card.waitFor()
  await card.locator('.ai-core').click()
  await page.locator('video').waitFor()
  assert.deepEqual(evidence.blockedModelPaths, [])
  evidence.checks.push('close releases the player; refresh and explicit reopen create no model operation')
  if (analyze) {
    await page.setViewportSize({ width: 1280, height: 900 })
    const goal = 'S12 acceptance: explain the video with timed evidence'
    const mode = 'GENERAL'
    await page.getByRole('button', { name: /^通用/ }).click()
    await page.getByLabel('分析目标', { exact: true }).fill(goal)
    allowSubmission = true
    const [admitted] = await Promise.all([
      page.waitForResponse(response => new URL(response.url()).pathname === '/analysis/ai' && response.request().method() === 'POST'),
      page.getByRole('button', { name: '开始分析', exact: true }).click()
    ])
    allowSubmission = false
    const scope = new URL(admitted.url()).searchParams
    const mediaId = Number(scope.get('id'))
    assert.ok(Number.isSafeInteger(mediaId) && mediaId > 0)
    assert.equal(scope.get('goal'), goal)
    assert.equal(scope.get('mode'), mode)
    assert.ok([200, 202].includes(admitted.status()))
    assert.equal((await admitted.json()).code, 0)
    Object.assign(evidence, { mediaId, goal, mode })
    await page.screenshot({ path: resolve(output, 'manual-start.png'), fullPage: true })
    await page.getByRole('button', { name: '导出 Markdown', exact: true }).waitFor({ timeout: 600000 })
    const report = page.locator('.sidebar-panel .markdown-content').first()
    const original = await report.innerText()
    assert.ok(original.trim().length > 20)
    await page.screenshot({ path: resolve(output, 'manual-report.png'), fullPage: true })
    await page.keyboard.press('Escape')
    const [readback] = await Promise.all([
      page.waitForResponse(response => {
        const url = new URL(response.url())
        return url.pathname === '/analysis/analysis-status' && url.searchParams.get('id') === String(mediaId)
          && url.searchParams.get('mode') === mode && url.searchParams.get('goal') === goal
      }), card.locator('.ai-core').click()
    ])
    assert.equal(readback.status(), 200)
    const status = await readback.json()
    assert.equal(status.code, 0)
    assert.equal(status.data?.state, 'COMPLETED')
    assert.match(status.data?.completionId ?? '', /^[0-9a-f-]{36}$/i)
    await page.getByRole('button', { name: '导出 Markdown', exact: true }).waitFor()
    assert.equal(await report.innerText(), original)
    assert.equal(evidence.requests.filter(r => r.path === '/analysis/ai' && r.method === 'POST').length, 1)
    assert.deepEqual(evidence.blockedModelPaths, [])
    evidence.completionId = status.data.completionId
    await writeFile(resolve(output, 'private-browser-session.json'),
      JSON.stringify({ ...account, mediaId, filename: basename(video), goal, mode, completionId: evidence.completionId }), { mode: 0o600 })
    evidence.checks.push('manual start submits once; same media, goal and mode reopen the completed report')
    await page.keyboard.press('Escape')
  } else {
  await page.keyboard.press('Escape')
  page.once('dialog', dialog => dialog.accept())
  const deleted = page.waitForResponse(response => new URL(response.url()).pathname === '/media/delete')
  await card.getByRole('button', { name: `删除 ${basename(video)}`, exact: true }).click()
  assert.equal((await (await deleted).json()).code, 0)
  await card.waitFor({ state: 'detached' })
  evidence.checks.push('owned media deletion completes through the actual UI')
  }
  await page.getByRole('button', { name: '退出登录', exact: true }).click()
  await page.getByRole('button', { name: '登录 / 注册', exact: true }).waitFor()
  assert.deepEqual(evidence.errors, [])
  assert.deepEqual(evidence.blockedModelPaths, [])
  evidence.checks.push('explicit logout completes through the actual UI')
  assert.ok(evidence.requests.filter(request => request.origin !== 'http://127.0.0.1:19000'
    && /^\/(user|media|analysis|admin|health)(\/|$)/.test(request.path))
    .every(request => ['http://127.0.0.1:15173', 'http://127.0.0.1:19190'].includes(request.origin)))
  evidence.checks.push('UI credentials are accepted by the dedicated API and business requests use only its configured client origins')
  evidence.passed = true
} catch (error) {
  failure = error
} finally {
  try {
    await writeFile(resolve(output, 'web-intake-evidence.json'), JSON.stringify(evidence, null, 2), 'utf8')
  } catch {
    failure ??= new Error('Acceptance evidence could not be saved')
  } finally {
    try { await browser.close() } catch { failure ??= new Error('Acceptance browser could not be closed') }
  }
}
if (failure) throw failure
