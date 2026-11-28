import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { mkdir, readFile, realpath, writeFile } from 'node:fs/promises'
import { resolve } from 'node:path'
import { chromium } from 'playwright'

const [action, packagePath, outputPath, sessionPath, video, mode = 'GENERAL'] = process.argv.slice(2)
const modes = ['GENERAL', 'LEARNING', 'REVIEW', 'CREATION']
if (!['probe', 'journey'].includes(action) || !packagePath || !outputPath ||
    (action === 'journey' && (!sessionPath || !video || !['AUTO', ...modes].includes(mode)))) {
  throw new Error('Usage: mv3.mjs probe PACKAGE NEW_OUTPUT | journey PACKAGE NEW_OUTPUT PRIVATE_SESSION PUBLIC_VIDEO_URL [MODE]')
}

const api = 'http://127.0.0.1:19190'
const extension = await realpath(packagePath)
const manifest = JSON.parse(await readFile(resolve(extension, 'manifest.json'), 'utf8'))
assert.equal(manifest.manifest_version, 3)
assert.deepEqual(manifest.host_permissions, [`${api}/*`])
assert.equal(manifest.side_panel.default_path, 'sidepanel.html')
assert.equal((await readFile(resolve(extension, 'lib/config.js'), 'utf8')).trim(), `export const API_BASE = '${api}'`)

let session, sample
if (action === 'journey') {
  session = JSON.parse(await readFile(sessionPath, 'utf8'))
  if (typeof session.username !== 'string' || !session.username ||
      typeof session.password !== 'string' || !session.password) throw new Error('A private acceptance account is required')
  const url = new URL(video)
  const bv = url.pathname.match(/^\/video\/(BV[0-9A-Za-z]+)\/?$/)?.[1]
  const yt = url.searchParams.get('v')
  if (url.username || url.password) throw new Error('Public video URL cannot contain credentials')
  if (url.origin === 'https://www.bilibili.com' && bv) {
    const part = Number(url.searchParams.get('p') ?? '1')
    assert.ok(Number.isSafeInteger(part) && part > 0)
    sample = { type: 'BILIBILI', id: bv, part, url: `https://www.bilibili.com/video/${bv}?p=${part}` }
  } else if (url.origin === 'https://www.youtube.com' && url.pathname === '/watch' && /^[\w-]{11}$/.test(yt ?? '')) {
    sample = { type: 'YOUTUBE', id: yt, url: `https://www.youtube.com/watch?v=${yt}` }
  } else {
    throw new Error('Use a canonical public Bilibili BV or YouTube watch URL')
  }
}

const output = resolve(outputPath)
await mkdir(output, { mode: 0o700 })
const profile = resolve(output, 'private-profile')
await mkdir(profile, { mode: 0o700 })
const evidence = {
  action, passed: false, api, sample, requestedMode: action === 'journey' ? mode : undefined,
  boundary: 'real packaged MV3 service worker and actual sidepanel.html opened as an extension tab in isolated Chromium; no network fixtures',
  checks: [], network: [], browserErrors: 0
}
let context
let phase = 'launch'
let failure

async function openPanel() {
  context = await chromium.launchPersistentContext(profile, {
    channel: 'chromium', headless: true, viewport: { width: 390, height: 844 },
    args: [`--disable-extensions-except=${extension}`, `--load-extension=${extension}`],
    ...(process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE ? { executablePath: process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE } : {})
  })
  const matches = item => item.url().endsWith('/background.js')
  const worker = context.serviceWorkers().find(matches) ||
    await context.waitForEvent('serviceworker', { timeout: 20000, predicate: matches })
  const id = new URL(worker.url()).hostname
  assert.match(id, /^[a-p]{32}$/)
  const origin = `chrome-extension://${id}`
  if (evidence.extensionOrigin) assert.equal(origin, evidence.extensionOrigin)
  evidence.extensionOrigin = origin
  const page = await context.newPage()
  page.setDefaultTimeout(20000)
  const record = (kind, request, status) => {
    const url = new URL(request.url())
    if (!['http:', 'https:'].includes(url.protocol)) return
    // 不记录查询参数、请求头或正文。
    evidence.network.push({ phase, kind, origin: url.origin, path: url.pathname, method: request.method(), status })
  }
  page.on('request', request => record('request', request))
  page.on('response', response => record('response', response.request(), response.status()))
  page.on('pageerror', () => { evidence.browserErrors++ })
  await page.goto(`${origin}/sidepanel.html`)
  const activeManifest = await page.evaluate(() => chrome.runtime.getManifest())
  assert.deepEqual(activeManifest.host_permissions, [`${api}/*`])
  return page
}

function apiResponse(page, path, method, timeout = 20000) {
  return page.waitForResponse(response => {
    const url = new URL(response.url())
    return url.origin === api && url.pathname === path && response.request().method() === method
  }, { timeout })
}

function postPaths() {
  return evidence.network.filter(event => event.kind === 'request' && event.method === 'POST' &&
    ['/media/upload-url', '/analysis/route', '/analysis/ai', '/analysis/agent-revise'].includes(event.path)).map(event => event.path)
}

const scopeOf = url => new URL(url).searchParams

async function capture(page, name) {
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth))
  await page.screenshot({ path: resolve(output, `${name}.png`), fullPage: true })
}

function digest(text) {
  return createHash('sha256').update(text.trim()).digest('hex')
}

try {
  let page = await openPanel()
  phase = 'extension-load'
  await page.locator('#login-view').waitFor()
  await capture(page, 'login')
  evidence.checks.push('packaged MV3 service worker and login document loaded in a clean isolated profile')
  phase = 'api-connectivity'
  const health = await page.evaluate(async base => {
    const response = await fetch(`${base}/health`)
    return { status: response.status, body: await response.json() }
  }, api)
  assert.deepEqual([health.status, health.body.code, health.body.data], [200, 0, 'UP'])
  const preflight = await context.request.fetch(`${api}/user/login`, {
    method: 'OPTIONS', headers: { Origin: evidence.extensionOrigin, 'Access-Control-Request-Method': 'POST', 'Access-Control-Request-Headers': 'content-type' }
  })
  evidence.preflight = { status: preflight.status(), originAllowed: preflight.headers()['access-control-allow-origin'] === evidence.extensionOrigin }
  evidence.checks.push('extension reads real health from its packaged loopback API; explicit CORS probe recorded separately')

  if (action === 'journey') {
    phase = 'login'
    await page.locator('#login-username').fill(session.username)
    await page.locator('#login-password').fill(session.password)
    const [login] = await Promise.all([apiResponse(page, '/user/login', 'POST'), page.locator('#login-submit').click()])
    assert.equal(login.status(), 200)
    assert.equal((await login.json()).code, 0)
    await page.locator('#ready-view').waitFor()
    assert.equal(await page.locator('#import-clues button').count(), 0)
    await capture(page, 'ready')
    evidence.checks.push('real extension login succeeds with an empty local import journal')

    phase = 'manual-submit'
    const goal = '请用简体中文总结视频的核心内容，并基于可核验视频证据给出时间定位。'
    await page.locator('#video-url').fill(sample.url)
    await page.locator('#goal').fill(goal)
    await page.locator('#mode').selectOption(mode)
    const [response] = await Promise.all([apiResponse(page, '/media/upload-url', 'POST', 900000), (async () => {
      await page.locator('#submit-btn').click()
      await page.locator('#running-view').waitFor()
      await capture(page, 'progress')
    })()])
    const imported = await response.json()
    evidence.importStatus = response.status()
    evidence.importReason = imported.data?.reason ?? imported.reason
    assert.deepEqual([response.status(), imported.code], [200, 0])
    assert.ok(Number(imported.data?.id) > 0)
    evidence.mediaId = String(imported.data.id)
    evidence.checks.push('manual URL submission persists a real media and displays analysis progress')

    phase = 'report'
    const result = page.locator('#result.visible')
    await result.waitFor({ timeout: 600000 })
    assert.ok(!(await result.evaluate(element => element.classList.contains('failed'))))
    const report = await result.innerText()
    assert.ok(report.trim().length > 20)
    const posts = ['/media/upload-url', ...(mode === 'AUTO' ? ['/analysis/route'] : []), '/analysis/ai']
    assert.deepEqual(postPaths(), posts)
    assert.ok(evidence.network.some(event => event.kind === 'response' && event.path === '/analysis/analysis-events' && event.status === 200))
    evidence.reportDigest = digest(report)
    evidence.timestampControls = await result.locator('button.timestamp').count()
    await capture(page, 'report')
    evidence.checks.push('one submit chains import and analysis, subscribes to real SSE and renders the report')

    phase = 'browser-restart'
    await context.close()
    page = await openPanel()
    await page.locator('#ready-view').waitFor()
    const stored = page.locator('#import-clues > div').filter({ hasText: new RegExp(`已保存 #${evidence.mediaId}(?!\\d)`) })
    const [status, source] = await Promise.all([
      apiResponse(page, '/analysis/analysis-status', 'GET'), apiResponse(page, '/media/source', 'GET'),
      stored.getByRole('button', { name: '恢复原分析', exact: true }).click()
    ])
    assert.equal(status.status(), 200)
    assert.equal(source.status(), 200)
    const scope = scopeOf(status.url())
    assert.equal(scope.get('id'), evidence.mediaId)
    assert.equal(scope.get('goal'), goal)
    assert.ok(modes.includes(scope.get('mode')))
    if (mode !== 'AUTO') assert.equal(scope.get('mode'), mode)
    evidence.resolvedMode = scope.get('mode')
    const persisted = await status.json()
    assert.equal(persisted.code, 0)
    assert.equal(persisted.data?.state, 'COMPLETED')
    if (persisted.data.completionId) evidence.completionId = persisted.data.completionId
    const { code, data } = await source.json()
    assert.equal(code, 0)
    assert.equal(String(data.mediaId), evidence.mediaId)
    assert.equal(data.sourceType, sample.type)
    assert.equal(data.videoId, sample.id)
    if (sample.type === 'BILIBILI') assert.equal(data.part, sample.part)
    await page.locator('#result.visible').waitFor()
    assert.equal(digest(await page.locator('#result.visible').innerText()), evidence.reportDigest)
    assert.deepEqual(postPaths(), posts)
    await capture(page, 'reopened')
    evidence.checks.push('browser restart recovers the same source and report without another submission POST')
  }
  phase = 'boundary'
  assert.equal(evidence.browserErrors, 0)
  assert.ok(evidence.network.every(event => event.origin === api))
  evidence.passed = true
} catch {
  // Playwright 原始异常可能包含输入值或签名 URL。
  evidence.failurePhase = phase
  failure = `MV3 ${action} failed at ${phase}; inspect the sanitized evidence and screenshots`
} finally {
  try {
    await context?.close()
  } catch {
    evidence.passed = false
    evidence.failurePhase ||= 'browser-close'
    failure ||= 'MV3 browser did not close cleanly'
  }
  try {
    await writeFile(resolve(output, 'mv3-evidence.json'), JSON.stringify(evidence, null, 2) + '\n', { mode: 0o600 })
  } catch {
    failure ||= 'Could not write MV3 evidence'
  }
}
if (failure) throw new Error(failure)
console.log(JSON.stringify({ ...evidence, network: undefined }))
