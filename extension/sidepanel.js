import { API_BASE } from './lib/config.js'
import { normalizeHttpUrl, isSourceVideo, parseVideoUrl, withTimestamp } from './lib/urlParser.js'
import { consumeTaskStream } from './lib/sseParser.js'
import { renderResult } from './lib/markdownView.js'
import { ANALYSIS_STAGES, analysisStageLabelOf, analysisStageOf } from './lib/stageProgress.js'
import { createImportJournal, needsImportReconciliation, sourceErrorText, sourceSummaryText } from './lib/sourceImport.js'
import { clientErrorAction, restoredReportNotice } from './lib/clientErrors.js'

const TOKEN_KEY = 'authToken'
const USER_KEY = 'sourceImportUser'
const DEFAULT_GOAL = '理解视频核心内容，提炼关键结论，并给出带时间戳的证据和可执行建议'
const MAX_RECONNECT = 3
const STAGES = ANALYSIS_STAGES
const DISPATCH_PENDING = 'DISPATCH_PENDING'

const $ = id => document.getElementById(id)
const els = {
  topStatus: $('top-status'),
  notice: $('notice'),
  loginView: $('login-view'),
  loginForm: $('login-form'),
  loginUsername: $('login-username'),
  loginPassword: $('login-password'),
  loginSubmit: $('login-submit'),
  readyView: $('ready-view'),
  videoUrl: $('video-url'),
  grabBtn: $('grab-btn'),
  goal: $('goal'),
  mode: $('mode'),
  submitBtn: $('submit-btn'),
  logoutBtn: $('logout-btn'),
  importReview: $('import-review'),
  clueWarning: $('clue-warning'),
  importClues: $('import-clues'),
  candidateReview: $('candidate-review'),
  importCandidate: $('import-candidate'),
  scopeMore: $('scope-more'),
  startSaved: $('start-saved'),
  inspectSource: $('inspect-source'),
  candidateSource: $('candidate-source'),
  confirmImport: $('confirm-import'),
  refreshImport: $('refresh-import'),
  runningView: $('running-view'),
  stageList: $('stage-list'),
  statusMessage: $('status-message'),
  result: $('result'),
  backBtn: $('back-btn')
}

let onAuthExpired = () => {}
let streamController = null
let noticeTimer = null
let lastProgressStage = null
let operationVersion = 0
let targetSource = null
let importJournal = null
let reviewingImport = null
let candidateVerified = false
let candidates = []
let scopePage = 0
let expectedToken
let reviewVersion = 0
const clueStorage = {
  get: async key => (await chrome.storage.local.get(key))[key],
  set: async (key, value) => chrome.storage.local.set({ [key]: value }),
  remove: async key => chrome.storage.local.remove(key)
}

async function getToken() {
  const data = await chrome.storage.local.get(TOKEN_KEY)
  return data[TOKEN_KEY] || null
}

async function setToken(token, userInfo) {
  expectedToken = token
  await chrome.storage.local.set({ [TOKEN_KEY]: token, [USER_KEY]: userInfo?.id ? { id: userInfo.id } : null })
}

async function clearToken(version) {
  reviewVersion += 1
  await importJournal?.clear()
  if (version !== operationVersion) return
  expectedToken = null
  resetAccountView()
  await chrome.storage.local.remove([TOKEN_KEY, USER_KEY])
}

function resetAccountView() {
  importJournal = null
  reviewingImport = null
  candidateVerified = false
  candidates = []
  targetSource = null
  resetRunningView()
  els.importReview.hidden = true
  els.candidateReview.hidden = true
  els.importCandidate.replaceChildren()
  els.candidateSource.textContent = ''
  els.importClues.replaceChildren()
  els.clueWarning.textContent = ''
}

function isEnvelope(payload) {
  return payload !== null
    && typeof payload === 'object'
    && !Array.isArray(payload)
    && typeof payload.code === 'number'
    && 'message' in payload
}

function dataAsText(data) {
  if (data === null || data === undefined) return ''
  return typeof data === 'string' ? data : JSON.stringify(data)
}

function unwrap(response, envelope) {
  const payload = envelope.data ?? null
  return {
    code: envelope.code,
    reason: payload?.reason ?? envelope.reason,
    ok: response.ok,
    status: response.status,
    headers: response.headers,
    json: async () => payload,
    text: async () => (response.ok ? dataAsText(payload) : (envelope.message || ''))
  }
}

async function apiRequest(path, options = {}) {
  const requestVersion = operationVersion
  const headers = new Headers(options.headers || {})
  const token = path === '/user/logout' ? expectedToken : await getToken()
  if (token) headers.set('Authorization', `Bearer ${token}`)

  let response
  try {
    response = await fetch(`${API_BASE}${path}`, { ...options, headers })
  } catch (error) {
    if (error?.name === 'AbortError') throw error
    throw new Error(`无法连接后端服务（${API_BASE}），请先启动 server`, { cause: error })
  }
  if (response.status === 401 && token && !path.startsWith('/user/') && token === await getToken()
    && requestVersion === operationVersion && !els.logoutBtn.disabled) {
    await clearToken(requestVersion)
    if (requestVersion === operationVersion && !els.logoutBtn.disabled) onAuthExpired()
  }

  const contentType = response.headers.get('content-type') || ''
  if (!contentType.includes('application/json')) return response

  let envelope
  try {
    envelope = await response.clone().json()
  } catch {
    return response
  }
  if (!isEnvelope(envelope)) return response
  return unwrap(response, envelope)
}

async function requestJson(path, options) {
  const response = await apiRequest(path, options)
  if (!response.ok) {
    const error = new Error((await response.text()) || `请求失败（HTTP ${response.status}）`)
    error.status = response.status
    error.code = response.code
    error.reason = response.reason
    const detail = await response.json().catch(() => null)
    if (detail && typeof detail === 'object') { error.reason = detail.reason ?? error.reason; error.stage = detail.stage }
    throw error
  }
  return response.json()
}

// 4xx 中除请求超时与限流外都不会自行恢复，继续重连只是空转（同 client 端策略）。
function isTerminalStatus(status) {
  return status >= 400 && status < 500 && status !== 408 && status !== 429
}

function showNotice(text, isError = false) {
  clearTimeout(noticeTimer)
  els.notice.textContent = text
  els.notice.classList.toggle('error', isError)
  els.notice.hidden = false
  if (!isError) {
    noticeTimer = setTimeout(() => {
      els.notice.hidden = true
    }, 4000)
  }
}

function showView(name) {
  els.loginView.hidden = name !== 'login'
  els.readyView.hidden = name !== 'ready'
  els.runningView.hidden = name !== 'running'
}

function setBusy(busy) {
  els.logoutBtn.disabled = busy
  setFormBusy(busy)
}

// 分析运行页不显示登出按钮，仍需响应会话失效并更新导入线索。
function setFormBusy(busy) {
  els.submitBtn.disabled = busy
  els.grabBtn.disabled = busy
  els.loginSubmit.disabled = busy
}

function renderStageList() {
  els.stageList.replaceChildren(...STAGES.map(([key, label]) => {
    const li = document.createElement('li')
    li.dataset.stage = key
    li.textContent = label
    return li
  }))
}

function markStages(currentStage, failed = false) {
  const currentIndex = STAGES.findIndex(([key]) => key === currentStage)
  for (const li of els.stageList.children) {
    const index = STAGES.findIndex(([key]) => key === li.dataset.stage)
    li.classList.toggle('done', !failed && currentIndex >= 0 && index < currentIndex)
    li.classList.toggle('active', !failed && index === currentIndex)
    li.classList.toggle('failed', failed && index === currentIndex)
  }
}

function resetRunningView() {
  els.statusMessage.textContent = ''
  els.result.replaceChildren()
  els.result.className = 'result'
  els.backBtn.hidden = true
  lastProgressStage = null
  markStages(null)
  setTopStatus('')
}

function stopStream() {
  streamController?.abort()
  streamController = null
}

function invalidateMedia() {
  operationVersion += 1
  stopStream()
  targetSource = null
  resetRunningView()
  setBusy(false)
  showView('ready')
  showNotice('媒体已删除或不可用，请重新导入视频', true)
}

async function readMediaSource(mediaId) {
  return requestJson(`/media/source?id=${encodeURIComponent(mediaId)}`)
}

async function loadReportSource(mediaId, version) {
  targetSource = null
  try {
    const source = await readMediaSource(mediaId)
    if (version === operationVersion) targetSource = source
    return source
  } catch (error) {
    if (version !== operationVersion) return
    if ([401, 403, 404].includes(error.status)) throw error
    showNotice('来源暂不可核验，报告仍可阅读，时码定位不可用', true)
  }
}

function setTopStatus(text) {
  els.topStatus.textContent = text
}

function finishRunning({ failed, text, notice = '' }) {
  els.result.replaceChildren()
  if (failed) {
    // 失败信息是后端给的纯文本，直接作为文本节点放入，不做 Markdown 解析。
    els.result.textContent = text
  } else {
    const sourceKnown = (targetSource?.sourceType === 'BILIBILI' && targetSource.videoId
      && Number.isSafeInteger(targetSource.part) && targetSource.part > 0)
      || (targetSource?.sourceType === 'YOUTUBE' && targetSource.videoId)
    els.result.append(renderResult(text, { onSeek: sourceKnown ? seekTo : undefined }))
  }
  els.result.className = `result visible${failed ? ' failed' : ''}`
  els.statusMessage.textContent = notice
  els.backBtn.hidden = false
  setBusy(false)
  setTopStatus(failed ? '分析失败' : notice ? '已恢复报告' : '分析完成')
}

/**
 * 点击结果里的时间戳胶囊时，把当前标签页跳到视频对应位置。
 * 跳转前先确认当前页确实是本次分析的那个视频 —— 分析期间用户可能已经切到别的页面，
 * 在无关页面上做 t 参数跳转既无意义也可能覆盖用户正在看的内容。
 */
async function seekTo(seconds) {
  const version = operationVersion
  const source = targetSource
  try {
    const [tab] = await chrome.tabs.query({ active: true, currentWindow: true })
    if (version !== operationVersion || source !== targetSource) return
    if (!tab?.url || !isSourceVideo(source, tab.url)) {
      showNotice('当前标签页不是本次分析的视频，无法跳转', true)
      return
    }
    const target = withTimestamp(tab.url, seconds)
    if (!target) {
      showNotice('无法为该地址生成跳转链接', true)
      return
    }
    await chrome.tabs.update(tab.id, { url: target })
  } catch {
    showNotice('无法访问当前标签页，请重新打开视频页面后重试', true)
  }
}

function handleTaskEvent(event) {
  if (event.type === 'media_deleted' || event.stage === 'MEDIA_DELETED') {
    invalidateMedia()
    return
  }
  const { state, stage, message, result } = event
  const progressStage = analysisStageOf(stage)
  if (progressStage) {
    lastProgressStage = progressStage
    markStages(progressStage)
  }
  if (state === 'COMPLETED') {
    for (const li of els.stageList.children) {
      li.classList.remove('active', 'failed')
      li.classList.add('done')
    }
    stopStream()
    finishRunning({
      failed: false,
      notice: restoredReportNotice(event.reason),
      text: typeof result === 'string' ? result : JSON.stringify(result, null, 2)
    })
  } else if (state === 'FAILED' || state === 'NOT_STARTED') {
    if (lastProgressStage) markStages(lastProgressStage, true)
    stopStream()
    finishRunning({ failed: true, text: message || (state === 'NOT_STARTED'
      ? '未发现已受理分析，可以返回后重新提交'
      : '分析失败，请稍后重试') })
  } else if (stage === DISPATCH_PENDING) {
    const expires = Date.parse(event.dispatchDeadline)
    const deadline = Number.isFinite(expires) ? new Date(expires).toLocaleTimeString() : ''
    els.statusMessage.textContent = [message || '派发结果待确认，正在核对同一任务',
      deadline ? `${deadline} 到期回查` : ''].filter(Boolean).join(' · ')
    setTopStatus('派发待确认')
  } else {
    const recheck = state === 'QUEUED'
      ? (event.dispatchDeadline || event.recoveryDeadline)
      : event.recoveryDeadline
    const expires = Date.parse(recheck)
    const deadline = Number.isFinite(expires) ? new Date(expires).toLocaleTimeString() : ''
    const progress = message || (state === 'QUEUED' ? '任务已受理，排队中…' : '分析进行中…')
    els.statusMessage.textContent = deadline ? `${progress} · ${deadline} 到期回查` : progress
    const stageLabel = analysisStageLabelOf(stage)
    setTopStatus(stageLabel || '处理中…')
  }
}

function sleep(delay, signal) {
  if (signal.aborted) return Promise.resolve()
  return new Promise(resolve => {
    const timer = setTimeout(finish, delay)
    signal.addEventListener('abort', finish, { once: true })

    function finish() {
      clearTimeout(timer)
      signal.removeEventListener('abort', finish)
      resolve()
    }
  })
}

function startStream(mediaId, goal, mode, initialStatus = null, onStatus = () => {}) {
  stopStream()
  const controller = new AbortController()
  streamController = controller
  const isActive = () => streamController === controller && !controller.signal.aborted
  let attempt = 0
  let latestVersion = 0
  let pendingTimer
  let pendingDeadline
  let checkedDeadline
  let reconnectExhausted = false
  let lastStatus
  const params = new URLSearchParams({ id: String(mediaId), goal, mode })
  const cancelPendingCheck = () => {
    clearTimeout(pendingTimer)
    pendingDeadline = undefined
  }
  controller.signal.addEventListener('abort', cancelPendingCheck, { once: true })

  const applyStatus = event => {
    if (!isActive() || (Number.isFinite(event.version) && event.version < latestVersion)) return false
    latestVersion = event.version ?? latestVersion
    lastStatus = event
    const recheck = event.state === 'QUEUED'
      ? (event.dispatchDeadline || event.recoveryDeadline)
      : event.recoveryDeadline
    const expires = Date.parse(recheck)
    if (expires !== pendingDeadline) {
      cancelPendingCheck()
      if (Number.isFinite(expires) && expires !== checkedDeadline) {
        pendingDeadline = expires
        pendingTimer = setTimeout(async () => {
          checkedDeadline = expires
          try {
            const status = await requestJson(`/analysis/analysis-status?${params}`, { signal: controller.signal })
            if (!isActive() || pendingDeadline !== expires) return
            const stillPending = status.state === 'QUEUED' && status.stage === DISPATCH_PENDING
            if (reconnectExhausted && ['QUEUED', 'PROCESSING'].includes(status.state)
              && !stillPending) {
              startStream(mediaId, goal, mode, status, onStatus)
            } else {
              applyStatus(status)
            }
          } catch (error) {
            if (!isActive() || pendingDeadline !== expires) return
            if (error.status === 404) invalidateMedia()
            else if (reconnectExhausted) {
              stopStream()
              finishRunning({ failed: true, text: '暂时无法核对派发结果，请返回后核对同一任务' })
            } else {
              els.statusMessage.textContent = '暂时无法核对派发结果，正在等待状态同步'
            }
          }
        }, Math.max(0, expires - Date.now()))
      }
    }
    onStatus(event)
    handleTaskEvent(event)
  }

  const run = async () => {
    while (isActive() && attempt < MAX_RECONNECT) {
      try {
        const response = await apiRequest(`/analysis/analysis-events?${params}`, {
          headers: { Accept: 'text/event-stream' },
          signal: controller.signal
        })
        if (!isActive()) {
          await response.body?.cancel().catch(() => {})
          return
        }
        if (!response.ok) {
          const error = new Error(
            (await response.text()) || `事件流连接失败（HTTP ${response.status}）`)
          if (!isActive()) return
          if (isTerminalStatus(response.status)) {
            if (response.status === 404) {
              invalidateMedia()
              return
            }
            stopStream()
            finishRunning({ failed: true, text: error.message })
            return
          }
          throw error
        }
        if (!response.body) throw new Error('服务端未返回事件流')
        const terminal = await consumeTaskStream(response.body, event => {
          if (!isActive()) return
          attempt = 0
          return applyStatus(event)
        }, controller.signal)
        if (terminal) return
      } catch (error) {
        if (!isActive() || error?.name === 'AbortError') return
      }
      const delay = Math.min(15000, 1000 * 2 ** attempt++)
      const reconnect = `连接中断，${Math.round(delay / 1000)} 秒后重连（第 ${attempt} 次）`
      const deadline = Number.isFinite(pendingDeadline) ? new Date(pendingDeadline).toLocaleTimeString() : ''
      els.statusMessage.textContent = deadline ? `${reconnect} · ${deadline} 到期回查` : reconnect
      await sleep(delay, controller.signal)
    }
    if (isActive()) {
      if (Number.isFinite(pendingDeadline)) {
        reconnectExhausted = true
        els.statusMessage.textContent = '连接中断，派发确认期限届满后会回查同一任务'
      } else {
        stopStream()
        finishRunning({ failed: true, text: '事件流多次重连失败，请稍后核对分析状态' })
      }
    }
  }

  if (initialStatus) applyStatus(initialStatus)
  if (initialStatus?.stage === DISPATCH_PENDING && !Number.isFinite(Date.parse(initialStatus.dispatchDeadline))) {
    requestJson(`/analysis/analysis-status?${params}`, { signal: controller.signal }).then(status => {
      if (lastStatus === initialStatus) applyStatus(status)
    }).catch(error => {
      if (error.status === 404 && isActive()) invalidateMedia()
    })
  }
  run().catch(error => {
    if (isActive()) {
      stopStream()
      finishRunning({ failed: true, text: error.message || '任务连接异常，请稍后核对分析状态' })
    }
  })
}

async function prefillFromActiveTab() {
  const [tab] = await chrome.tabs.query({ active: true, currentWindow: true })
  if (!tab?.url) return null
  const parsed = parseVideoUrl(tab.url)
  return parsed.ok ? parsed.url : null
}

async function enterReadyView({ silentPrefill = false } = {}) {
  const version = operationVersion
  const previousUrl = els.videoUrl.value
  showView('ready')
  if (!els.goal.value) els.goal.value = DEFAULT_GOAL
  try {
    const url = await prefillFromActiveTab()
    if (version !== operationVersion || els.readyView.hidden || els.videoUrl.value !== previousUrl) return
    if (url) {
      els.videoUrl.value = url
      if (!silentPrefill) showNotice('已抓取当前页视频链接')
    } else if (!silentPrefill) {
      showNotice('未能识别当前页面的视频链接，请手动粘贴', true)
    }
  } catch {
    if (version === operationVersion && !silentPrefill) {
      showNotice('无法读取当前标签页，请手动粘贴视频链接', true)
    }
  }
}

async function loadImportClues(version) {
  const user = (await chrome.storage.local.get(USER_KEY))[USER_KEY]
  if (version !== operationVersion) return
  importJournal = createImportJournal(clueStorage, API_BASE, user?.id)
}

async function renderImportClues(journal = importJournal, version = operationVersion) {
  if (!journal || journal !== importJournal || els.logoutBtn.disabled || version !== operationVersion) return
  const result = await journal.list()
  if (journal !== importJournal || els.logoutBtn.disabled || version !== operationVersion) return
  els.importReview.hidden = result.records.length === 0 && !result.discarded
  els.clueWarning.textContent = result.discarded ? '本地线索已过期、被淘汰或无法保存；不代表服务端导入失败。' :
    result.sessionOnly ? '当前线索仅保留在本次会话。' : ''
  els.importClues.replaceChildren()
  for (const clue of result.records) {
    const row = document.createElement('div')
    const label = document.createElement('p')
    label.textContent = `${clue.hint} · ${clue.mediaId ? `已保存 #${clue.mediaId}` : '结果待核对'}`
    const inspect = document.createElement('button')
    inspect.textContent = clue.mediaId ? '选择分析记录' : '核对已有视频'
    inspect.className = 'ghost'
    inspect.addEventListener('click', () => reviewImport(clue))
    const resume = clue.mediaId && clue.goal && clue.resolvedMode ? document.createElement('button') : null
    if (resume) {
      resume.textContent = '恢复原分析'
      resume.className = 'ghost'
      resume.addEventListener('click', () => resumeSavedAnalysis(clue))
    }
    const dismiss = document.createElement('button')
    dismiss.textContent = '移除此线索'
    dismiss.className = 'ghost'
    dismiss.addEventListener('click', async () => {
      if (els.logoutBtn.disabled || journal !== importJournal) return
      const dismissVersion = operationVersion
      await journal.remove(clue.id)
      if (els.logoutBtn.disabled || dismissVersion !== operationVersion || journal !== importJournal) return
      if (reviewingImport?.id === clue.id) {
        reviewVersion += 1
        reviewingImport = null
        candidateVerified = false
        els.confirmImport.disabled = true
        els.candidateReview.hidden = true
      }
      await renderImportClues(journal)
    })
    row.append(...[label, inspect, resume, dismiss].filter(Boolean))
    els.importClues.append(row)
  }
}

async function reviewImport(clue) {
  if (els.logoutBtn.disabled) return
  const version = operationVersion
  const review = ++reviewVersion
  reviewingImport = clue
  candidates = []
  scopePage = 0
  els.scopeMore.hidden = true
  els.scopeMore.disabled = false
  els.startSaved.hidden = true
  els.importCandidate.replaceChildren()
  candidateVerified = false
  els.confirmImport.disabled = true
  els.candidateSource.textContent = ''
  els.candidateReview.hidden = false
  try {
    // 结果已落到媒体但没有完整作用域时，只读取该媒体的分析目录。
    // 未确认的导入线索仍走媒体列表，避免把猜测的 mediaId 当成事实。
    if (clue.mediaId) {
      await loadScopeCandidates(clue)
      return
    }
    const rows = await requestJson('/media/list')
    if (version !== operationVersion || review !== reviewVersion) return
    candidates = Array.isArray(rows) ? rows : []
    els.importCandidate.replaceChildren()
    const empty = document.createElement('option')
    empty.value = ''
    empty.textContent = candidates.length ? '请选择具体候选，不会自动匹配' : '尚无可核对视频'
    els.importCandidate.append(empty)
    els.importCandidate.value = ''
    for (const media of candidates) {
      const option = document.createElement('option')
      option.value = String(media.id)
      option.textContent = `${media.filename} (#${media.id})`
      els.importCandidate.append(option)
    }
  } catch (error) { if (version === operationVersion) showNotice(error.message || '核对失败', true) }
}

async function loadScopeCandidates(clue) {
  if (els.logoutBtn.disabled) return
  if (els.scopeMore.disabled) return
  const version = operationVersion
  const review = reviewVersion
  const nextPage = scopePage + 1
  els.scopeMore.disabled = true
  try {
    const params = new URLSearchParams({ id: String(clue.mediaId), page: String(nextPage), pageSize: '20' })
    const directory = await requestJson(`/analysis/analysis-scopes?${params}`)
    if (version !== operationVersion || review !== reviewVersion) return
    const rows = (Array.isArray(directory?.items) ? directory.items : [])
      .filter(row => row?.goal && ['GENERAL', 'LEARNING', 'REVIEW', 'CREATION'].includes(row.mode))
    if (nextPage === 1) {
      els.importCandidate.replaceChildren()
      const empty = document.createElement('option')
      empty.value = ''
      empty.textContent = rows.length ? '请选择分析记录，不会自动提交' : '尚无可核对分析记录'
      els.importCandidate.append(empty)
      els.importCandidate.value = ''
    }
    for (const row of rows) {
      if (candidates.some(value => value.goal === row.goal && value.mode === row.mode)) continue
      candidates.push({ ...row, id: clue.mediaId, scope: true, resolvedMode: row.mode, analysisSubmitted: true })
      const option = document.createElement('option')
      option.value = `${row.mode}:${row.goal}`
      option.textContent = `${row.mode} · ${row.goal}${row.state ? ` · ${row.state}` : ''}`
      els.importCandidate.append(option)
    }
    scopePage = nextPage
    els.scopeMore.hidden = !directory?.hasMore
    els.startSaved.hidden = false
  } catch (error) {
    if (version === operationVersion && review === reviewVersion) showNotice(error.message || '分析目录读取失败', true)
  } finally {
    if (version === operationVersion && review === reviewVersion) els.scopeMore.disabled = false
  }
}

async function submitSavedAnalysis() {
  if (els.logoutBtn.disabled) return
  const clue = reviewingImport
  const journal = importJournal
  const goal = els.goal.value.trim()
  const requestedMode = els.mode.value || 'AUTO'
  if (!clue?.mediaId || !journal || els.startSaved.hidden || els.startSaved.disabled) return
  if (!goal || goal.length > 500) { showNotice('请填写有效分析目标后再提交', true); return }
  const version = ++operationVersion
  els.startSaved.disabled = true
  setFormBusy(true)
  stopStream()
  resetRunningView()
  showView('running')
  try {
    await loadReportSource(clue.mediaId, version)
    if (version !== operationVersion) return
    await continueSavedAnalysis(clue.mediaId, goal, requestedMode, version, journal,
      { ...clue, resolvedMode: null, analysisSubmitted: false })
  } catch (error) {
    if (version !== operationVersion) return
    setBusy(false)
    showView('ready')
    showNotice(`视频已保存，分析未完成：${error.message || '请稍后回查'}`, true)
  } finally { els.startSaved.disabled = false }
}

async function inspectCandidate() {
  if (els.logoutBtn.disabled) return
  const selected = els.importCandidate.value
  const scope = candidates.find(value => value.scope && `${value.mode}:${value.goal}` === selected)
  const id = scope ? String(scope.id) : selected
  if (!id || !reviewingImport) return
  const version = operationVersion
  const review = reviewVersion
  candidateVerified = false
  els.confirmImport.disabled = true
  try {
    const source = scope ? await loadReportSource(id, version) : await readMediaSource(id)
    if (version !== operationVersion || review !== reviewVersion
      || selected !== els.importCandidate.value) return
    els.candidateSource.textContent = source ? sourceSummaryText(source) : '来源暂不可核验，仍可读取此分析记录；时码定位不可用'
    candidateVerified = true
    const submitted = (scope?.analysisSubmitted || reviewingImport.analysisSubmitted)
      && String(reviewingImport.mediaId || id) === id
    els.confirmImport.textContent = submitted ? '确认并核对分析' : '确认并继续分析'
    els.confirmImport.disabled = false
  } catch (error) {
    if (version !== operationVersion || review !== reviewVersion) return
    els.importCandidate.value = ''
    els.candidateSource.textContent = ''
    showNotice(error.message || '候选已删除或无权访问，已停止本次核对', true)
  }
}

async function confirmImportCandidate() {
  if (els.logoutBtn.disabled) return
  if (!reviewingImport || !candidateVerified || els.confirmImport.disabled) return
  const selected = els.importCandidate.value
  const scope = candidates.find(value => value.scope && `${value.mode}:${value.goal}` === selected)
  const id = scope ? String(scope.id) : selected
  const clue = reviewingImport
  const journal = importJournal
  const review = reviewVersion
  const version = ++operationVersion
  els.confirmImport.disabled = true
  try {
    const media = scope || candidates.find(value => String(value.id) === id)
    if (!media) throw new Error('候选已不可用，请重新核对')
    const source = scope ? await loadReportSource(id, version) : await readMediaSource(id)
    if (version !== operationVersion || review !== reviewVersion || selected !== els.importCandidate.value) return
    targetSource = source
    const savedClue = await journal.patch(clue.id, {
      state: 'SAVED', mediaId: media.id,
      ...(scope ? { goal: scope.goal, mode: scope.mode, resolvedMode: scope.resolvedMode, analysisSubmitted: true } : {})
    })
    if (version !== operationVersion || review !== reviewVersion || selected !== els.importCandidate.value) return
    const goal = savedClue.goal || clue.goal || els.goal.value.trim()
    const mode = savedClue.mode || clue.mode || els.mode.value || 'GENERAL'
    if (!goal || goal.length > 500) throw new Error('请填写有效分析目标后再确认')
    setFormBusy(true)
    showView('running')
    resetRunningView()
    await continueSavedAnalysis(media.id, goal, mode, version, journal, savedClue)
  } catch (error) {
    if (version !== operationVersion || review !== reviewVersion) return
    candidateVerified = false
    els.candidateSource.textContent = ''
    showView('ready')
    setBusy(false)
    showNotice(`视频保存线索已保留：${error.message || '继续分析失败'}`, true)
  }
}

async function resumeSavedAnalysis(clue) {
  if (els.logoutBtn.disabled) return
  const version = ++operationVersion
  const review = ++reviewVersion
  const journal = importJournal
  if (!journal || !clue.mediaId || !clue.goal || !clue.resolvedMode) {
    await reviewImport(clue)
    return
  }
  setFormBusy(true)
  stopStream()
  showView('running')
  resetRunningView()
  setTopStatus('正在恢复…')
  els.statusMessage.textContent = '正在读取已保存视频来源…'
  try {
    await loadReportSource(clue.mediaId, version)
    if (version !== operationVersion || review !== reviewVersion) return
    await continueSavedAnalysis(clue.mediaId, clue.goal, clue.resolvedMode, version, journal,
      { ...clue, analysisSubmitted: true })
  } catch (error) {
    if (version !== operationVersion || review !== reviewVersion) return
    if (error.status === 404 || error.status === 403) {
      await journal.remove(clue.id).catch(() => {})
      await renderImportClues(journal)
      if (version !== operationVersion || review !== reviewVersion || journal !== importJournal) return
      invalidateMedia()
      return
    }
    setBusy(false)
    showView('ready')
    showNotice(`无法恢复已保存分析：${error.message || '请重新核对'}`, true)
  }
}

async function continueSavedAnalysis(mediaId, goal, requestedMode, version, journal, clue) {
  if (clue.analysisSubmitted && String(clue.mediaId) === String(mediaId) && clue.resolvedMode) {
    els.statusMessage.textContent = '正在核对已提交的分析…'
    const mode = clue.resolvedMode
    const params = new URLSearchParams({ id: String(mediaId), goal, mode })
    const status = await requestJson(`/analysis/analysis-status?${params}`)
    if (version !== operationVersion) return
    if (status.state === 'QUEUED' || status.state === 'PROCESSING') {
      startStream(mediaId, goal, mode, status)
    } else {
      handleTaskEvent(status)
    }
    return
  }
  els.statusMessage.textContent = '视频已保存，正在提交分析任务…'
  let mode = clue.resolvedMode || requestedMode
  if (mode === 'AUTO') {
    try {
      const decision = await requestJson('/analysis/route', {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ goal })
      })
      mode = decision?.mode || 'GENERAL'
    } catch (error) {
      if (version !== operationVersion || error.status === 401) return
      mode = 'GENERAL'
    }
  }
  if (version !== operationVersion) return
  // POST 可能已受理但未返回响应，重开需要先核对原作用域。
  await journal.patch(clue.id, { goal, mode: requestedMode, resolvedMode: mode, analysisSubmitted: true })
  if (version !== operationVersion) return
  const params = new URLSearchParams({ id: String(mediaId), goal, mode })
  const recheck = () => continueSavedAnalysis(mediaId, goal, mode, version, journal,
    { ...clue, mediaId, resolvedMode: mode, analysisSubmitted: true })
  let response
  try {
    response = await apiRequest(`/analysis/ai?${params}`, { method: 'POST' })
  } catch (error) {
    if (version !== operationVersion) return
    if (clientErrorAction(error, 'analysis') === 'RECHECK_ANALYSIS') return recheck()
    throw error
  }
  const message = await response.text()
  if (version !== operationVersion) return
  const action = clientErrorAction(response, 'analysis')
  const activeConflict = action === 'RESUME_ANALYSIS'
  const dispatchPending = action === 'RECHECK_ANALYSIS'
    && response.reason === 'ANALYSIS_DISPATCH_UNKNOWN'
  if (action === 'RECHECK_ANALYSIS' && !dispatchPending) return recheck()
  if (response.ok || activeConflict || dispatchPending) {
    const admission = dispatchPending ? await response.json() : null
    if (version !== operationVersion) return
    await renderImportClues(journal)
    if (version !== operationVersion) return
    els.statusMessage.textContent = '任务已提交，正在等待 Agent 流水线…'
    startStream(mediaId, goal, mode, dispatchPending ? {
      state: 'QUEUED', stage: DISPATCH_PENDING, message, dispatchDeadline: admission?.dispatchDeadline
    } : null)
  } else {
    if (response.status >= 400 && response.status < 500 && response.status !== 408) {
      await journal.patch(clue.id, { analysisSubmitted: false })
    }
    const error = new Error(message || '分析提交失败')
    error.status = response.status
    error.reason = response.reason
    throw error
  }
}

async function submitAnalysis() {
  if (els.submitBtn.disabled) return
  const url = normalizeHttpUrl(els.videoUrl.value)
  const goal = els.goal.value.trim()
  if (!url) {
    showNotice('请填写合法的 http/https 视频链接', true)
    return
  }
  if (!goal) {
    showNotice('请填写分析目标', true)
    return
  }
  if (goal.length > 500) {
    showNotice('分析目标不能超过 500 字', true)
    return
  }
  const version = ++operationVersion
  targetSource = null
  stopStream()
  els.videoUrl.value = url
  setFormBusy(true)
  showView('running')
  resetRunningView()
  setTopStatus('处理中…')
  els.statusMessage.textContent = '正在登记视频链接…'
  const journal = importJournal
  const clue = await journal.add(url, { goal, mode: els.mode.value || 'AUTO' })
  let saved = false
  try {
    if (version !== operationVersion) return
    const form = new FormData()
    form.append('url', url)
    const media = await requestJson('/media/upload-url', { method: 'POST', body: form })
    if (version !== operationVersion) return
    const mediaId = media?.id
    if (!mediaId) throw new Error('后端未返回视频 ID，无法提交分析')
    saved = true
    await journal.patch(clue.id, { mediaId, state: 'SAVED' })
    if (version !== operationVersion) return
    await renderImportClues(journal)
    await loadReportSource(mediaId, version)
    if (version !== operationVersion) return
    await continueSavedAnalysis(mediaId, goal, els.mode.value || 'AUTO', version, journal, clue)
  } catch (error) {
    if (version !== operationVersion) return
    showView('ready')
    setBusy(false)
    setTopStatus(saved ? '视频已保存' : '导入待处理')
    if (saved) showNotice(`视频已保存，分析提交失败：${error.message || '请核对后继续'}`, true)
    else if (needsImportReconciliation(error)) showNotice('导入结果待核对。请核对已有视频，系统不会自动再次导入。', true)
    else { await journal.remove(clue.id); showNotice(sourceErrorText(error), true) }
    await renderImportClues(journal)
  }
}

async function handleLogin(event) {
  event.preventDefault()
  if (els.loginSubmit.disabled) return
  const username = els.loginUsername.value.trim()
  const password = els.loginPassword.value
  if (!username || !password) {
    showNotice('请输入用户名和密码', true)
    return
  }
  setBusy(true)
  const version = ++operationVersion
  try {
    const data = await requestJson('/user/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ username, password })
    })
    if (version !== operationVersion) return
    if (!data?.token) throw new Error('登录接口未返回有效令牌')
    await setToken(data.token, data.userInfo)
    if (version !== operationVersion) return
    await loadImportClues(version)
    if (version !== operationVersion) return
    els.loginPassword.value = ''
    els.notice.hidden = true
    await enterReadyView({ silentPrefill: true })
    if (version !== operationVersion) return
    setBusy(false)
    await renderImportClues(importJournal, version)
  } catch (error) {
    if (version === operationVersion) showNotice(error.message || String(error), true)
  } finally {
    if (version === operationVersion) setBusy(false)
  }
}

async function init() {
  renderStageList()
  onAuthExpired = () => {
    operationVersion += 1
    stopStream()
    resetRunningView()
    setBusy(false)
    showView('login')
    showNotice('登录已过期，请重新登录', true)
  }

  els.loginForm.addEventListener('submit', handleLogin)
  els.grabBtn.addEventListener('click', () => enterReadyView())
  els.submitBtn.addEventListener('click', submitAnalysis)
  els.inspectSource.addEventListener('click', inspectCandidate)
  els.scopeMore.addEventListener('click', () => reviewingImport?.mediaId && loadScopeCandidates(reviewingImport))
  els.startSaved.addEventListener('click', submitSavedAnalysis)
  els.confirmImport.addEventListener('click', confirmImportCandidate)
  els.refreshImport.addEventListener('click', () => reviewingImport && reviewImport(reviewingImport))
  els.importCandidate.addEventListener('change', () => {
    if (els.logoutBtn.disabled) return
    candidateVerified = false; els.confirmImport.disabled = true; els.candidateSource.textContent = ''
  })
  els.logoutBtn.addEventListener('click', async () => {
    if (els.logoutBtn.disabled) return
    const version = ++operationVersion
    els.importReview.hidden = true
    setBusy(true)
    stopStream()
    try {
      await apiRequest('/user/logout', { method: 'POST', signal: AbortSignal.timeout(3000) }).catch(() => {})
      if (version !== operationVersion) return
      await clearToken(version)
      if (version !== operationVersion) return
      els.notice.hidden = true
      showView('login')
    } finally {
      if (version === operationVersion) setBusy(false)
    }
  })
  els.backBtn.addEventListener('click', () => {
    operationVersion += 1
    stopStream()
    setBusy(false)
    showView('ready')
  })

  chrome.storage.onChanged?.addListener((changes, area) => {
    if (area !== 'local') return
    if (TOKEN_KEY in changes) {
      // Chrome 删除键时省略 newValue，本窗口登录和登出均一次更新两个键。
      const token = changes[TOKEN_KEY].newValue || null
      if (token === expectedToken) return
      expectedToken = token
    } else if (!changes[USER_KEY]
      || String(changes[USER_KEY].newValue?.id) === String(changes[USER_KEY].oldValue?.id)) return
    operationVersion += 1
    stopStream()
    const journal = importJournal
    resetAccountView()
    journal?.clear()
    setBusy(false)
    showView('login')
    showNotice('账号会话已变化，请重新登录后继续核对。', true)
  })

  const version = operationVersion
  try {
    const token = await getToken()
    if (version !== operationVersion) return
    expectedToken = token
    if (!token) return showView('login')
    await loadImportClues(version)
    if (version !== operationVersion) return
    await renderImportClues(importJournal, version)
    if (version === operationVersion) await enterReadyView({ silentPrefill: true })
  } catch (error) {
    if (version === operationVersion) throw error
  }
}

init().catch(error => showNotice(error.message || '初始化失败，请重新打开扩展', true))
