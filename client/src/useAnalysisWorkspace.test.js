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

function setup() {
  const starts = []
  const workspace = useAnalysisWorkspace({
    demoMode: false,
    taskStreams: { has: () => false, start: (...args) => { starts.push(args) }, stopMedia() {}, stop() {} },
    showMessage() {}, refreshMediaList: async () => {}, findMediaItem: () => item
  })
  return { ...workspace, starts }
}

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
    if (url.startsWith('/analysis/analysis-status')) return json({ state: 'COMPLETED', result: 'old report' })
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  assert.equal(workspace.sidebar.value.content, 'old report')
  workspace.sidebar.value.followUp = 'old plan question'
  const asking = workspace.submitFollowUp()
  workspace.sidebar.value.planDraft = ['new task']
  await workspace.rerunWithPlan()
  answer.resolve(json('late old answer'))
  await asking
  assert.equal(workspace.sidebar.value.content, '')
  assert.equal(workspace.sidebar.value.loading, true)
  assert.equal(workspace.sidebar.value.followUpLoading, false)
  assert.equal(workspace.sidebar.value.rerunLoading, false)
})
