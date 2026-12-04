import assert from 'node:assert/strict'
import test, { beforeEach } from 'node:test'
import { clearAuthToken, setAuthToken } from './api.js'
import { downloadMediaAudio, saveMediaBlob } from './mediaDownload.js'

function deferred() {
  let resolve
  const promise = new Promise(done => { resolve = done })
  return { promise, resolve }
}

const item = { id: 7, filename: 'sample.mp4' }

beforeEach(() => {
  const storage = new Map()
  globalThis.localStorage = {
    getItem: key => storage.get(key) ?? null,
    setItem: (key, value) => storage.set(key, value),
    removeItem: key => storage.delete(key)
  }
  setAuthToken('original-session')
})

test('an obsolete audio response is cancelled without reading its blob', async () => {
  const response = deferred()
  let cancelled = false
  let reads = 0
  let downloads = 0
  const pending = downloadMediaAudio(item, {
    request: () => response.promise,
    saveBlob: () => { downloads += 1 }
  })
  clearAuthToken()
  setAuthToken('original-session')
  response.resolve({
    ok: true,
    body: new ReadableStream({ cancel() { cancelled = true } }),
    blob: async () => { reads += 1; return new Blob() }
  })
  assert.equal(await pending, false)
  assert.equal(cancelled, true)
  assert.equal(reads, 0)
  assert.equal(downloads, 0)
})

test('session, target media and cancellation are rechecked after reading audio', async () => {
  for (const invalidate of ['session', 'media', 'abort']) {
    const started = deferred()
    const body = deferred()
    const controller = new AbortController()
    let available = true
    let downloads = 0
    const pending = downloadMediaAudio(item, {
      signal: controller.signal,
      isAvailable: id => id === item.id && available,
      request: async () => ({ ok: true, blob: () => { started.resolve(); return body.promise } }),
      saveBlob: () => { downloads += 1 }
    })
    await started.promise
    if (invalidate === 'session') localStorage.setItem('authToken', 'another-tab-session')
    if (invalidate === 'media') available = false
    if (invalidate === 'abort') controller.abort()
    body.resolve(new Blob(['audio']))
    assert.equal(await pending, false)
    assert.equal(downloads, 0, `${invalidate} invalidated the download`)
  }
})

test('obsolete session errors are suppressed and current errors remain readable', async () => {
  const started = deferred()
  const body = deferred()
  const pending = downloadMediaAudio(item, {
    request: async () => ({ ok: false, text: () => { started.resolve(); return body.promise } })
  })
  await started.promise
  clearAuthToken()
  body.resolve('old session error')
  assert.equal(await pending, false)

  setAuthToken('new-session')
  await assert.rejects(downloadMediaAudio(item, {
    request: async () => ({ ok: false, text: async () => 'transcoding failed' })
  }), /transcoding failed/)
})

test('media changes do not replace the requested ID or filename', async () => {
  const requested = { ...item }
  const response = deferred()
  const blob = new Blob(['audio'])
  const downloads = []
  const controller = new AbortController()
  const pending = downloadMediaAudio(requested, {
    signal: controller.signal,
    request: (path, options) => {
      assert.equal(path, '/analysis/download?id=7')
      assert.equal(options.signal, controller.signal)
      return response.promise
    },
    saveBlob: (...args) => downloads.push(args)
  })
  Object.assign(requested, { id: 8, filename: 'another.mp4' })
  response.resolve({ ok: true, blob: async () => blob })
  assert.equal(await pending, true)
  assert.deepEqual(downloads, [[blob, 'sample.mp3']])
})

test('temporary download resources are released even if clicking fails', async t => {
  const previousDocument = globalThis.document
  const effects = []
  let failClick = false
  const anchor = {
    click() {
      effects.push(['click', this.href, this.download])
      if (failClick) throw new Error('click failed')
    },
    remove() { effects.push(['remove']) }
  }
  t.after(() => {
    if (previousDocument === undefined) delete globalThis.document
    else globalThis.document = previousDocument
  })
  globalThis.document = {
    createElement(tag) { assert.equal(tag, 'a'); return anchor },
    body: { appendChild(node) { assert.equal(node, anchor); effects.push(['append']) } }
  }
  t.mock.method(URL, 'createObjectURL', () => 'blob:test')
  t.mock.method(URL, 'revokeObjectURL', url => effects.push(['revoke', url]))
  for (const filename of ['report.md', 'report.txt']) {
    effects.length = 0
    if (failClick) assert.throws(() => saveMediaBlob(new Blob(), filename), /click failed/)
    else saveMediaBlob(new Blob(), filename)
    assert.deepEqual(effects, [['append'], ['click', 'blob:test', filename], ['remove']])
    await new Promise(resolve => setTimeout(resolve, 0))
    assert.deepEqual(effects.at(-1), ['revoke', 'blob:test'])
    failClick = true
  }
})
