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

test('401 during import or automatic routing keeps the login view and stops submission', async () => {
  for (const failAt of ['upload', 'route']) {
    const elements = new Map()
    const element = id => {
      if (!elements.has(id)) elements.set(id, new Element())
      return elements.get(id)
    }
    globalThis.document = { getElementById: element, createElement: () => new Element() }
    let token = 'expired-token'
    globalThis.chrome = {
      storage: { local: {
        get: async () => ({ authToken: token }),
        set: async values => { token = values.authToken },
        remove: async () => { token = null }
      } },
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
    assert.equal(token, null)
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

test('reopening a saved AUTO import reuses the actual analysis mode without routing again', async () => {
  const elements = new Map()
  const element = id => { if (!elements.has(id)) elements.set(id, new Element()); return elements.get(id) }
  globalThis.document = { getElementById: element, createElement: () => new Element() }
  const stored = { authToken: 'session', sourceImportUser: { id: 7 } }
  globalThis.chrome = { storage: { local: {
    get: async key => ({ [key]: stored[key] }), set: async values => Object.assign(stored, values), remove: async key => { delete stored[key] }
  } }, tabs: { query: async () => [] } }
  let routes = 0
  const modes = []
  globalThis.fetch = async url => {
    if (url.includes('/media/upload-url')) return Response.json({ code: 0, message: 'ok', data: { id: 73 } })
    if (url.includes('/analysis/route')) return Response.json({ code: 0, message: 'ok', data: { mode: ++routes === 1 ? 'LEARNING' : 'REVIEW' } })
    if (url.includes('/analysis/ai?')) { modes.push(new URL(url).searchParams.get('mode')); throw new Error('lost analysis reply') }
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
  await element('import-clues').children[0].children[1].handlers.get('click')()
  element('import-candidate').value = '73'
  await element('inspect-source').handlers.get('click')()
  await element('confirm-import').handlers.get('click')()
  assert.deepEqual(modes, ['LEARNING', 'LEARNING'])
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
