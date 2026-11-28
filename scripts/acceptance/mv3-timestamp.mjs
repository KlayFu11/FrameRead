import assert from 'node:assert/strict'
import { mkdir, readFile, writeFile } from 'node:fs/promises'
import { resolve } from 'node:path'
import { createHash } from 'node:crypto'
import { chromium } from 'playwright'

const [sessionFile, journeyFile, outputPath] = process.argv.slice(2)
assert.ok(sessionFile && journeyFile && outputPath, 'Usage: node mv3-timestamp.mjs PRIVATE_SESSION PASSED_JOURNEY NEW_OUTPUT [--prepare]')
const endpoint = new URL(process.env.PLAYWRIGHT_CDP_URL)
assert.equal(endpoint.hostname, '127.0.0.1')
assert.ok(['ws:', 'http:'].includes(endpoint.protocol) && !endpoint.username && !endpoint.password && !endpoint.search && !endpoint.hash)
assert.ok(process.env.S12_EXTENSION_PACKAGE)
const packagePath = resolve(process.env.S12_EXTENSION_PACKAGE)
const manifest = JSON.parse(await readFile(resolve(packagePath, 'manifest.json'), 'utf8'))
assert.deepEqual(manifest.host_permissions, ['http://127.0.0.1:19190/*'])
assert.equal((await readFile(resolve(packagePath, 'lib/config.js'), 'utf8')).trim(), "export const API_BASE = 'http://127.0.0.1:19190'")
const session = JSON.parse(await readFile(sessionFile, 'utf8'))
const journey = JSON.parse(await readFile(journeyFile, 'utf8'))
assert.equal(journey.passed, true)
assert.equal(journey.sample.type, 'YOUTUBE')
assert.match(journey.extensionOrigin, /^chrome-extension:\/\/[a-p]{32}$/)
assert.match(String(journey.mediaId), /^[1-9][0-9]*$/)
const originalUrl = new URL(journey.sample.url)
assert.equal(originalUrl.origin, 'https://www.youtube.com')
assert.equal(originalUrl.pathname, '/watch')
assert.equal(originalUrl.searchParams.get('v'), journey.sample.id)
assert.ok(!originalUrl.username && !originalUrl.password)
const output = resolve(outputPath)
await mkdir(output, { mode: 0o700 })
const evidence = { passed: false, boundary: 'native Edge extension sidebar; CDP trusted pointer/keyboard input; real YouTube pages', checks: [], submissions: 0 }
evidence.helperSha256 = createHash('sha256').update(await readFile(new URL(import.meta.url))).digest('hex')
let browser, socket, inspectFailure, phase = 'connect'
const sleep = milliseconds => new Promise(resolve => setTimeout(resolve, milliseconds))
try {
  browser = await chromium.connectOverCDP(endpoint.href)
  const control = await browser.newBrowserCDPSession()
  const loaded = await control.send('Extensions.loadUnpacked', { path: packagePath })
  assert.equal(`chrome-extension://${loaded.id}`, journey.extensionOrigin)
  const context = browser.contexts()[0]
  const video = await context.newPage()
  phase = 'youtube-open'
  await video.goto(journey.sample.url, { waitUntil: 'domcontentloaded', timeout: 120000 })
  await video.bringToFront()
  const tabs = await control.send('Target.getTargets', { filter: [{ type: 'tab', exclude: false }] })
  const matchingTabs = tabs.targetInfos.filter(target => target.url === video.url())
  assert.equal(matchingTabs.length, 1, 'Use a dedicated profile with one matching video tab')
  const tab = matchingTabs[0]
  phase = 'native-action'
  await control.send('Extensions.triggerAction', { id: loaded.id, targetId: tab.targetId })
  phase = 'native-panel'
  let target
  for (let attempt = 0; attempt < 60 && !target; attempt++) {
    const targets = await (await fetch(`http://127.0.0.1:${endpoint.port}/json/list`)).json()
    target = targets.find(target => target.url === `${journey.extensionOrigin}/sidepanel.html`)
    if (!target) await sleep(500)
  }
  assert.ok(target?.webSocketDebuggerUrl)
  const pending = new Map()
  let nextId = 0
  socket = new WebSocket(target.webSocketDebuggerUrl)
  await new Promise((resolve, reject) => { socket.addEventListener('open', resolve, { once: true }); socket.addEventListener('error', reject, { once: true }) })
  socket.addEventListener('message', event => {
    const message = JSON.parse(event.data)
    if (message.id) {
      const request = pending.get(message.id)
      if (request) { clearTimeout(request.timer); pending.delete(message.id); message.error ? request.reject(new Error(message.error.message)) : request.resolve(message.result) }
    } else if (message.method === 'Network.requestWillBeSent') {
      const request = message.params.request
      if (request.method === 'POST' && ['/analysis/ai', '/media/upload-url', '/analysis/route', '/analysis/agent-revise'].includes(new URL(request.url).pathname)) evidence.submissions++
    }
  })
  const send = (method, params = {}) => new Promise((resolve, reject) => {
    const id = ++nextId
    const timer = setTimeout(() => { pending.delete(id); reject(new Error(`CDP timeout: ${method}`)) }, 30000)
    pending.set(id, { resolve, reject, timer })
    socket.send(JSON.stringify({ id, method, params }))
  })
  const evaluate = async expression => {
    const result = await send('Runtime.evaluate', { expression, returnByValue: true, awaitPromise: true })
    if (result.exceptionDetails) throw new Error('Native sidebar evaluation failed')
    return result.result.value
  }
  inspectFailure = async () => {
    const views = await evaluate(`({loginHidden:document.querySelector('#login-view')?.hidden,readyHidden:document.querySelector('#ready-view')?.hidden,notice:document.querySelector('#notice')?.textContent,bodyWidth:document.body.clientWidth})`)
    evidence.failureUi = views
    const screenshot = await send('Page.captureScreenshot', { format: 'png' })
    await writeFile(resolve(output, 'failure-native-panel.png'), Buffer.from(screenshot.data, 'base64'))
  }
  const wait = async (expression, timeout = 30000) => {
    const deadline = Date.now() + timeout
    while (Date.now() < deadline) { if (await evaluate(expression)) return; await sleep(500) }
    throw new Error(`Native sidebar condition timed out in ${phase}`)
  }
  const click = async selector => {
    const point = await evaluate(`(() => { const element = document.querySelector(${JSON.stringify(selector)}); if (!element) return null; element.scrollIntoView({block:'center'}); const box=element.getBoundingClientRect(); return {x:box.x+box.width/2,y:box.y+box.height/2}; })()`)
    assert.ok(point)
    await send('Input.dispatchMouseEvent', { type: 'mousePressed', ...point, button: 'left', clickCount: 1 })
    await send('Input.dispatchMouseEvent', { type: 'mouseReleased', ...point, button: 'left', clickCount: 1 })
  }
  const fill = async (selector, text) => {
    await click(selector)
    await send('Input.dispatchKeyEvent', { type: 'keyDown', key: 'a', code: 'KeyA', modifiers: 2, windowsVirtualKeyCode: 65 })
    await send('Input.dispatchKeyEvent', { type: 'keyUp', key: 'a', code: 'KeyA', modifiers: 2, windowsVirtualKeyCode: 65 })
    await send('Input.insertText', { text })
  }
  await send('Network.enable')
  phase = 'login'
  await wait('(document.querySelector("#login-view") && !document.querySelector("#login-view").hidden) || (document.querySelector("#ready-view") && !document.querySelector("#ready-view").hidden)')
  if (await evaluate('!document.querySelector("#login-view").hidden')) {
    await fill('#login-username', session.username)
    await fill('#login-password', session.password)
    await click('#login-submit')
  }
  await wait('!document.querySelector("#ready-view").hidden')
  phase = 'journal'
  const clueSelector = await evaluate(`(() => {const clues=[...document.querySelectorAll('#import-clues > div')]; let index=clues.findIndex(element=>element.querySelector('p')?.textContent.endsWith('已保存 #${journey.mediaId}')); if(index<0 && clues.length===1 && [...clues[0].querySelectorAll('button')].some(button=>button.textContent==='恢复原分析'))index=0; return index<0?null:'#import-clues > div:nth-child('+(index+1)+') button:nth-of-type(2)';})()`)
  if (clueSelector) await click(clueSelector)
  else {
    assert.ok(process.argv.includes('--prepare'), 'Existing real journey journal or explicit --prepare required')
    phase = 'prepare-real-import'
    await fill('#video-url', journey.sample.url)
    await fill('#goal', '请用简体中文总结视频的核心内容，并基于可核验视频证据给出时间定位。')
    await click('#submit-btn')
  }
  phase = 'report'
  await wait('document.querySelector("#result.visible") && !document.querySelector("#result.visible").classList.contains("failed")', 660000)
  evidence.setupSubmissions = evidence.submissions
  evidence.journalMediaIds = await evaluate("[...document.querySelectorAll('#import-clues > div p')].map(element=>element.textContent.match(/已保存 #(\\d+)$/)?.[1]).filter(Boolean)")
  evidence.submissions = 0
  const timestamp = await evaluate(`(() => { const buttons=[...document.querySelectorAll('#result.visible button.timestamp')]; const index=buttons.findIndex(button=>Number(button.dataset.seconds)>=5); if(index<0)return null; buttons[index].setAttribute('data-s12-observed','true'); return {selector:'[data-s12-observed="true"]',seconds:Number(buttons[index].dataset.seconds)}; })()`)
  assert.ok(timestamp)
  // 仅观察事件可信标志，不修改业务状态或调用点击处理器。
  await evaluate(`window.__s12Trusted=[]; document.querySelector(${JSON.stringify(timestamp.selector)}).addEventListener('click',event=>window.__s12Trusted.push(event.isTrusted)); true`)
  phase = 'matching-page'
  await video.waitForFunction(() => { const player=document.querySelector('video'); return player && player.readyState>=1 && player.duration>0 }, undefined, { timeout: 120000 })
  await video.bringToFront()
  phase = 'matching-click'
  await wait(`chrome.tabs.query({active:true,currentWindow:true}).then(tabs=>tabs.length===1 && tabs[0].url===${JSON.stringify(journey.sample.url)})`)
  evidence.activeTabBeforeClick = await evaluate('chrome.tabs.query({active:true,currentWindow:true}).then(tabs=>tabs.map(tab=>({url:tab.url,windowId:tab.windowId})))')
  await click(timestamp.selector)
  await video.waitForURL(url => url.searchParams.get('v') === journey.sample.id && url.searchParams.get('t') === `${timestamp.seconds}s`)
  await video.waitForFunction(expected => { const player=document.querySelector('video'); return player && player.readyState>=1 && Math.abs(player.currentTime-expected)<2 }, timestamp.seconds)
  evidence.requestedSeconds = timestamp.seconds
  evidence.originalAfterUrl = video.url()
  evidence.originalPlayer = await video.locator('video').evaluate(player => ({ currentTime: player.currentTime, duration: player.duration, readyState: player.readyState }))
  assert.equal(await evaluate('document.querySelector("#notice").textContent.includes("当前标签页不是本次分析的视频")'), false)
  evidence.checks.push('native sidebar trusted input navigates matching real video and actual player')
  const wrong = await context.newPage()
  phase = 'different-page'
  await wrong.goto('https://www.youtube.com/watch?v=dQw4w9WgXcQ', { waitUntil: 'domcontentloaded', timeout: 120000 })
  await wrong.locator('video').waitFor({ timeout: 120000 })
  await wrong.bringToFront()
  phase = 'different-click'
  await wait('chrome.tabs.query({active:true,currentWindow:true}).then(tabs=>tabs.length===1 && tabs[0].url.includes("v=dQw4w9WgXcQ"))')
  await click(timestamp.selector)
  await wait('document.querySelector("#notice").textContent.includes("当前标签页不是本次分析的视频")')
  assert.equal(new URL(wrong.url()).searchParams.get('v'), 'dQw4w9WgXcQ')
  assert.equal(new URL(wrong.url()).searchParams.has('t'), false)
  evidence.timestampClicksTrusted = await evaluate('window.__s12Trusted')
  assert.deepEqual(evidence.timestampClicksTrusted, [true, true])
  assert.equal(evidence.submissions, 0)
  evidence.wrongTabNotice = await evaluate('document.querySelector("#notice").textContent')
  evidence.checks.push('native sidebar trusted input rejects different real video without navigation or submission')
  phase = 'capture'
  const screenshot = await send('Page.captureScreenshot', { format: 'png' })
  await writeFile(resolve(output, 'timestamp-report.png'), Buffer.from(screenshot.data, 'base64'))
  await video.screenshot({ path: resolve(output, 'youtube-timestamp.png') })
  await wrong.screenshot({ path: resolve(output, 'youtube-wrong-page.png') })
  evidence.passed = true
} catch (failure) {
  evidence.failurePhase = phase
  evidence.failureClass = failure.name
  await inspectFailure?.().catch(() => {})
  if (!['login'].includes(phase)) evidence.failureSummary = String(failure.message).split('\n')[0]
} finally {
  socket?.close()
  try { await writeFile(resolve(output, 'timestamp-evidence.json'), JSON.stringify(evidence, null, 2), { mode: 0o600 }) }
  finally { await browser?.close() }
}
console.log(JSON.stringify(evidence))
if (!evidence.passed) process.exitCode = 1
