import assert from 'node:assert/strict'
import { mkdir, readFile, writeFile } from 'node:fs/promises'
import { resolve } from 'node:path'
import { chromium } from 'playwright'

const [sessionFile, outputDirectory] = process.argv.slice(2)
if (!sessionFile || !outputDirectory) {
  throw new Error('Usage: node scripts/acceptance/web.mjs PRIVATE_SESSION_FILE NEW_OUTPUT_DIRECTORY')
}
const session = JSON.parse(await readFile(sessionFile, 'utf8'))
const output = resolve(outputDirectory)
await mkdir(output)
const browser = await chromium.launch({
  headless: true,
  ...(process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE ? { executablePath: process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE } : {})
})
const evidence = { boundary: 'actual Web interactions against dedicated S12 API; no route fixtures', passed: false, requests: [], errors: [], checks: [] }
const page = await browser.newPage({ viewport: { width: 1280, height: 900 }, acceptDownloads: true })
page.setDefaultTimeout(30000)
page.on('pageerror', error => evidence.errors.push(error.message))
page.on('request', request => {
  const url = new URL(request.url())
  // 不保存凭证、签名 query 或请求正文。
  evidence.requests.push({ origin: url.origin, path: url.pathname, method: request.method() })
})
const save = () => writeFile(resolve(output, 'web-evidence.json'), JSON.stringify(evidence, null, 2), 'utf8')
const check = description => evidence.checks.push(description)
const submitted = () => evidence.requests.filter(request => request.method === 'POST' &&
  ['/media/upload-url', '/analysis/ai', '/analysis/route', '/analysis/agent-revise'].includes(request.path))
try {
  await page.goto('http://127.0.0.1:15173/')
  await writeFile(resolve(output, 'initial.aria.txt'), await page.locator('body').ariaSnapshot(), 'utf8')
  await page.getByRole('button', { name: '登录 / 注册', exact: true }).click()
  await page.getByLabel('用户名', { exact: true }).fill(session.username)
  await page.getByLabel('密码', { exact: true }).fill(session.password)
  await page.getByRole('button', { name: '立即登录', exact: true }).click()
  const card = page.locator('.project-card').filter({ has: page.locator('.filename-mask', { hasText: session.filename }) })
  await card.waitFor()
  assert.equal(await card.count(), 1)
  await card.locator('.ai-core').click()
  await page.getByRole('button', { name: '导出 Markdown', exact: true }).waitFor()
  const report = page.locator('.sidebar-panel .markdown-content').first()
  assert.ok((await report.innerText()).trim().length > 20)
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
  await page.getByLabel('基于视频继续追问').fill('请指出视频中一个主要结论及其时间证据。')
  const followUpResponse = page.waitForResponse(response => new URL(response.url()).pathname === '/analysis/follow-up', { timeout: 180000 })
  await page.getByRole('button', { name: '追问', exact: true }).click()
  const followUp = await followUpResponse
  assert.equal(followUp.status(), 200)
  const answer = await followUp.json()
  assert.equal(answer.code, 0)
  assert.ok(typeof answer.data === 'string' && answer.data.trim())
  await page.locator('.follow-up-entry').waitFor()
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
  await page.setViewportSize({ width: 390, height: 844 })
  await page.screenshot({ path: resolve(output, 'report-mobile.png'), fullPage: true })
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true)
  check('the narrow viewport has no document-level horizontal overflow')
  await page.keyboard.press('Escape')
  assert.equal(await page.locator('video').count(), 0)
  await page.reload()
  await page.locator('.project-card .ai-core').first().waitFor()
  await page.locator('.project-card .ai-core').first().click()
  await page.getByRole('button', { name: '导出 Markdown', exact: true }).waitFor()
  assert.equal(submitted().length, 0)
  check('closing releases the player; reload and reopen make zero new submissions')
  assert.equal(evidence.requests.some(request => ['http://127.0.0.1:8080', 'http://127.0.0.1:9000'].includes(request.origin)), false)
  assert.deepEqual(evidence.errors, [])
  evidence.passed = true
} finally {
  await save()
  await browser.close()
}
