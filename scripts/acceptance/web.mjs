import assert from 'node:assert/strict'
import { mkdir, readFile, writeFile } from 'node:fs/promises'
import { resolve } from 'node:path'
import { chromium } from 'playwright'

if (process.env.PLAYWRIGHT_CDP_URL) {
  try {
    const endpoint = new URL(process.env.PLAYWRIGHT_CDP_URL)
    assert.ok(['http:', 'ws:'].includes(endpoint.protocol) && endpoint.hostname === '127.0.0.1'
      && !endpoint.username && !endpoint.password && !endpoint.search && !endpoint.hash)
  } catch { throw new Error('Use a task-owned loopback CDP endpoint') }
}

const [sessionFile, outputDirectory] = process.argv.slice(2)
if (!sessionFile || !outputDirectory) {
  throw new Error('Usage: node scripts/acceptance/web.mjs PRIVATE_SESSION_FILE NEW_OUTPUT_DIRECTORY')
}
const session = JSON.parse(await readFile(sessionFile, 'utf8'))
const output = resolve(outputDirectory)
await mkdir(output)
const browser = process.env.PLAYWRIGHT_CDP_URL ? await chromium.connectOverCDP(process.env.PLAYWRIGHT_CDP_URL) : await chromium.launch({
  headless: true,
  ...(process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE ? { executablePath: process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE } : {})
})
const evidence = { boundary: 'actual Web interactions against dedicated S12 API; no route fixtures', passed: false, requests: [], errors: [], checks: [] }
let failure
try {
const page = process.env.PLAYWRIGHT_CDP_URL ? await browser.contexts()[0].newPage()
  : await browser.newPage({ viewport: { width: 1280, height: 900 }, acceptDownloads: true, reducedMotion: 'reduce' })
await page.setViewportSize({ width: 1280, height: 900 })
await page.emulateMedia({ reducedMotion: 'reduce' })
await page.bringToFront()
page.setDefaultTimeout(30000)
page.on('pageerror', error => evidence.errors.push(error.message))
page.on('request', request => {
  const url = new URL(request.url())
  // 不保存凭证、签名 query 或请求正文。
  evidence.requests.push({ origin: url.origin, path: url.pathname, method: request.method() })
})
const check = description => evidence.checks.push(description)
const submitted = () => evidence.requests.filter(request => request.method === 'POST' &&
  ['/media/upload-url', '/analysis/ai', '/analysis/route', '/analysis/agent-revise'].includes(request.path))
  await page.goto('http://127.0.0.1:15173/', { waitUntil: 'domcontentloaded' })
  await writeFile(resolve(output, 'initial.aria.txt'), await page.locator('body').ariaSnapshot(), 'utf8')
  await page.getByRole('button', { name: '登录 / 注册', exact: true }).click()
  await page.getByLabel('用户名', { exact: true }).fill(session.username)
  try {
    await page.getByLabel('密码', { exact: true }).fill(session.password)
  } catch {
    throw new Error('Credential input failed; original Playwright error omitted')
  }
  const [loginResponse] = await Promise.all([
    page.waitForResponse(response => new URL(response.url()).pathname === '/user/login' && response.request().method() === 'POST'),
    page.getByRole('button', { name: '立即登录', exact: true }).click()
  ])
  const login = await loginResponse.json()
  assert.equal(login.code, 0)
  assert.equal(typeof login.data?.token, 'string')
  // Vite 合法代理的浏览器 origin 为 15173。用 UI 会话直连专用 API，核对实际实例身份。
  const dedicated = await page.request.get('http://127.0.0.1:19190/media/list', {
    headers: { Authorization: `Bearer ${login.data.token}` }
  })
  assert.equal(dedicated.status(), 200)
  const dedicatedList = await dedicated.json()
  assert.equal(dedicatedList.code, 0)
  assert.ok(dedicatedList.data.some(media => media.id === session.mediaId && media.filename === session.filename))
  evidence.dedicatedApi = 'http://127.0.0.1:19190'
  check('the UI session reads the same owned media directly from the dedicated API')
  const ownedMedia = dedicatedList.data.find(media => media.id === session.mediaId)
  const displayedUploadTime = await page.evaluate(value => {
    const date = new Date(value)
    return `${date.getMonth() + 1}/${date.getDate()} ${String(date.getHours()).padStart(2, '0')}:${String(date.getMinutes()).padStart(2, '0')}`
  }, ownedMedia.uploadTime)
  // 同名视频可同时存在；按专用 API 已核对的上传时间匹配真实可见卡片，歧义仍须失败。
  const card = page.locator('.project-card')
    .filter({ has: page.locator('.filename-mask', { hasText: session.filename }) })
    .filter({ has: page.locator('.time-tag').filter({ hasText: new RegExp(`^${displayedUploadTime}$`) }) })
  await card.waitFor()
  assert.equal(await card.count(), 1)
  await card.locator('.ai-core').click()
  const scopeValue = `${session.mode}:${session.goal}`
  await page.getByLabel('分析记录', { exact: true }).selectOption(scopeValue)
  await page.getByRole('button', { name: '导出 Markdown', exact: true }).waitFor()
  const report = page.locator('.sidebar-panel .markdown-content').first()
  assert.ok((await report.innerText()).trim().length > 20)
  const originalReport = await report.innerText()
  assert.equal(submitted().length, 0)
  check('login and explicit card opening read an existing report with zero new submissions')
  await writeFile(resolve(output, 'report.aria.txt'), await page.locator('body').ariaSnapshot(), 'utf8')
  await page.screenshot({ path: resolve(output, 'report-desktop.png'), fullPage: true })
  const downloadEvent = page.waitForEvent('download')
  await page.getByRole('button', { name: '导出 Markdown', exact: true }).click()
  const download = await downloadEvent
  await download.saveAs(resolve(output, 'report.md'))
  assert.ok((await readFile(resolve(output, 'report.md'), 'utf8')).trim().length > 20)
  check('Markdown export completes through the actual download action')
  const feedbackResponse = page.waitForResponse(response => new URL(response.url()).pathname === '/analysis/agent-feedback' &&
    response.request().method() === 'POST')
  await page.getByRole('button', { name: '赞', exact: true }).click()
  const feedback = await feedbackResponse
  assert.equal(feedback.status(), 200)
  assert.equal((await feedback.json()).code, 0)
  assert.equal(submitted().length, 0)
  check('feedback saves successfully without a new analysis or revision submission')
  const previousAnswers = await page.locator('.follow-up-entry').count()
  await page.getByLabel('基于视频继续追问').fill('请指出视频中一个主要结论及其时间证据。')
  const followUpResponse = page.waitForResponse(response => new URL(response.url()).pathname === '/analysis/follow-up', { timeout: 180000 })
  await page.getByRole('button', { name: '追问', exact: true }).click()
  const followUp = await followUpResponse
  assert.equal(followUp.status(), 200)
  const answer = await followUp.json()
  assert.equal(answer.code, 0)
  assert.ok(typeof answer.data === 'string' && answer.data.trim())
  await page.waitForFunction(count => document.querySelectorAll('.follow-up-entry').length === count + 1, previousAnswers)
  const expectedAnswer = await page.evaluate(async markdown => {
    const { renderMarkdown } = await import('/src/markdown.js')
    const detached = document.createElement('div')
    detached.innerHTML = renderMarkdown(markdown)
    return detached.textContent.replace(/\s+/g, ' ').trim()
  }, answer.data)
  const latestAnswer = await page.locator('.follow-up-entry').last().locator('.markdown-content').textContent()
  assert.equal(latestAnswer.replace(/\s+/g, ' ').trim(), expectedAnswer)
  check('a real follow-up request renders its answer in the existing report scope')
  await page.screenshot({ path: resolve(output, 'follow-up-desktop.png'), fullPage: true })
  const playback = page.locator('video')
  assert.equal(await playback.count(), 1)
  await page.waitForFunction(() => {
    const video = document.querySelector('video')
    return video && (video.readyState >= 1 || video.error)
  }, null, { timeout: 30000 })
  assert.equal(await playback.evaluate(video => video.error === null), true)
  assert.ok(await playback.evaluate(video => Number.isFinite(video.duration) && video.duration > 0))
  check('the unmodified signed MinIO URL loads real video metadata in the browser')
  const timestamps = report.locator('a[href^="#video-t="]')
  assert.ok(await timestamps.count() > 0)
  const timestampHrefs = await timestamps.evaluateAll(links => links.map(link => link.getAttribute('href')))
  const nonzeroIndex = timestampHrefs.findIndex(href => Number(href.split('=')[1]) > 0)
  assert.ok(nonzeroIndex >= 0, 'A nonzero report timestamp is required for seek acceptance')
  const timestamp = timestamps.nth(nonzeroIndex)
  const requestedSeconds = Number((await timestamp.getAttribute('href')).split('=')[1])
  const duration = await playback.evaluate(video => video.duration)
  const expectedSeconds = Math.min(requestedSeconds, Math.max(0, duration - 0.1))
  await timestamp.click()
  await page.waitForFunction(expected => {
    const video = document.querySelector('video')
    return video && !video.seeking && Math.abs(video.currentTime - expected) < 2
  }, expectedSeconds)
  await playback.evaluate(video => video.pause())
  evidence.timestamp = { requestedSeconds, expectedSeconds, actualSeconds: await playback.evaluate(video => video.currentTime) }
  check('clicking a real report timestamp seeks the saved video to its bounded time')
  await page.screenshot({ path: resolve(output, 'timestamp-playback.png'), fullPage: true })
  await page.setViewportSize({ width: 390, height: 844 })
  await page.screenshot({ path: resolve(output, 'report-mobile.png'), fullPage: true })
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true)
  check('the narrow viewport has no document-level horizontal overflow')
  await page.keyboard.press('Escape')
  assert.equal(await page.locator('video').count(), 0)
  await page.reload({ waitUntil: 'domcontentloaded' })
  await card.waitFor()
  assert.equal(await card.count(), 1)
  await card.locator('.ai-core').click()
  await page.getByLabel('分析记录', { exact: true }).selectOption(scopeValue)
  await page.getByRole('button', { name: '导出 Markdown', exact: true }).waitFor()
  assert.equal(await report.innerText(), originalReport)
  assert.equal(submitted().length, 0)
  check('closing releases the player; reload and reopen make zero new submissions')
  assert.ok(evidence.requests.filter(request => request.origin !== 'http://127.0.0.1:19000'
    && /^\/(user|media|analysis|admin|health)(\/|$)/.test(request.path))
    .every(request => ['http://127.0.0.1:15173', 'http://127.0.0.1:19190'].includes(request.origin)))
  assert.deepEqual(evidence.errors, [])
  evidence.passed = true
} catch (error) {
  failure = error
} finally {
  try {
    await writeFile(resolve(output, 'web-evidence.json'), JSON.stringify(evidence, null, 2), 'utf8')
  } catch {
    failure ??= new Error('Acceptance evidence could not be saved')
  } finally {
    try { await browser.close() } catch { failure ??= new Error('Acceptance browser could not be closed') }
  }
}
if (failure) throw failure
