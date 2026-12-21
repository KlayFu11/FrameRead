import assert from 'node:assert/strict'
import test from 'node:test'

// Exercise the real event handlers with only Chrome and DOM I/O replaced.
class Element {
  constructor() {
    this.value = ''
    this.hidden = true
    this.disabled = false
    this.className = ''
    this.children = []
    this.dataset = {}
    this.handlers = new Map()
    this.classList = {
      toggle: (name, enabled) => {
        const names = new Set(this.className.split(' ').filter(Boolean))
        if (enabled) names.add(name)
        else names.delete(name)
        this.className = [...names].join(' ')
      },
      add: (...names) => names.forEach(name => this.classList.toggle(name, true)),
      remove: (...names) => names.forEach(name => this.classList.toggle(name, false))
    }
  }
  addEventListener(name, handler) { this.handlers.set(name, handler) }
  replaceChildren(...children) { this.children = children }
  append(...children) { this.children.push(...children) }
}

const flush = () => new Promise(resolve => setImmediate(resolve))

function sessionStorageMock(stored) {
  let notify
  return {
    onChanged: { addListener: listener => { notify = listener } },
    local: {
      get: async key => ({ [key]: stored[key] }),
      set: async values => {
        const changes = {}
        for (const [key, newValue] of Object.entries(values)) {
          changes[key] = { oldValue: stored[key], newValue }
          stored[key] = newValue
        }
        notify(changes, 'local')
      },
      remove: async keys => {
        const changes = {}
        for (const key of [keys].flat()) {
          if (!(key in stored)) continue
          changes[key] = { oldValue: stored[key] }
          delete stored[key]
        }
        if (Object.keys(changes).length) notify(changes, 'local')
      }
    }
  }
}

test('401 during import or automatic routing keeps the login view and stops submission', async () => {
  for (const failAt of ['upload', 'route']) {
    const elements = new Map()
    const element = id => {
      if (!elements.has(id)) elements.set(id, new Element())
      return elements.get(id)
    }
    globalThis.document = { getElementById: element, createElement: () => new Element() }
    const stored = { authToken: 'expired-token', sourceImportUser: { id: 7 } }
    globalThis.chrome = {
      storage: sessionStorageMock(stored),
      tabs: { query: async () => [] }
    }
    const requests = []
    globalThis.fetch = async (url, options) => {
      requests.push(url)
      if (url.includes('/media/upload-url')) {
        assert.equal(options.body.get('url'), 'https://vimeo.com/1234')
        if (failAt === 'upload') return new Response('expired', { status: 401 })
        return Response.json({ code: 0, message: 'success', data: { id: 7 } })
      }
      if (url.includes('/analysis/route')) return new Response('expired', { status: 401 })
      throw new Error(`unexpected request: ${url}`)
    }
    await import(`../sidepanel.js?auth-case=${failAt}`)
    await flush()
    element('video-url').value = 'vimeo.com/1234'
    element('goal').value = 'summarize the video'
    element('mode').value = 'AUTO'
    await element('submit-btn').handlers.get('click')()
    assert.equal(element('login-view').hidden, false)
    assert.equal(element('ready-view').hidden, true)
    assert.equal(element('running-view').hidden, true)
    assert.equal(element('submit-btn').disabled, false)
    assert.equal(element('result').className, 'result')
    assert.equal(stored.authToken, undefined)
    assert.equal(stored.sourceImportUser, undefined)
    assert.equal(element('notice').textContent, '登录已过期，请重新登录')
    assert.equal(requests.some(url => url.includes('/analysis/ai?')), false)
  }
})

for (const deletion of ['http', 'event']) test(`media deletion via ${deletion} clears results and returns to the ready view without reconnecting`, async () => {
  const elements = new Map()
  const element = id => {
    if (!elements.has(id)) elements.set(id, new Element())
    return elements.get(id)
  }
  globalThis.document = { getElementById: element, createElement: () => new Element() }
  globalThis.chrome = {
    storage: { local: { get: async () => ({ authToken: 'token' }) } },
    tabs: { query: async () => [] }
  }
  let streamRequests = 0
  globalThis.fetch = async url => {
    if (url.includes('/media/upload-url')) return Response.json({ code: 0, message: 'success', data: { id: 7 } })
    if (url.includes('/analysis/ai?')) return new Response('', { status: 202 })
    if (url.includes('/analysis/analysis-events')) {
      streamRequests++
      return deletion === 'http'
        ? new Response('媒体不存在', { status: 404 })
        : new Response('event: media_deleted\ndata: {}\n\n', { headers: { 'Content-Type': 'text/event-stream' } })
    }
    throw new Error(`unexpected request: ${url}`)
  }
  await import(`../sidepanel.js?deleted-media=${deletion}`)
  await flush()
  element('video-url').value = 'https://vimeo.com/1234'
  element('goal').value = 'summarize'
  element('mode').value = 'GENERAL'
  await element('submit-btn').handlers.get('click')()
  await flush()
  assert.equal(streamRequests, 1)
  assert.equal(element('running-view').hidden, true)
  assert.equal(element('ready-view').hidden, false)
  assert.equal(element('result').className, 'result')
  assert.equal(element('result').children.length, 0)
  assert.equal(element('submit-btn').disabled, false)
  assert.match(element('notice').textContent, /媒体.*(删除|不可用)/)
})

test('lost import response requires explicit candidate inspection and confirmation, and never imports again', async () => {
  const elements = new Map()
  const element = id => { if (!elements.has(id)) elements.set(id, new Element()); return elements.get(id) }
  globalThis.document = { getElementById: element, createElement: () => new Element() }
  const stored = { authToken: 'session', sourceImportUser: { id: 7 } }
  globalThis.chrome = {
    storage: { local: {
      get: async key => ({ [key]: stored[key] }),
      set: async values => Object.assign(stored, values),
      remove: async key => { delete stored[key] }
    } }, tabs: { query: async () => [] }
  }
  const requests = []
  globalThis.fetch = async url => {
    requests.push(url)
    if (url.includes('/media/upload-url')) throw new Error('lost reply')
    if (url.endsWith('/media/list')) return Response.json({ code: 0, message: 'ok', data: [{ id: 71, filename: 'one.mp4' }, { id: 72, filename: 'two.mp4' }] })
    if (url.includes('/media/source?id=72')) return Response.json({ code: 0, message: 'ok', data: { mediaId: 72, sourceType: 'GENERIC', inputDisplay: 'example.com', adoptionState: 'UNFIXED' } })
    if (url.includes('/analysis/ai?')) return new Response('analysis offline', { status: 503 })
    throw new Error(`unexpected ${url}`)
  }
  await import('../sidepanel.js?lost-import-response')
  await flush()
  element('video-url').value = 'https://example.com/secret-path?signature=secret'
  element('goal').value = 'summarize'
  element('mode').value = 'GENERAL'
  await element('submit-btn').handlers.get('click')()
  assert.match(element('notice').textContent, /结果待核对/)
  assert.equal(JSON.stringify(stored).includes('signature'), false)
  const clueRow = element('import-clues').children[0]
  await clueRow.children[1].handlers.get('click')()
  assert.equal(element('import-candidate').value, '')
  assert.equal(requests.filter(url => url.includes('/media/source')).length, 0)
  assert.equal(element('confirm-import').disabled, true)
  element('import-candidate').value = '72'
  await element('inspect-source').handlers.get('click')()
  assert.match(element('candidate-source').textContent, /尚未固定/)
  await element('confirm-import').handlers.get('click')()
  assert.match(element('notice').textContent, /保存线索已保留/)
  assert.equal(requests.filter(url => url.includes('/media/upload-url')).length, 1)
  assert.equal(requests.filter(url => url.includes('/analysis/ai?')).length, 1)
  const key = Object.keys(stored).find(key => key.startsWith('source-imports:'))
  assert.equal(stored[key][0].mediaId, 72)
  await element('logout-btn').handlers.get('click')()
  assert.equal(stored[key], undefined)
  assert.equal(element('login-view').hidden, false)
})

test('source rejection preserves reason and stage and leaves no uncertain clue', async () => {
  const elements = new Map()
  const element = id => { if (!elements.has(id)) elements.set(id, new Element()); return elements.get(id) }
  globalThis.document = { getElementById: element, createElement: () => new Element() }
  const stored = { authToken: 'session', sourceImportUser: { id: 7 } }
  globalThis.chrome = { storage: { local: {
    get: async key => ({ [key]: stored[key] }), set: async values => Object.assign(stored, values), remove: async key => { delete stored[key] }
  } }, tabs: { query: async () => [] } }
  let requests = 0
  globalThis.fetch = async () => {
    requests++
    return Response.json({ code: 50300, message: '部署获取不可用', data: { reason: 'SOURCE_FETCH_UNAVAILABLE', stage: 'DOWNLOAD' } }, { status: 503 })
  }
  await import('../sidepanel.js?source-stage-error')
  await flush()
  element('video-url').value = 'https://example.com/video'
  element('goal').value = 'summarize'
  await element('submit-btn').handlers.get('click')()
  assert.match(element('notice').textContent, /下载：部署获取不可用/)
  assert.equal(element('import-review').hidden, true)
  assert.equal(requests, 1)
})

test('confirmed save is recorded before analysis, and failed analysis never turns into another import', async () => {
  const elements = new Map()
  const element = id => { if (!elements.has(id)) elements.set(id, new Element()); return elements.get(id) }
  globalThis.document = { getElementById: element, createElement: () => new Element() }
  const stored = { authToken: 'session', sourceImportUser: { id: 7 } }
  globalThis.chrome = { storage: { local: {
    get: async key => ({ [key]: stored[key] }), set: async values => Object.assign(stored, values), remove: async key => { delete stored[key] }
  } }, tabs: { query: async () => [] } }
  let imports = 0, analyses = 0
  globalThis.fetch = async url => {
    if (url.includes('/media/upload-url')) {
      imports++
      return Response.json({ code: 0, message: 'ok', data: { id: 73 } })
    }
    if (url.includes('/analysis/ai?')) {
      analyses++
      const key = Object.keys(stored).find(key => key.startsWith('source-imports:'))
      assert.equal(stored[key][0].mediaId, 73)
      return Response.json({ code: 50300, message: '分析提交故障', data: null }, { status: 503 })
    }
    throw new Error('unexpected ' + url)
  }
  await import('../sidepanel.js?saved-before-analysis')
  await flush()
  element('video-url').value = 'https://example.com/video'
  element('goal').value = 'summarize'
  element('mode').value = 'GENERAL'
  await element('submit-btn').handlers.get('click')()
  assert.match(element('notice').textContent, /视频已保存，分析提交失败/)
  assert.equal(imports, 1)
  assert.equal(analyses, 1)
  assert.equal(element('import-review').hidden, false)
})

test('context conflict preserves the saved video and never starts an analysis stream', async () => {
  const elements = new Map()
  const element = id => { if (!elements.has(id)) elements.set(id, new Element()); return elements.get(id) }
  globalThis.document = { getElementById: element, createElement: () => new Element() }
  const stored = { authToken: 'session', sourceImportUser: { id: 7 } }
  globalThis.chrome = { storage: { local: {
    get: async key => ({ [key]: stored[key] }), set: async values => Object.assign(stored, values), remove: async key => { delete stored[key] }
  } }, tabs: { query: async () => [] } }
  let streamRequests = 0
  globalThis.fetch = async url => {
    if (url.includes('/media/upload-url')) return Response.json({ code: 0, message: 'ok', data: { id: 73 } })
    if (url.includes('/analysis/ai?')) return Response.json({
      code: 40900, message: '视频上下文不可用，请重新导入', data: { reason: 'SOURCE_CONTEXT_UNAVAILABLE' }
    }, { status: 409 })
    if (url.includes('/analysis/analysis-events')) {
      streamRequests++
      return new Response('unavailable', { status: 404 })
    }
    throw new Error('unexpected ' + url)
  }
  await import('../sidepanel.js?context-conflict')
  await flush()
  element('video-url').value = 'https://example.com/video'
  element('goal').value = 'summarize'
  element('mode').value = 'GENERAL'
  await element('submit-btn').handlers.get('click')()
  await flush()
  assert.equal(streamRequests, 0)
  assert.match(element('notice').textContent, /视频已保存，分析提交失败.*重新导入/)
  const key = Object.keys(stored).find(key => key.startsWith('source-imports:'))
  assert.equal(stored[key][0].mediaId, 73)
})

test('an unconfirmed dispatch reaches its deadline through a single status request', async t => {
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'], now: 1000 })
  const elements = new Map()
  const element = id => { if (!elements.has(id)) elements.set(id, new Element()); return elements.get(id) }
  globalThis.document = { getElementById: element, createElement: () => new Element() }
  const stored = { authToken: 'session', sourceImportUser: { id: 7 } }
  globalThis.chrome = {
    storage: { local: {
      get: async key => ({ [key]: stored[key] }), set: async values => Object.assign(stored, values)
    } },
    tabs: { query: async () => [] }
  }
  let postCount = 0
  let lookupCount = 0
  const pending = {
    state: 'QUEUED', stage: 'DISPATCH_PENDING', message: '派发待确认',
    dispatchDeadline: '1970-01-01T00:00:02Z', version: 1
  }
  globalThis.fetch = async url => {
    if (url.includes('/media/upload-url')) return Response.json({ code: 0, message: 'ok', data: { id: 73 } })
    if (url.includes('/analysis/ai?')) {
      postCount++
      return Response.json({
        code: 50000, message: '派发待确认',
        data: { reason: 'ANALYSIS_DISPATCH_UNKNOWN', dispatchDeadline: pending.dispatchDeadline }
      }, { status: 500 })
    }
    if (url.includes('/analysis/analysis-events')) return new Response(new ReadableStream({
      start(controller) {
        controller.enqueue(new TextEncoder().encode(`data: ${JSON.stringify(pending)}\n\n`.repeat(2)))
      }
    }))
    if (url.includes('/analysis/analysis-status')) {
      lookupCount++
      assert.equal(new URL(url).searchParams.get('mode'), 'LEARNING')
      assert.equal(new URL(url).searchParams.get('goal'), 'summarize')
      return Response.json({
        code: 0, message: 'ok', data: { state: 'FAILED', message: '派发待确认已过期', version: 2 }
      })
    }
    throw new Error('unexpected ' + url)
  }
  await import('../sidepanel.js?pending-deadline')
  await flush()
  element('video-url').value = 'https://example.com/video'
  element('goal').value = 'summarize'
  element('mode').value = 'LEARNING'
  await element('submit-btn').handlers.get('click')()
  await flush()
  assert.equal(element('top-status').textContent, '派发待确认')
  assert.equal(lookupCount, 0)
  t.mock.timers.tick(1000)
  await flush()
  assert.equal(lookupCount, 1)
  assert.equal(postCount, 1)
  assert.equal(element('result').textContent, '派发待确认已过期')
})

test('a waiting recovery scope is rechecked at its recovery deadline', async t => {
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'], now: 1000 })
  const elements = new Map()
  const element = id => { if (!elements.has(id)) elements.set(id, new Element()); return elements.get(id) }
  globalThis.document = { getElementById: element, createElement: () => new Element() }
  const stored = { authToken: 'session', sourceImportUser: { id: 7 } }
  globalThis.chrome = {
    storage: { local: {
      get: async key => ({ [key]: stored[key] }), set: async values => Object.assign(stored, values)
    } },
    tabs: { query: async () => [] }
  }
  let postCount = 0
  let lookupCount = 0
  let statusUrl = ''
  const waiting = {
    state: 'QUEUED', stage: 'RETRYING', message: '等待恢复，将自动接管',
    recoveryDeadline: '1970-01-01T00:00:01.500Z', version: 1
  }
  globalThis.fetch = async url => {
    if (url.includes('/media/upload-url')) return Response.json({ code: 0, message: 'ok', data: { id: 73 } })
    if (url.includes('/analysis/ai?')) {
      postCount++
      return Response.json({ code: 0, message: 'ok', data: null }, { status: 202 })
    }
    if (url.includes('/analysis/analysis-events')) return new Response(new ReadableStream({
      start(controller) {
        controller.enqueue(new TextEncoder().encode(`data: ${JSON.stringify(waiting)}\n\n`))
      }
    }))
    if (url.includes('/analysis/analysis-status')) {
      lookupCount++
      statusUrl = url
      return Response.json({
        code: 0, message: 'ok',
        data: { state: 'COMPLETED', result: '旧报告', reason: 'ANALYSIS_RECOVERY_EXPIRED', version: 2 }
      })
    }
    throw new Error('unexpected ' + url)
  }
  await import('../sidepanel.js?recovery-deadline')
  await flush()
  element('video-url').value = 'https://example.com/video'
  element('goal').value = 'summarize'
  element('mode').value = 'GENERAL'
  await element('submit-btn').handlers.get('click')()
  await flush()
  assert.equal(lookupCount, 0)
  t.mock.timers.tick(500)
  await flush()
  assert.equal(lookupCount, 1)
  assert.equal(postCount, 1)
  assert.equal(new URL(statusUrl).searchParams.get('goal'), 'summarize')
  assert.equal(new URL(statusUrl).searchParams.get('mode'), 'GENERAL')
})

test('a saved submission can be reopened in its original scope without importing, routing, or submitting again', async () => {
  const elements = new Map()
  const element = id => { if (!elements.has(id)) elements.set(id, new Element()); return elements.get(id) }
  globalThis.document = {
    getElementById: element,
    createElement: () => new Element(),
    createDocumentFragment: () => new Element(),
    createTextNode: text => ({ textContent: text })
  }
  const { API_BASE } = await import('../lib/config.js')
  const stored = {
    authToken: 'session', sourceImportUser: { id: 7 },
    [`source-imports:${encodeURIComponent(API_BASE)}:7`]: [{
      id: 'previous-submission', at: Date.now(), hint: 'example.com', state: 'SAVED', mediaId: 73,
      goal: '检查论据', mode: 'AUTO', resolvedMode: 'REVIEW', analysisSubmitted: true
    }]
  }
  globalThis.chrome = {
    storage: { local: {
      get: async key => ({ [key]: stored[key] }), set: async values => Object.assign(stored, values)
    } },
    tabs: { query: async () => [] }
  }
  const requests = []
  globalThis.fetch = async (url, options) => {
    const scope = new URL(url)
    requests.push([options.method, scope.pathname, scope.searchParams.get('mode'), scope.searchParams.get('goal')])
    const data = {
      '/media/list': [{ id: 73, filename: 'saved video' }],
      '/media/source': { sourceType: 'GENERIC' },
      '/analysis/analysis-status': { state: 'COMPLETED', result: '审查报告' }
    }[scope.pathname]
    assert.ok(data)
    return Response.json({ code: 0, message: 'ok', data })
  }
  await import('../sidepanel.js?open-saved-submission')
  await flush()
  const resumeClue = element('import-clues').children[0].children.find(child => child.textContent === '恢复原分析')
  await resumeClue.handlers.get('click')()
  assert.equal(element('top-status').textContent, '分析完成')
  assert.equal(requests.some(([method]) => method === 'POST'), false)
  assert.deepEqual(requests.at(-1).slice(1), ['/analysis/analysis-status', 'REVIEW', '检查论据'])
})

test('reopening after a lost AUTO submission response only reads the original scope', async () => {
  const elements = new Map()
  const element = id => { if (!elements.has(id)) elements.set(id, new Element()); return elements.get(id) }
  globalThis.document = { getElementById: element, createElement: () => new Element() }
  const stored = { authToken: 'session', sourceImportUser: { id: 7 } }
  globalThis.chrome = { storage: { local: {
    get: async key => ({ [key]: stored[key] }), set: async values => Object.assign(stored, values), remove: async key => { delete stored[key] }
  } }, tabs: { query: async () => [] } }
  let routes = 0
  const modes = []
  const lookups = []
  globalThis.fetch = async (url, options) => {
    if (url.includes('/media/upload-url')) return Response.json({ code: 0, message: 'ok', data: { id: 73 } })
    if (url.includes('/analysis/route')) return Response.json({ code: 0, message: 'ok', data: { mode: ++routes === 1 ? 'LEARNING' : 'REVIEW' } })
    if (url.includes('/analysis/ai?')) { modes.push(new URL(url).searchParams.get('mode')); throw new Error('lost analysis reply') }
    if (url.includes('/analysis/analysis-status')) {
      const scope = new URL(url).searchParams
      lookups.push([options.method || 'GET', scope.get('id'), scope.get('goal'), scope.get('mode')])
      return Response.json({ code: 0, message: 'ok', data: { state: 'FAILED', message: '原分析执行失败' } })
    }
    if (url.endsWith('/media/list')) return Response.json({ code: 0, message: 'ok', data: [{ id: 73, filename: 'saved.mp4' }] })
    if (url.includes('/media/source')) return Response.json({ code: 0, message: 'ok', data: { mediaId: 73, sourceType: 'YOUTUBE', adoptionState: 'UNFIXED' } })
    throw new Error('unexpected ' + url)
  }
  await import('../sidepanel.js?auto-mode-reopen')
  await flush()
  element('video-url').value = 'https://example.com/video'
  element('goal').value = 'summarize'
  element('mode').value = 'AUTO'
  await element('submit-btn').handlers.get('click')()
  await import('../sidepanel.js?auto-mode-reopen-second-view')
  await flush()
  const resumeClue = element('import-clues').children[0].children.find(child => child.textContent === '恢复原分析')
  await resumeClue.handlers.get('click')()
  assert.deepEqual(modes, ['LEARNING'])
  assert.deepEqual(lookups, [['GET', '73', 'summarize', 'LEARNING'], ['GET', '73', 'summarize', 'LEARNING']])
  assert.equal(element('result').textContent, '原分析执行失败')
  assert.equal(routes, 1)
})

for (const failAt of ['inspect', 'confirm']) test(`candidate access lost at ${failAt} stops reuse and analysis`, async () => {
  const elements = new Map()
  const element = id => { if (!elements.has(id)) elements.set(id, new Element()); return elements.get(id) }
  globalThis.document = { getElementById: element, createElement: () => new Element() }
  const stored = { authToken: 'session', sourceImportUser: { id: 7 } }
  globalThis.chrome = { storage: { local: {
    get: async key => ({ [key]: stored[key] }), set: async values => Object.assign(stored, values), remove: async key => { delete stored[key] }
  } }, tabs: { query: async () => [] } }
  let imports = 0, sources = 0, analyses = 0
  globalThis.fetch = async url => {
    if (url.includes('/media/upload-url')) { imports++; throw new Error('lost reply') }
    if (url.endsWith('/media/list')) return Response.json({ code: 0, message: 'ok', data: [{ id: 74, filename: 'candidate.mp4' }] })
    if (url.includes('/media/source')) {
      sources++
      return failAt === 'inspect' || sources > 1
        ? Response.json({ code: 40300, message: '无权读取候选' }, { status: 403 })
        : Response.json({ code: 0, message: 'ok', data: { mediaId: 74, sourceType: 'GENERIC', adoptionState: 'UNFIXED' } })
    }
    if (url.includes('/analysis/ai?')) analyses++
    throw new Error('unexpected ' + url)
  }
  await import(`../sidepanel.js?candidate-access=${failAt}`)
  await flush()
  element('video-url').value = 'https://example.com/video'
  element('goal').value = 'summarize'
  element('mode').value = 'GENERAL'
  await element('submit-btn').handlers.get('click')()
  await element('import-clues').children[0].children[1].handlers.get('click')()
  element('import-candidate').value = '74'
  await element('inspect-source').handlers.get('click')()
  if (failAt === 'confirm') await element('confirm-import').handlers.get('click')()
  assert.equal(element('confirm-import').disabled, true)
  assert.match(element('notice').textContent, /无权读取候选/)
  assert.equal(imports, 1)
  assert.equal(analyses, 0)
  const key = Object.keys(stored).find(key => key.startsWith('source-imports:'))
  assert.equal(stored[key][0].mediaId, null)
})

test('saved report remains readable with disabled timestamps when source cannot be verified', async () => {
  const elements = new Map()
  const element = id => { if (!elements.has(id)) elements.set(id, new Element()); return elements.get(id) }
  globalThis.document = { getElementById: element, createElement: () => new Element(),
    createDocumentFragment: () => new Element(), createTextNode: text => ({ textContent: text }) }
  const { API_BASE } = await import('../lib/config.js')
  const stored = { authToken: 'session', sourceImportUser: { id: 7 },
    [`source-imports:${encodeURIComponent(API_BASE)}:7`]: [{ id: 'saved-unavailable-source', at: Date.now(),
      state: 'SAVED', mediaId: 73, goal: '检查论据', mode: 'AUTO', resolvedMode: 'REVIEW', analysisSubmitted: true }] }
  let changeAccount
  globalThis.chrome = { storage: { local: {
    get: async key => ({ [key]: stored[key] }), set: async values => Object.assign(stored, values)
  }, onChanged: { addListener: listener => { changeAccount = listener } } }, tabs: { query: async () => [] } }
  const requests = []
  globalThis.fetch = async (url, options = {}) => {
    requests.push([options.method || 'GET', new URL(url).pathname])
    if (url.includes('/media/source')) return Response.json({ code: 50300, message: '来源暂不可读取' }, { status: 503 })
    if (url.includes('/analysis/analysis-status')) return Response.json({ code: 0, message: 'ok',
      data: { state: 'COMPLETED', result: '证据 [00:10]' } })
    throw new Error('unexpected request')
  }
  await import('../sidepanel.js?source-unverifiable-report-readable')
  await flush()
  const resume = element('import-clues').children[0].children.find(child => child.textContent === '恢复原分析')
  await resume.handlers.get('click')()
  assert.equal(element('top-status').textContent, '分析完成')
  const descendants = node => [node, ...(node.children || []).flatMap(descendants)]
  const timestamp = descendants(element('result')).find(node => node.className === 'timestamp')
  assert.ok(timestamp)
  assert.equal(timestamp.disabled, true)
  assert.equal(requests.some(([method]) => method === 'POST'), false)
  assert.doesNotThrow(() => changeAccount({ sourceImportUser: { oldValue: { id: 7 }, newValue: { id: 8 } } }, 'local'))
  assert.equal(element('login-view').hidden, false)
  assert.equal(element('result').children.length, 0)
})

test('a media-only clue can page through scopes and read a report even while source metadata is unavailable', async () => {
  const elements = new Map()
  const element = id => { if (!elements.has(id)) elements.set(id, new Element()); return elements.get(id) }
  globalThis.document = { getElementById: element, createElement: () => new Element(),
    createDocumentFragment: () => new Element(), createTextNode: text => ({ textContent: text }) }
  const { API_BASE } = await import('../lib/config.js')
  const stored = { authToken: 'session', sourceImportUser: { id: 7 },
    [`source-imports:${encodeURIComponent(API_BASE)}:7`]: [{ id: 'media-only', at: Date.now(), state: 'SAVED', mediaId: 73 }] }
  globalThis.chrome = { storage: { local: {
    get: async key => ({ [key]: stored[key] }), set: async values => Object.assign(stored, values)
  } }, tabs: { query: async () => [] } }
  const requests = []
  globalThis.fetch = async (url, options = {}) => {
    const parsed = new URL(url)
    requests.push([options.method || 'GET', parsed.pathname, parsed.searchParams.get('goal')])
    if (parsed.pathname === '/analysis/analysis-scopes') {
      const second = parsed.searchParams.get('page') === '2'
      return Response.json({ code: 0, message: 'ok', data: { items: [{
        goal: second ? '第二页目标' : '第一页目标', mode: 'REVIEW', state: 'COMPLETED', resultReadable: true
      }], hasMore: !second } })
    }
    if (parsed.pathname === '/media/source') return Response.json({ code: 50300, message: '来源暂不可读取' }, { status: 503 })
    if (parsed.pathname === '/analysis/analysis-status') return Response.json({ code: 0, message: 'ok', data: { state: 'COMPLETED', result: '第二页报告 [00:10]' } })
    throw new Error('unexpected request')
  }
  await import('../sidepanel.js?media-only-directory-paging')
  await flush()
  await element('import-clues').children[0].children[1].handlers.get('click')()
  assert.equal(element('scope-more').hidden, false)
  await element('scope-more').handlers.get('click')()
  element('import-candidate').value = 'REVIEW:第二页目标'
  await element('inspect-source').handlers.get('click')()
  assert.equal(element('confirm-import').disabled, false)
  await element('confirm-import').handlers.get('click')()
  assert.equal(element('top-status').textContent, '分析完成')
  assert.ok(requests.some(([method, resource, goal]) => resource === '/analysis/analysis-status' && goal === '第二页目标'))
  assert.equal(requests.some(([method]) => method === 'POST'), false)
})

test('a saved media without scopes can be explicitly analyzed and only replaces its clue after AUTO resolves', async () => {
  const elements = new Map()
  const element = id => { if (!elements.has(id)) elements.set(id, new Element()); return elements.get(id) }
  globalThis.document = { getElementById: element, createElement: () => new Element(),
    createDocumentFragment: () => new Element(), createTextNode: text => ({ textContent: text }) }
  const { API_BASE } = await import('../lib/config.js')
  const stored = { authToken: 'session', sourceImportUser: { id: 7 },
    [`source-imports:${encodeURIComponent(API_BASE)}:7`]: [{ id: 'saved-unsubmitted', at: Date.now(), state: 'SAVED', mediaId: 73,
      goal: '旧目标', mode: 'REVIEW', resolvedMode: 'REVIEW', analysisSubmitted: true }] }
  globalThis.chrome = { storage: { local: {
    get: async key => ({ [key]: stored[key] }), set: async values => Object.assign(stored, values)
  } }, tabs: { query: async () => [] } }
  const requests = []
  let resolveRoute
  const routing = new Promise(resolve => { resolveRoute = resolve })
  globalThis.fetch = async (url, options = {}) => {
    const parsed = new URL(url)
    requests.push([options.method || 'GET', parsed.pathname, parsed.searchParams.get('id')])
    if (parsed.pathname === '/analysis/analysis-scopes') return Response.json({ code: 0, message: 'ok', data: { items: [], hasMore: false } })
    if (parsed.pathname === '/media/source') return Response.json({ code: 0, message: 'ok', data: { sourceType: 'LOCAL' } })
    if (parsed.pathname === '/analysis/route') return routing
    if (parsed.pathname === '/analysis/ai') return new Response('', { status: 202 })
    if (parsed.pathname === '/analysis/analysis-events') return new Response('data: {"state":"FAILED","message":"fixture stop"}\n\n', { headers: { 'Content-Type': 'text/event-stream' } })
    throw new Error('unexpected request')
  }
  await import('../sidepanel.js?explicit-saved-unsubmitted')
  await flush()
  await element('import-clues').children[0].children[1].handlers.get('click')()
  assert.equal(element('start-saved').hidden, false)
  assert.equal(requests.some(([method]) => method === 'POST'), false)
  element('goal').value = '显式分析此已保存视频'
  element('mode').value = 'AUTO'
  const submission = element('start-saved').handlers.get('click')()
  await flush()
  const clueKey = `source-imports:${encodeURIComponent(API_BASE)}:7`
  assert.equal(stored[clueKey][0].goal, '旧目标')
  assert.equal(stored[clueKey][0].resolvedMode, 'REVIEW')
  resolveRoute(Response.json({ code: 0, message: 'ok', data: { mode: 'GENERAL' } }))
  await submission
  await flush()
  assert.deepEqual(requests.filter(([method]) => method === 'POST'), [['POST', '/analysis/route', null], ['POST', '/analysis/ai', '73']])
  assert.equal(stored[clueKey][0].goal, '显式分析此已保存视频')
  assert.equal(stored[clueKey][0].resolvedMode, 'GENERAL')
  assert.equal(requests.some(([, resource]) => resource === '/media/upload-url'), false)
})

test('a deleted media cleanup cannot restore the ready view after the account changes', async () => {
  const elements = new Map()
  const element = id => { if (!elements.has(id)) elements.set(id, new Element()); return elements.get(id) }
  globalThis.document = { getElementById: element, createElement: () => new Element() }
  const { API_BASE } = await import('../lib/config.js')
  const stored = { authToken: 'session', sourceImportUser: { id: 7 },
    [`source-imports:${encodeURIComponent(API_BASE)}:7`]: [{ id: 'deleted-media', at: Date.now(), state: 'SAVED', mediaId: 73,
      goal: '检查论据', mode: 'REVIEW', resolvedMode: 'REVIEW', analysisSubmitted: true }] }
  let changeAccount, releaseStorage, holdStorage = false
  const storageWait = new Promise(resolve => { releaseStorage = resolve })
  globalThis.chrome = { storage: { local: {
    get: async key => ({ [key]: stored[key] }),
    set: async values => { if (holdStorage) await storageWait; Object.assign(stored, values) },
    remove: async key => { delete stored[key] }
  }, onChanged: { addListener: listener => { changeAccount = listener } } }, tabs: { query: async () => [] } }
  globalThis.fetch = async () => Response.json({ code: 40400, message: '媒体已删除' }, { status: 404 })
  await import('../sidepanel.js?delete-cleanup-account-change')
  await flush()
  holdStorage = true
  const resume = element('import-clues').children[0].children.find(child => child.textContent === '恢复原分析')
  const restoring = resume.handlers.get('click')()
  await flush()
  changeAccount({ sourceImportUser: { oldValue: { id: 7 }, newValue: { id: 8 } } }, 'local')
  releaseStorage()
  await restoring
  assert.equal(element('login-view').hidden, false)
  assert.equal(element('ready-view').hidden, true)
})

function setupSession() {
  const elements = new Map()
  const element = id => { if (!elements.has(id)) elements.set(id, new Element()); return elements.get(id) }
  globalThis.document = { getElementById: element, createElement: () => new Element() }
  const stored = { authToken: 'active-token', sourceImportUser: { id: 7 } }
  globalThis.chrome = { storage: sessionStorageMock(stored), tabs: { query: async () => [] } }
  return { element, stored }
}

for (const phase of ['init', 'login']) test(`account switch during ${phase} prevents stale ready view`, async () => {
  const { element, stored } = setupSession()
  if (phase === 'login') delete stored.authToken
  const local = chrome.storage.local
  const read = local.get
  const started = Promise.withResolvers()
  const pending = Promise.withResolvers()
  local.get = async key => {
    const result = await read(key)
    if (key === 'sourceImportUser') {
      started.resolve()
      await pending.promise
    }
    return result
  }
  await import(`../sidepanel.js?account-switch=${phase}`)
  let login
  if (phase === 'login') {
    await flush()
    globalThis.fetch = async () => Response.json({ token: 'local', userInfo: { id: 7 } })
    element('login-username').value = 'test'
    element('login-password').value = 'test'
    login = element('login-form').handlers.get('submit')({ preventDefault() {} })
  }
  await started.promise
  assert.equal(element('notice').hidden, true)
  await local.set({ authToken: 'replacement', sourceImportUser: { id: 8 } })
  pending.resolve()
  await login
  await flush()
  assert.equal(element('login-view').hidden, false)
  assert.equal(element('ready-view').hidden, true)
  assert.match(element('notice').textContent, /账号会话已变化/)
})

async function openWithClues(name) {
  const { element, stored } = setupSession()
  const { API_BASE } = await import('../lib/config.js')
  const key = `source-imports:${encodeURIComponent(API_BASE)}:7`
  stored[key] = ['one', 'two'].map(id => ({ id, at: Date.now(), state: 'PENDING', hint: id }))
  await import(`../sidepanel.js?${name}`)
  await flush()
  const row = element('import-clues').children[0]
  return { element, stored, key, inspect: row.children[1].handlers.get('click'),
    dismiss: row.children.at(-1).handlers.get('click') }
}

test('review 401 outside logout still expires the session', async () => {
  const { element, stored, inspect } = await openWithClues('review-401')
  globalThis.fetch = async () => new Response('expired', { status: 401 })
  await inspect()
  assert.deepEqual(stored, {})
  assert.equal(element('login-view').hidden, false)
  assert.equal(element('notice').textContent, '登录已过期，请重新登录')
})

test('stale logout completion does not unlock a new login', async () => {
  const { element } = setupSession()
  const logout = Promise.withResolvers()
  const login = Promise.withResolvers()
  globalThis.fetch = url => url.endsWith('/user/logout') ? logout.promise : login.promise
  await import('../sidepanel.js?logout-lock')
  await flush()
  const leaving = element('logout-btn').handlers.get('click')()
  await chrome.storage.local.set({ authToken: 'replacement', sourceImportUser: { id: 8 } })
  assert.equal(element('logout-btn').disabled, false)
  element('login-username').value = 'test'
  element('login-password').value = 'test'
  const entering = element('login-form').handlers.get('submit')({ preventDefault() {} })
  logout.resolve(new Response(null, { status: 204 }))
  await leaving
  assert.equal(element('logout-btn').disabled, true)
  assert.equal(element('login-submit').disabled, true)
  login.resolve(Response.json({ token: 'local', userInfo: { id: 8 } }))
  await entering
  assert.equal(element('logout-btn').disabled, false)
  assert.equal(element('ready-view').hidden, false)
})

test('an in-flight review 401 cannot expire a session during logout', async () => {
  const { element, stored, inspect } = await openWithClues('logout-401')
  const review = Promise.withResolvers()
  const logout = Promise.withResolvers()
  globalThis.fetch = url => url.endsWith('/user/logout') ? logout.promise : review.promise
  const checking = inspect()
  await flush()
  const leaving = element('logout-btn').handlers.get('click')()
  review.resolve(new Response('expired', { status: 401 }))
  await checking
  assert.equal(element('notice').hidden, true, element('notice').textContent)
  assert.equal(element('logout-btn').disabled, true)
  logout.resolve(new Response(null, { status: 204 }))
  await leaving
  assert.deepEqual(stored, {})
  assert.equal(element('login-view').hidden, false)
  assert.equal(element('notice').hidden, true)
})

test('logout timeout aborts fetch and clears local session', async () => {
  const { element, stored } = setupSession()
  const originalTimeout = AbortSignal.timeout
  const controller = new AbortController()
  let timeoutMs
  let reason
  AbortSignal.timeout = ms => {
    timeoutMs = ms
    return controller.signal
  }
  try {
    globalThis.fetch = (_, { signal }) => new Promise((resolve, reject) => {
      signal.addEventListener('abort', () => {
        reason = signal.reason
        reject(reason)
      }, { once: true })
      queueMicrotask(() => controller.abort(
        new DOMException('The operation was aborted due to timeout', 'TimeoutError')))
    })
    await import('../sidepanel.js?logout-timeout')
    await flush()
    await element('logout-btn').handlers.get('click')()
  } finally {
    AbortSignal.timeout = originalTimeout
  }
  assert.equal(timeoutMs, 3000)
  assert.equal(reason.name, 'TimeoutError')
  assert.deepEqual(stored, {})
  assert.equal(element('login-view').hidden, false)
  assert.equal(element('notice').hidden, true)
  assert.equal(element('logout-btn').disabled, false)
  assert.equal(element('login-submit').disabled, false)
})

for (const step of ['remove', 'list']) test(`logout keeps clues hidden during dismiss ${step}`, async () => {
  const { element, dismiss, inspect, key } = await openWithClues('logout-dismiss-' + step)
  const pending = Promise.withResolvers()
  const started = Promise.withResolvers()
  const logout = Promise.withResolvers()
  const write = chrome.storage.local.set
  let writes = 0
  chrome.storage.local.set = async values => {
    if (key in values && ++writes === (step === 'remove' ? 1 : 2)) {
      started.resolve()
      await pending.promise
    }
    await write(values)
  }
  globalThis.fetch = () => logout.promise
  const removing = dismiss()
  await started.promise
  const leaving = element('logout-btn').handlers.get('click')()
  pending.resolve()
  await removing
  assert.equal(element('import-review').hidden, true)
  const inspecting = inspect()
  logout.resolve(new Response(null, { status: 204 }))
  await Promise.all([leaving, inspecting])
  assert.equal(element('login-view').hidden, false)
  assert.equal(element('candidate-review').hidden, true)
  assert.equal(element('import-clues').children.length, 0)
})

test('external logout during the initial token read invalidates the stale read', async () => {
  const { element } = setupSession()
  const read = chrome.storage.local.get
  const wait = Promise.withResolvers()
  chrome.storage.local.get = async key => {
    const result = await read(key)
    await wait.promise
    return result
  }
  await import('../sidepanel.js?initial-logout')
  await chrome.storage.local.remove(['authToken', 'sourceImportUser'])
  wait.resolve()
  await flush()
  assert.equal(element('login-view').hidden, false)
  assert.match(element('notice').textContent, /账号会话已变化/)
})

for (const external of [false, true]) test(`logout clears review DOM and allows login (external=${external})`, async () => {
  const { element, stored, key, inspect } = await openWithClues('relogin-' + external)
  globalThis.fetch = async () => Response.json([])
  await inspect()
  assert.equal(element('candidate-review').hidden, false)
  element('clue-warning').textContent = 'old'
  if (external) await chrome.storage.local.remove(['authToken', 'sourceImportUser'])
  else await element('logout-btn').handlers.get('click')()
  await flush()
  assert.equal(element('login-view').hidden, false)
  assert.equal(element('candidate-review').hidden, true)
  assert.equal(element('import-clues').children.length, 0)
  assert.equal(element('clue-warning').textContent, '')
  if (external) assert.match(element('notice').textContent, /账号会话已变化/)
  stored[key] = [{ id: 'new', at: Date.now(), state: 'PENDING' }]
  globalThis.fetch = async () => Response.json({ token: 'new', userInfo: { id: 7 } })
  element('login-username').value = 'test'
  element('login-password').value = 'test'
  await element('login-form').handlers.get('submit')({ preventDefault() {} })
  assert.equal(element('ready-view').hidden, false)
  assert.equal(element('notice').hidden, true)
  assert.equal(element('import-clues').children.length, 1)
})

test('logout revokes the backend session before clearing the local token', async () => {
  const { element, stored } = setupSession()
  const calls = []
  globalThis.fetch = async (url, options = {}) => {
    calls.push([options.method || 'GET', new URL(url).pathname, options.headers?.get?.('Authorization') ?? options.headers?.Authorization])
    return Response.json({ code: 0, message: 'ok', data: null })
  }
  await import('../sidepanel.js?logout-revokes-session')
  await flush()
  await element('logout-btn').handlers.get('click')()
  assert.equal(element('notice').hidden, true, element('notice').textContent)
  assert.deepEqual(calls, [['POST', '/user/logout', 'Bearer active-token']])
  assert.equal(stored.authToken, undefined)
  assert.equal(stored.sourceImportUser, undefined)
  assert.equal(element('logout-btn').disabled, false)
  assert.equal(element('login-submit').disabled, false)
  assert.equal(element('login-view').hidden, false)
})

for (const switchAccount of [false, true]) test(`logout ignores double clicks and protects a replacement session (switch=${switchAccount})`, async () => {
  const { element, stored } = setupSession()
  const pending = Promise.withResolvers()
  const calls = []
  globalThis.fetch = async (url, options) => {
    calls.push(options)
    return pending.promise
  }
  await import(`../sidepanel.js?logout-pending=${switchAccount}`)
  await flush()
  element('import-review').hidden = false
  const click = element('logout-btn').handlers.get('click')
  const first = click()
  const second = click()
  await flush()
  assert.equal(calls.length, 1)
  assert.ok(calls[0].signal instanceof AbortSignal)
  assert.equal(element('logout-btn').disabled, true)
  assert.equal(element('import-review').hidden, true)
  const replacement = { authToken: 'replacement', sourceImportUser: { id: 8 } }
  if (switchAccount) await chrome.storage.local.set(replacement)
  pending.resolve(new Response(null, { status: 204 }))
  await Promise.all([first, second])
  assert.deepEqual(stored, switchAccount ? replacement : {})
  assert.equal(element('notice').hidden, !switchAccount)
  if (switchAccount) assert.match(element('notice').textContent, /账号会话已变化/)
  assert.equal(element('login-view').hidden, false)
  assert.equal(element('logout-btn').disabled, false)
  assert.equal(element('login-submit').disabled, false)
})

test('logout still clears local session when /user/logout fails with a network error', async () => {
  const { element, stored } = setupSession()
  const calls = []
  globalThis.fetch = async (url, options = {}) => {
    calls.push([options.method || 'GET', new URL(url).pathname, options.headers?.get?.('Authorization') ?? options.headers?.Authorization])
    throw new TypeError('network down')
  }
  await import('../sidepanel.js?logout-network-error')
  await flush()
  await element('logout-btn').handlers.get('click')()
  assert.equal(element('notice').hidden, true)
  assert.deepEqual(calls, [['POST', '/user/logout', 'Bearer active-token']])
  assert.equal(stored.authToken, undefined)
  assert.equal(stored.sourceImportUser, undefined)
  assert.equal(element('logout-btn').disabled, false)
  assert.equal(element('login-submit').disabled, false)
  assert.equal(element('login-view').hidden, false)
})
