import assert from 'node:assert/strict'
import test, { beforeEach } from 'node:test'
import { useAnalysisWorkspace } from './useAnalysisWorkspace.js'
import { clearAuthToken, setAuthToken } from './api.js'

const item = { id: 7, filename: 'sample.mp4' }
const storedScope = { goal: '检查论据', mode: 'REVIEW', state: 'COMPLETED', resultReadable: true }
const json = data => Response.json({ code: 0, message: 'success', data })
const deferred = () => {
  let resolve
  const promise = new Promise(done => { resolve = done })
  return { promise, resolve }
}

beforeEach(() => {
  const storage = new Map()
  globalThis.localStorage = {
    getItem: key => storage.get(key) ?? null,
    setItem: (key, value) => storage.set(key, value),
    removeItem: key => storage.delete(key)
  }
  setAuthToken('token')
})

function setup(options = {}) {
  const starts = []
  const workspace = useAnalysisWorkspace({
    demoMode: false,
    taskStreams: { has: () => false, start: (...args) => { starts.push(args) }, stopMedia() {}, stop() {} },
    showMessage() {}, refreshMediaList: async () => {}, findMediaItem: () => item,
    workspacePersistence: options.workspacePersistence,
    onMediaUnavailable: options.onMediaUnavailable
  })
  return { ...workspace, starts }
}

test('closing a workspace releases playback and rejects its late URL response', async () => {
  const playback = deferred()
  globalThis.fetch = async url => {
    if (url.startsWith('/media/playback')) return playback.promise
    if (url.startsWith('/analysis/analysis-scopes')) return json({ items: [], hasMore: false })
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.closeSidebar()
  assert.equal(workspace.sidebar.value.playbackLoading, false)
  playback.resolve(json('https://example.com/late.mp4'))
  // 等待 fetch、信封解析和播放正文读取完成。
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(workspace.sidebar.value.playbackUrl, '')
  assert.equal(workspace.sidebar.value.visible, false)
})

test('selection capture expires when a composer mode or goal changes and changes back', () => {
  const workspace = setup()
  for (const [field, next] of [['analysisMode', 'REVIEW'], ['goal', '另一个目标']]) {
    const original = workspace.sidebar.value[field]
    const isCurrent = workspace.captureSelection()
    workspace.sidebar.value[field] = next
    workspace.sidebar.value[field] = original
    assert.equal(isCurrent(), false, `${field} changed twice`)
  }
})

test('an explicit remote deletion notifies application resource cleanup', async () => {
  globalThis.fetch = async url => {
    if (url.startsWith('/analysis/analysis-scopes')) return json({ items: [storedScope], hasMore: false })
    if (url.startsWith('/analysis/analysis-status')) return json({ state: 'PROCESSING', stage: 'EXECUTOR' })
    return json(null)
  }
  const discarded = []
  const workspace = setup({ onMediaUnavailable: id => discarded.push(id) })
  await workspace.openAgent(item)
  await workspace.starts[0][4]({ type: 'media_deleted' })
  assert.deepEqual(discarded, [item.id])
  assert.equal(workspace.sidebar.value.mediaId, null)
})

test('restoring a persisted scope reads that exact scope without routing or submitting', async () => {
  const requests = []
  globalThis.fetch = async (url, options = {}) => {
    requests.push({ url, method: options.method || 'GET' })
    if (url.startsWith('/analysis/analysis-scopes')) return json({ items: [
      { goal: '其他目标', mode: 'GENERAL', state: 'PROCESSING', resultReadable: false }
    ], hasMore: false })
    if (url.startsWith('/analysis/analysis-status')) return json({
      state: 'COMPLETED', result: '恢复后的审查报告', completionId: 'completion-7'
    })
    if (url.startsWith('/media/playback')) return json('https://example.com/video.mp4')
    if (url.startsWith('/analysis/agent-')) return json(null)
    return json(null)
  }
  const stored = []
  const cleared = []
  const workspace = setup({ workspacePersistence: {
    userId: () => 9,
    save: value => stored.push(value),
    clear: () => cleared.push(true)
  } })
  await workspace.openAgent(item, { preferredScope: { goal: '检查论据', mode: 'REVIEW' } })
  assert.equal(workspace.sidebar.value.goal, '检查论据')
  assert.equal(workspace.sidebar.value.analysisMode, 'REVIEW')
  assert.equal(workspace.sidebar.value.content, '恢复后的审查报告')
  assert.equal(requests.some(request => request.method === 'POST'), false)
  assert.equal(requests.some(request => request.url.startsWith('/analysis/route')), false)
  assert.deepEqual(stored.at(-1), {
    userId: 9, mediaId: 7, goal: '检查论据', analysisMode: 'REVIEW'
  })
  assert.equal(cleared.length, 0)
})

test('closing or resetting the workspace clears the tab-scoped recovery clue', async () => {
  const cleared = []
  globalThis.fetch = async url => {
    if (url.startsWith('/analysis/analysis-scopes')) return json({ items: [], hasMore: false })
    if (url.startsWith('/media/playback')) return json('https://example.com/video.mp4')
    return json(null)
  }
  const workspace = setup({ workspacePersistence: { userId: () => 9, save() {}, clear: () => cleared.push(true) } })
  await workspace.openAgent(item)
  const isCurrentSelection = workspace.captureSelection()
  assert.equal(isCurrentSelection(), true)
  workspace.closeSidebar()
  assert.equal(isCurrentSelection(), false)
  workspace.resetWorkspace()
  assert.equal(cleared.length, 2)
})

test('a directory outage does not replace or prevent reading the tab selected scope', async () => {
  const saved = []
  const requests = []
  globalThis.fetch = async url => {
    requests.push(url)
    if (url.startsWith('/analysis/analysis-scopes')) return new Response('directory unavailable', { status: 503 })
    if (url.startsWith('/analysis/analysis-status')) return json({ state: 'COMPLETED', result: '原作用域报告' })
    return json(null)
  }
  const workspace = setup({ workspacePersistence: { userId: () => 9, save: value => saved.push(value) } })
  await workspace.openAgent(item, { preferredScope: { goal: '原审查目标', mode: 'REVIEW' } })
  assert.equal(workspace.sidebar.value.content, '原作用域报告')
  assert.ok(saved.every(value => value.goal === '原审查目标' && value.analysisMode === 'REVIEW'))
  assert.equal(requests.some(url => url.includes('/analysis/route')), false)
})

test('a lost plain-text submission response rechecks the exact scope instead of requiring another submit', async () => {
  const requests = []
  globalThis.fetch = async (url, options = {}) => {
    requests.push([url, options.method || 'GET'])
    if (url.startsWith('/analysis/analysis-scopes')) return json({ items: [], hasMore: false })
    if (url.startsWith('/analysis/ai?')) return new Response('upstream response lost', { status: 502 })
    if (url.startsWith('/analysis/analysis-status')) return json({ state: 'COMPLETED', result: '实际已完成的报告' })
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.goal = '原提交目标'
  workspace.sidebar.value.analysisMode = 'REVIEW'
  await workspace.submitAgent()
  assert.equal(workspace.sidebar.value.content, '实际已完成的报告')
  assert.equal(requests.filter(([, method]) => method === 'POST').length, 1)
  const read = requests.find(([url]) => url.startsWith('/analysis/analysis-status'))
  assert.equal(new URL(read[0], 'http://test').searchParams.get('goal'), '原提交目标')
})

test('a late uncertain submission cannot switch a different media workspace to the old scope', async () => {
  const pending = deferred()
  const reads = []
  globalThis.fetch = async url => {
    if (url.startsWith('/analysis/analysis-scopes')) return json({ items: [], hasMore: false })
    if (url.startsWith('/analysis/ai?')) return pending.promise
    if (url.startsWith('/analysis/analysis-status')) reads.push(url)
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.goal = '媒体A目标'
  workspace.sidebar.value.analysisMode = 'GENERAL'
  const submission = workspace.submitAgent()
  await new Promise(resolve => setImmediate(resolve))
  await workspace.openAgent({ id: 8, filename: '另一视频' })
  pending.resolve(new Response('response lost', { status: 502 }))
  await submission
  assert.equal(workspace.sidebar.value.mediaId, 8)
  assert.notEqual(workspace.sidebar.value.goal, '媒体A目标')
  assert.equal(reads.length, 0)
})

test('a missing context keeps the saved media readable and exposes a stable recovery message', async () => {
  globalThis.fetch = async url => {
    if (url.startsWith('/analysis/analysis-scopes')) return json({ items: [], hasMore: false })
    if (url.startsWith('/media/playback')) return json('https://example.com/video.mp4')
    if (url.startsWith('/analysis/analysis-status')) {
      return Response.json({
        code: 40900,
        message: '视频上下文不可用，请重新导入',
        data: { reason: 'SOURCE_CONTEXT_UNAVAILABLE' }
      }, { status: 404 })
    }
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  await workspace.openAnalysisScope({ goal: '检查论据', mode: 'REVIEW' })
  assert.equal(workspace.sidebar.value.mediaId, 7)
  assert.equal(workspace.sidebar.value.mode, 'compose')
  assert.equal(workspace.sidebar.value.error, '视频上下文尚未准备好，请重新导入或稍后重试')
})

test('late history cannot replace a new submission and old metadata is cleared', async () => {
  const history = deferred()
  globalThis.fetch = async url => {
    if (url.startsWith('/analysis/analysis-status')) return history.promise
    if (url.startsWith('/media/playback')) return json('https://example.com/video.mp4')
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  const opening = workspace.openAnalysisScope(storedScope)
  workspace.startNewAnalysis()
  workspace.sidebar.value.plan = { tasks: ['old plan'] }
  workspace.sidebar.value.evaluation = { criticPassed: true }
  workspace.sidebar.value.feedback = 1
  await workspace.submitAgent()
  history.resolve(json({ state: 'COMPLETED', result: 'old result' }))
  await opening
  assert.equal(workspace.sidebar.value.mode, 'result')
  assert.equal(workspace.sidebar.value.content, '')
  assert.equal(workspace.sidebar.value.evaluation, null)
  assert.equal(workspace.sidebar.value.feedback, null)
  assert.equal(workspace.sidebar.value.plan, null)
  assert.equal(workspace.starts.length, 1)
})

test('logout during submission cannot restart task streams', async () => {
  const submission = deferred()
  globalThis.fetch = async url => url.startsWith('/analysis/ai?')
    ? submission.promise : json({ state: 'NOT_STARTED' })
  const workspace = setup()
  await workspace.openAgent(item)
  const submitting = workspace.submitAgent()
  clearAuthToken()
  workspace.resetWorkspace()
  submission.resolve(json(null))
  await submitting
  assert.equal(workspace.starts.length, 0)
  assert.equal(workspace.sidebar.value.mediaId, null)
})

test('opening a video prefers the latest active scope and can select another report', async () => {
  const requests = []
  globalThis.fetch = async (url, options) => {
    requests.push({ url, method: options.method })
    if (url.startsWith('/analysis/analysis-scopes')) return json({ items: [
      { goal: '学习这段视频', mode: 'LEARNING', state: 'PROCESSING', resultReadable: false },
      { goal: '检查论据', mode: 'REVIEW', state: 'COMPLETED', resultReadable: true }
    ], hasMore: false })
    if (url.startsWith('/analysis/analysis-status')) {
      const { searchParams } = new URL(url, 'http://test')
      return json(searchParams.get('mode') === 'REVIEW'
        ? { state: 'COMPLETED', result: '审查报告' }
        : { state: 'PROCESSING', message: '分析中' })
    }
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  assert.equal(workspace.sidebar.value.goal, '学习这段视频')
  assert.equal(workspace.sidebar.value.analysisMode, 'LEARNING')
  assert.equal(workspace.starts.length, 1)
  await workspace.openAnalysisScope(workspace.sidebar.value.analysisScopes[1])
  assert.equal(workspace.sidebar.value.analysisMode, 'REVIEW')
  assert.equal(workspace.sidebar.value.content, '审查报告')
  assert.equal(requests.some(request => request.method === 'POST'), false)
})

test('the same scope is rechecked once at the deadline after confirmation and SSE loss', async t => {
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'], now: 0 })
  const requests = []
  const completed = deferred()
  globalThis.fetch = async (url, options) => {
    requests.push({ url, method: options.method })
    if (url.startsWith('/analysis/ai?')) return Response.json({
      code: 50000, message: '派发结果待确认',
      data: { reason: 'ANALYSIS_DISPATCH_UNKNOWN', dispatchDeadline: '1970-01-01T00:00:01Z' }
    }, { status: 500 })
    if (url.startsWith('/analysis/analysis-status?')) return completed.promise
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.goal = '检查论据'
  workspace.sidebar.value.analysisMode = 'REVIEW'
  await workspace.submitAgent()
  assert.equal(workspace.starts.length, 1)
  const handleEvent = workspace.starts[0][4]
  const pending = {
    state: 'QUEUED', stage: 'DISPATCH_PENDING', message: '派发结果待确认',
    dispatchDeadline: '1970-01-01T00:00:01Z', version: 1
  }
  await handleEvent(pending)
  await handleEvent(pending)
  assert.equal(workspace.sidebar.value.statusMessage, '派发结果待确认')
  await handleEvent({ ...pending, stage: 'QUEUED', message: '已排队', version: 2 })
  assert.equal(workspace.sidebar.value.dispatchPending, false)
  workspace.starts[0][5](new Error('事件流连接耗尽'), 3, true)
  assert.equal(workspace.sidebar.value.loading, true)
  t.mock.timers.tick(999)
  assert.equal(requests.filter(request => request.url.includes('/analysis-status')).length, 0)
  t.mock.timers.tick(1)
  completed.resolve(json({ state: 'COMPLETED', result: '恢复的报告', reason: 'ANALYSIS_DISPATCH_EXPIRED', version: 3 }))
  await new Promise(resolve => setImmediate(resolve))
  const rechecks = requests.filter(request => request.url.includes('/analysis-status'))
  assert.equal(rechecks.length, 1)
  assert.equal(new URL(rechecks[0].url, 'http://test').searchParams.get('mode'), 'REVIEW')
  assert.equal(requests.filter(request => request.method === 'POST').length, 1)
  assert.equal(workspace.sidebar.value.content, '恢复的报告')
  assert.match(workspace.sidebar.value.statusMessage, /此前的报告/)
})

test('waiting recovery rechecks the same scope at the recovery deadline', async t => {
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'], now: 0 })
  const requests = []
  const completed = deferred()
  globalThis.fetch = async (url, options) => {
    requests.push({ url, method: options.method })
    if (url.startsWith('/analysis/ai?')) {
      return Response.json({ code: 0, message: 'success', data: null }, { status: 202 })
    }
    if (url.startsWith('/analysis/analysis-status?')) return completed.promise
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.goal = '检查论据'
  workspace.sidebar.value.analysisMode = 'REVIEW'
  await workspace.submitAgent()
  const handleEvent = workspace.starts[0][4]
  await handleEvent({
    state: 'QUEUED', stage: 'RETRYING', message: '等待恢复，将自动接管',
    recoveryDeadline: '1970-01-01T00:00:05Z', version: 2
  })
  assert.equal(workspace.sidebar.value.statusMessage, '等待恢复，将自动接管')
  assert.equal(workspace.sidebar.value.dispatchDeadline, '1970-01-01T00:00:05Z')
  workspace.starts[0][5](new Error('事件流连接耗尽'), 3, true)
  t.mock.timers.tick(5000)
  completed.resolve(json({
    state: 'COMPLETED', result: '旧报告', reason: 'ANALYSIS_RECOVERY_EXPIRED', version: 3
  }))
  await new Promise(resolve => setImmediate(resolve))
  const rechecks = requests.filter(request => request.url.includes('/analysis-status'))
  assert.equal(rechecks.length, 1)
  assert.equal(workspace.sidebar.value.content, '旧报告')
  assert.match(workspace.sidebar.value.statusMessage, /恢复期限已过/)
  assert.equal(requests.filter(request => request.method === 'POST').length, 1)
})

test('an unknown response without timing data immediately checks the durable scope', async () => {
  const confirmed = deferred()
  const requests = []
  globalThis.fetch = async (url, options) => {
    requests.push([url, options.method])
    if (url.startsWith('/analysis/ai?')) return Response.json({
      code: 50000, message: '派发结果待确认', reason: 'ANALYSIS_DISPATCH_UNKNOWN'
    }, { status: 500 })
    if (url.startsWith('/analysis/analysis-status?')) return confirmed.promise
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.goal = '检查论据'
  workspace.sidebar.value.analysisMode = 'REVIEW'
  await workspace.submitAgent()
  assert.equal(workspace.sidebar.value.dispatchPending, true)
  confirmed.resolve(json({ state: 'COMPLETED', result: '已完成的成果', version: 6 }))
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(workspace.sidebar.value.content, '已完成的成果')
  const status = requests.find(([url]) => url.startsWith('/analysis/analysis-status?'))
  assert.equal(new URL(status[0], 'http://test').searchParams.get('mode'), 'REVIEW')
  assert.equal(requests.filter(([, method]) => method === 'POST').length, 1)
})

test('terminal stream errors return the analysis panel to a visible retry state', async () => {
  globalThis.fetch = async () => json({ state: 'NOT_STARTED' })
  const workspace = setup()
  await workspace.openAgent(item)
  await workspace.submitAgent()
  const onError = workspace.starts[0][5]
  onError(new Error('没有权限读取任务'), 1, true)
  assert.equal(workspace.sidebar.value.loading, false)
  assert.equal(workspace.sidebar.value.mode, 'compose')
  assert.equal(workspace.sidebar.value.error, '没有权限读取任务')
})

test('media not found clears the open report, playback and metadata instead of keeping deleted content', async () => {
  globalThis.fetch = async url => {
    if (url.startsWith('/analysis/analysis-scopes')) return json({ items: [storedScope], hasMore: false })
    if (url.startsWith('/analysis/analysis-status')) return json({ state: 'COMPLETED', result: 'private report' })
    if (url.startsWith('/media/playback')) return json('https://example.com/video.mp4')
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  assert.equal(workspace.sidebar.value.content, 'private report')
  workspace.sidebar.value.plan = { tasks: ['private plan'] }
  workspace.sidebar.value.followUp = 'question'
  globalThis.fetch = async () => new Response('媒体不存在', { status: 404 })
  await workspace.submitFollowUp()
  assert.equal(workspace.sidebar.value.mediaId, null)
  assert.equal(workspace.sidebar.value.content, '')
  assert.equal(workspace.sidebar.value.playbackUrl, '')
  assert.equal(workspace.sidebar.value.plan, null)
})

test('closing an evidence search releases its busy state and discards the late result', async () => {
  const evidence = deferred()
  globalThis.fetch = async url => url.startsWith('/analysis/evidence-search')
    ? evidence.promise : json({ state: 'NOT_STARTED' })
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.evidenceQuery = 'queue'
  const searching = workspace.searchEvidence()
  workspace.closeSidebar()
  assert.equal(workspace.sidebar.value.evidenceLoading, false)
  evidence.resolve(json([{ snippet: 'late result' }]))
  await searching
  assert.deepEqual(workspace.sidebar.value.evidenceResults, [])
})

test('detailed evidence search keeps retrieval mode, warnings and precision metadata', async () => {
  let requestedUrl = ''
  globalThis.fetch = async url => {
    requestedUrl = url
    if (url.startsWith('/analysis/evidence-search')) {
      return json({
        hits: [{ startMs: 1200, endMs: 2800, source: 'PLATFORM_SUBTITLE', precision: 'CUE', snippet: '字幕命中' }],
        retrievalMode: 'LOCAL_KEYWORD',
        warnings: ['VECTOR_UNAVAILABLE']
      })
    }
    if (url.startsWith('/media/playback')) return json('https://example.com/video.mp4')
    return json({ state: 'NOT_STARTED' })
  }
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.evidenceQuery = '字幕'
  await workspace.searchEvidence()
  assert.match(requestedUrl, /[?&]details=true(?:&|$)/)
  assert.equal(workspace.sidebar.value.evidenceRetrievalMode, 'LOCAL_KEYWORD')
  assert.deepEqual(workspace.sidebar.value.evidenceWarnings, ['VECTOR_UNAVAILABLE'])
  assert.equal(workspace.sidebar.value.evidenceResults[0].precision, 'CUE')
  assert.equal(workspace.sidebar.value.evidenceError, '')
})

test('detailed evidence search reports an empty match without treating a warning as a hit', async () => {
  globalThis.fetch = async url => url.startsWith('/analysis/evidence-search')
    ? json({ hits: [], retrievalMode: 'LOCAL_KEYWORD', warnings: ['NO_MATCH'] })
    : json({ state: 'NOT_STARTED' })
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.evidenceQuery = '不存在的术语'
  await workspace.searchEvidence()
  assert.deepEqual(workspace.sidebar.value.evidenceResults, [])
  assert.equal(workspace.sidebar.value.evidenceError, '没有找到匹配的视频证据')
  assert.equal(workspace.sidebar.value.evidenceRetrievalMode, 'LOCAL_KEYWORD')
  assert.deepEqual(workspace.sidebar.value.evidenceWarnings, ['NO_MATCH'])
})

test('legacy evidence search list remains readable when detailed response is unavailable', async () => {
  globalThis.fetch = async url => url.startsWith('/analysis/evidence-search')
    ? json([{ startMs: 3400, endMs: 5200, source: 'ASR', precision: 'CUE', snippet: '旧版结果' }])
    : json({ state: 'NOT_STARTED' })
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.evidenceQuery = '旧版'
  await workspace.searchEvidence()
  assert.equal(workspace.sidebar.value.evidenceRetrievalMode, 'LEGACY')
  assert.equal(workspace.sidebar.value.evidenceResults[0].source, 'ASR')
  assert.equal(workspace.sidebar.value.evidenceResults[0].precision, 'CUE')
  assert.equal(workspace.sidebar.value.evidenceError, '')
})

test('evidence search keeps a visible backend error and clears stale retrieval details', async () => {
  globalThis.fetch = async url => url.startsWith('/analysis/evidence-search')
    ? new Response('向量检索暂时不可用', { status: 503 })
    : json({ state: 'NOT_STARTED' })
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.evidenceQuery = '降级'
  workspace.sidebar.value.evidenceRetrievalMode = 'HYBRID'
  workspace.sidebar.value.evidenceWarnings = ['stale-warning']
  await workspace.searchEvidence()
  assert.deepEqual(workspace.sidebar.value.evidenceResults, [])
  assert.equal(workspace.sidebar.value.evidenceError, '向量检索暂时不可用')
  assert.equal(workspace.sidebar.value.evidenceRetrievalMode, '')
  assert.deepEqual(workspace.sidebar.value.evidenceWarnings, [])
  assert.equal(workspace.sidebar.value.evidenceLoading, false)
})

test('media deletion event discards the workspace and rejects a buffered completion', async () => {
  globalThis.fetch = async () => json({ state: 'NOT_STARTED' })
  const workspace = setup()
  await workspace.openAgent(item)
  await workspace.submitAgent()
  const onEvent = workspace.starts[0][4]
  await onEvent({ type: 'media_deleted' })
  await onEvent({ state: 'COMPLETED', result: 'late report' })
  assert.equal(workspace.sidebar.value.mediaId, null)
  assert.equal(workspace.sidebar.value.content, '')
})

test('switching panels while transcription is submitted keeps its background stream', async () => {
  const submission = deferred()
  let submitted
  const started = new Promise(resolve => { submitted = resolve })
  globalThis.fetch = async url => {
    if (url.startsWith('/analysis/transcribe?')) {
      submitted()
      return submission.promise
    }
    return json({ state: 'NOT_STARTED' })
  }
  const workspace = setup()
  const transcribing = workspace.transcribe(item.id)
  await started
  await workspace.openAgent({ id: 8, filename: 'another.mp4' })
  submission.resolve(json(null))
  await transcribing
  assert.equal(workspace.sidebar.value.mediaId, 8)
  assert.equal(workspace.starts.length, 1)
  assert.equal(workspace.starts[0][0], 7)
  assert.equal(workspace.starts[0][1], 'text')
})

test('a late accepted transcription cannot reopen a stream after media deletion', async () => {
  const submission = deferred()
  let submitted
  const started = new Promise(resolve => { submitted = resolve })
  globalThis.fetch = async url => {
    if (url.startsWith('/analysis/transcribe?')) {
      submitted()
      return submission.promise
    }
    return json({ state: 'NOT_STARTED' })
  }
  const workspace = setup()
  const transcribing = workspace.transcribe(item.id)
  await started
  workspace.discardMediaWorkspace(item.id)
  submission.resolve(json(null))
  await transcribing
  assert.equal(workspace.starts.length, 0)
  assert.equal(workspace.sidebar.value.mediaId, null)
})

test('a late follow-up from the previous plan cannot append to a revision of the same goal', async () => {
  const answer = deferred()
  globalThis.fetch = async url => {
    if (url.startsWith('/analysis/follow-up')) return answer.promise
    if (url.startsWith('/analysis/analysis-scopes')) return json({ items: [storedScope], hasMore: false })
    if (url.startsWith('/analysis/analysis-status')) {
      return json({ state: 'COMPLETED', result: 'old report', completionId: 'r1' })
    }
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  assert.equal(workspace.sidebar.value.content, 'old report')
  workspace.sidebar.value.followUp = 'old plan question'
  const asking = workspace.submitFollowUp()
  workspace.sidebar.value.planDraft = ['new task']
  await workspace.rerunWithPlan()
  const onEvent = workspace.starts[0][4]
  await onEvent({ state: 'QUEUED', stage: 'QUEUED', message: '任务已排队', version: 1 })
  answer.resolve(json('late old answer'))
  await asking
  assert.equal(workspace.sidebar.value.content, 'old report')
  assert.equal(workspace.sidebar.value.reportCompletionId, 'r1')
  assert.deepEqual(workspace.sidebar.value.followUpMessages, [])
  assert.equal(workspace.sidebar.value.loading, true)
  assert.equal(workspace.sidebar.value.followUpLoading, false)
  assert.equal(workspace.sidebar.value.rerunLoading, false)
  await onEvent({ state: 'PROCESSING', stage: 'EXECUTOR', version: 2 })
  assert.equal(workspace.sidebar.value.content, '')
  assert.equal(workspace.sidebar.value.reportCompletionId, null)
})

test('follow-up uses the completed report identity and keeps the report separate from Q&A', async () => {
  let followUpUrl = ''
  globalThis.fetch = async url => {
    if (url.startsWith('/analysis/analysis-scopes')) return json({ items: [storedScope], hasMore: false })
    if (url.startsWith('/analysis/analysis-status')) {
      return json({ state: 'COMPLETED', result: '原始报告', completionId: 'r1' })
    }
    if (url.startsWith('/analysis/follow-up')) {
      followUpUrl = url
      return json('追问回答')
    }
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  assert.equal(workspace.sidebar.value.reportCompletionId, 'r1')

  workspace.sidebar.value.followUp = '还有哪些风险？'
  await workspace.submitFollowUp()

  const params = new URL(followUpUrl, 'http://test').searchParams
  assert.equal(params.get('completionId'), 'r1')
  // 追问不得改写正式报告正文，导出仍只依赖 sidebar.content。
  assert.equal(workspace.sidebar.value.content, '原始报告')
  assert.deepEqual(workspace.sidebar.value.followUpMessages, [
    { question: '还有哪些风险？', answer: '追问回答' }
  ])
  assert.equal(workspace.sidebar.value.followUp, '')
})

test('a follow-up whose history could not be saved still appends the answer and shows a notice', async () => {
  globalThis.fetch = async url => {
    if (url.startsWith('/analysis/analysis-scopes')) return json({ items: [storedScope], hasMore: false })
    if (url.startsWith('/analysis/analysis-status')) {
      return json({ state: 'COMPLETED', result: '报告', completionId: 'r1' })
    }
    if (url.startsWith('/analysis/follow-up')) {
      return Response.json({
        code: 0, message: 'success', reason: 'FOLLOW_UP_HISTORY_UNSAVED', data: '离线回答'
      })
    }
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.followUp = '记录会保存吗？'
  await workspace.submitFollowUp()
  assert.deepEqual(workspace.sidebar.value.followUpMessages, [
    { question: '记录会保存吗？', answer: '离线回答' }
  ])
  assert.equal(workspace.sidebar.value.followUpNotice, '回答已生成，但对话记录未保存')
})

test('a report-changed follow-up failure keeps the answer out and asks the user to refresh', async () => {
  globalThis.fetch = async url => {
    if (url.startsWith('/analysis/analysis-scopes')) return json({ items: [storedScope], hasMore: false })
    if (url.startsWith('/analysis/analysis-status')) {
      return json({ state: 'COMPLETED', result: '原报告', completionId: 'r1' })
    }
    if (url.startsWith('/analysis/follow-up')) {
      return Response.json({
        code: 40900, message: '报告已更新，请刷新后重试', reason: 'REPORT_CHANGED'
      }, { status: 409 })
    }
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.followUp = '新问题'
  await workspace.submitFollowUp()
  assert.deepEqual(workspace.sidebar.value.followUpMessages, [])
  assert.equal(workspace.sidebar.value.content, '原报告')
  assert.equal(workspace.sidebar.value.followUpNotice, '报告已更新，请刷新后重试')
  assert.equal(workspace.sidebar.value.followUpLoading, false)
})

test('a revision sends the completion identity and a report-changed conflict preserves the report', async () => {
  let reviseUrl = ''
  globalThis.fetch = async url => {
    if (url.startsWith('/analysis/analysis-scopes')) return json({ items: [storedScope], hasMore: false })
    if (url.startsWith('/analysis/analysis-status')) {
      return json({ state: 'COMPLETED', result: '待修订报告', completionId: 'r1' })
    }
    if (url.startsWith('/analysis/agent-revise')) {
      reviseUrl = url
      return Response.json({
        code: 40900, message: '报告已更新，请刷新后重试', reason: 'REPORT_CHANGED'
      }, { status: 409 })
    }
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.plan = { tasks: ['旧任务'] }
  workspace.sidebar.value.planDraft = ['新任务']
  await workspace.rerunWithPlan()
  assert.equal(new URL(reviseUrl, 'http://test').searchParams.get('completionId'), 'r1')
  assert.deepEqual(workspace.sidebar.value.plan, { tasks: ['旧任务'] })
  assert.equal(workspace.sidebar.value.content, '待修订报告')
  assert.equal(workspace.sidebar.value.rerunLoading, false)
})

test('a revision follows the effective scope returned by the server', async () => {
  globalThis.fetch = async url => {
    if (url.startsWith('/analysis/analysis-scopes')) return json({ items: [storedScope], hasMore: false })
    if (url.startsWith('/analysis/analysis-status')) {
      return json({ state: 'COMPLETED', result: '待修订报告', completionId: 'r1' })
    }
    if (url.startsWith('/analysis/agent-revise')) {
      return Response.json({
        code: 0,
        message: 'success',
        data: { mediaId: 7, goal: '修订后的目标', mode: 'LEARNING' }
      }, { status: 202 })
    }
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.plan = { tasks: ['旧任务'] }
  workspace.sidebar.value.planDraft = ['新任务']
  await workspace.rerunWithPlan()

  assert.equal(workspace.sidebar.value.goal, '修订后的目标')
  assert.equal(workspace.sidebar.value.analysisMode, 'LEARNING')
  assert.equal(workspace.sidebar.value.rerunLoading, false)
  assert.equal(workspace.sidebar.value.content, '')
  assert.equal(workspace.sidebar.value.reportCompletionId, null)
  assert.equal(workspace.starts.at(-1)[2], 'LEARNING:修订后的目标')
})

test('an answer for a replaced report cannot clear the newer report question in progress', async () => {
  const oldAnswer = deferred()
  const newAnswer = deferred()
  globalThis.fetch = async url => {
    if (url.startsWith('/analysis/analysis-scopes')) return json({ items: [storedScope], hasMore: false })
    if (url.startsWith('/analysis/analysis-status')) {
      return json({ state: 'COMPLETED', result: '第一版报告', completionId: 'r1' })
    }
    if (url.startsWith('/analysis/follow-up')) {
      const completionId = new URL(url, 'http://test').searchParams.get('completionId')
      return completionId === 'r1' ? oldAnswer.promise : newAnswer.promise
    }
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  const panel = workspace.sidebar.value
  panel.followUp = '第一版问题'
  const oldRequest = workspace.submitFollowUp()

  // 模拟只更换同一工作区的完成报告，不切换作用域和工作区代次。
  panel.reportCompletionId = 'r2'
  panel.content = '第二版报告'
  panel.followUpLoading = false
  panel.followUp = '第二版问题'
  const newRequest = workspace.submitFollowUp()
  oldAnswer.resolve(json('第一版答案'))
  await oldRequest
  assert.equal(panel.followUpLoading, true)
  assert.equal(panel.followUp, '第二版问题')
  assert.deepEqual(panel.followUpMessages, [])

  newAnswer.resolve(json('第二版答案'))
  await newRequest
  assert.deepEqual(panel.followUpMessages, [{ question: '第二版问题', answer: '第二版答案' }])
  assert.equal(panel.followUpLoading, false)
})

test('an evidence result cannot cross to the same video transcription panel', async () => {
  const evidence = deferred()
  globalThis.fetch = async url => {
    if (url.startsWith('/analysis/evidence-search')) return evidence.promise
    if (url.startsWith('/analysis/transcription-status')) return json({ state: 'COMPLETED', result: '独立转写' })
    if (url.startsWith('/analysis/analysis-scopes')) return json({ items: [], hasMore: false })
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.evidenceQuery = '查找证据'
  const searching = workspace.searchEvidence()
  await workspace.transcribe(item.id)
  evidence.resolve(json({ hits: [{ snippet: '旧证据' }], retrievalMode: 'VECTOR' }))
  await searching
  assert.equal(workspace.sidebar.value.type, 'text')
  assert.equal(workspace.sidebar.value.content, '独立转写')
  assert.equal(workspace.sidebar.value.evidenceLoading, false)
  assert.equal(workspace.sidebar.value.evidenceRetrievalMode, '')
  assert.deepEqual(workspace.sidebar.value.evidenceResults, [])
})

test('a new completion on the same scope clears the previous conversation', async () => {
  globalThis.fetch = async url => {
    if (url.startsWith('/analysis/analysis-scopes')) return json({ items: [storedScope], hasMore: false })
    if (url.startsWith('/analysis/analysis-status')) {
      return json({ state: 'COMPLETED', result: '第一版报告', completionId: 'r1' })
    }
    if (url.startsWith('/analysis/follow-up')) return json('第一版回答')
    if (url.startsWith('/analysis/agent-revise')) return json(null)
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.followUp = '第一版问题'
  await workspace.submitFollowUp()
  assert.equal(workspace.sidebar.value.followUpMessages.length, 1)

  workspace.sidebar.value.plan = { tasks: ['旧任务'] }
  workspace.sidebar.value.planDraft = ['新任务']
  await workspace.rerunWithPlan()
  const onEvent = workspace.starts[0][4]
  await onEvent({ state: 'PROCESSING', stage: 'EXECUTOR', message: '分析中', version: 1 })
  assert.equal(workspace.sidebar.value.reportCompletionId, null)
  await onEvent({ state: 'COMPLETED', result: '第二版报告', completionId: 'r2', version: 2 })
  assert.equal(workspace.sidebar.value.reportCompletionId, 'r2')
  assert.deepEqual(workspace.sidebar.value.followUpMessages, [])
  assert.equal(workspace.sidebar.value.content, '第二版报告')
})
