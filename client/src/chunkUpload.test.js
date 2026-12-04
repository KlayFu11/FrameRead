import assert from 'node:assert/strict'
import test, { beforeEach } from 'node:test'
import { hasUploadProgress, uploadVideoInChunks, validateVideoFile } from './chunkUpload.js'

const file = new File([new Uint8Array(8)], 'sample.mp4', { lastModified: 7 })
const json = data => Response.json({ code: 0, message: 'success', data })

beforeEach(() => {
  const storage = new Map()
  globalThis.localStorage = {
    getItem: key => storage.get(key) ?? null,
    setItem: (key, value) => storage.set(key, value),
    removeItem: key => storage.delete(key)
  }
})

test('a lost merge response resumes directly to completion without uploading again', async () => {
  let initialized = 0
  let chunks = 0
  let completions = 0
  globalThis.fetch = async url => {
    if (url.startsWith('/media/init-upload')) { initialized += 1; return json('upload-id') }
    if (url.startsWith('/media/upload-status')) return json([0])
    if (url === '/media/upload-chunk') { chunks += 1; return json(null) }
    if (url.startsWith('/media/complete-upload')) {
      if (++completions === 1) throw new TypeError('connection lost after merge')
      return json({ id: 42, filename: file.name })
    }
    throw new Error(`unexpected request ${url}`)
  }
  await assert.rejects(uploadVideoInChunks(file, () => {}, undefined, 7))
  assert.equal(hasUploadProgress(file, 7), true)
  assert.equal(hasUploadProgress(file, 8), false)
  const result = await uploadVideoInChunks(file, () => {}, undefined, 7)
  assert.equal(result.id, 42)
  assert.equal(initialized, 1)
  assert.equal(chunks, 1)
  assert.equal(completions, 2)
  assert.equal(hasUploadProgress(file, 7), false)
})

test('a temporary status failure preserves resumable chunks', async () => {
  localStorage.setItem(`upload:7:${file.name}:${file.size}:${file.lastModified}`, 'upload-id')
  const requests = []
  globalThis.fetch = async url => {
    requests.push(url)
    return new Response('temporarily unavailable', { status: 503 })
  }
  await assert.rejects(uploadVideoInChunks(file, () => {}, undefined, 7), /temporarily unavailable/)
  assert.equal(hasUploadProgress(file, 7), true)
  assert.equal(requests.length, 1)
  assert.ok(requests[0].startsWith('/media/upload-status'))
})

test('completed status with no indexes retrieves the same media without init or chunk writes', async () => {
  localStorage.setItem(`upload:7:${file.name}:${file.size}:${file.lastModified}`, 'completed-upload')
  const requests = []
  globalThis.fetch = async url => {
    requests.push(url)
    if (url.startsWith('/media/upload-status')) {
      return Response.json({ code: 0, message: 'success', data: [] }, {
        headers: { 'X-Upload-State': 'COMPLETED' }
      })
    }
    if (url === '/media/complete-upload?uploadId=completed-upload') return json({ id: 42 })
    return new Response('unexpected write', { status: 400 })
  }
  assert.equal((await uploadVideoInChunks(file, () => {}, undefined, 7)).id, 42)
  assert.deepEqual(requests, [
    '/media/upload-status?uploadId=completed-upload',
    '/media/complete-upload?uploadId=completed-upload'
  ])
  assert.equal(hasUploadProgress(file, 7), false)
})

test('only the unavailable business code replaces scoped progress, regardless of message wording', async () => {
  const key = `upload:7:${file.name}:${file.size}:${file.lastModified}`
  localStorage.setItem(key, 'closed-upload')
  const requests = []
  globalThis.fetch = async url => {
    requests.push(url)
    if (url.startsWith('/media/upload-status')) {
      return Response.json({ code: 40002, message: '会话已关闭', data: null }, { status: 400 })
    }
    if (url.startsWith('/media/init-upload')) return json('new-upload')
    if (url === '/media/upload-chunk') return json(null)
    if (url === '/media/complete-upload?uploadId=new-upload') return json({ id: 43 })
    throw new Error(`unexpected request ${url}`)
  }
  assert.equal((await uploadVideoInChunks(file, () => {}, undefined, 7)).id, 43)
  assert.equal(requests.filter(url => url.startsWith('/media/init-upload')).length, 1)
})

test('invalid, forbidden, deleted and temporary status errors retain scoped progress without initializing', async () => {
  const key = `upload:7:${file.name}:${file.size}:${file.lastModified}`
  for (const [status, code] of [[400, 40000], [401, 40100], [403, 40300], [404, 40400], [429, 42900], [503, 50000]]) {
    localStorage.setItem(key, 'existing-upload')
    const requests = []
    globalThis.fetch = async url => {
      requests.push(url)
      return Response.json({ code, message: 'invalid uploadId does not exist or has expired', data: null }, { status })
    }
    await assert.rejects(uploadVideoInChunks(file, () => {}, undefined, 7), error =>
      error.status === status && error.code === code)
    assert.deepEqual(requests, ['/media/upload-status?uploadId=existing-upload'])
    assert.equal(localStorage.getItem(key), 'existing-upload')
  }
})

test('busy chunk responses retry with the same upload id before completion', async () => {
  localStorage.setItem(`upload:7:${file.name}:${file.size}:${file.lastModified}`, 'busy-upload')
  let chunks = 0
  globalThis.fetch = async (url, options) => {
    if (url.startsWith('/media/upload-status')) return json([])
    if (url === '/media/upload-chunk') {
      assert.equal(options.body.get('uploadId'), 'busy-upload')
      chunks += 1
      return chunks === 1
        ? Response.json({ code: 40901, message: 'busy', data: null }, { status: 409 })
        : json(null)
    }
    if (url === '/media/complete-upload?uploadId=busy-upload') return json({ id: 42 })
    throw new Error(`unexpected request ${url}`)
  }
  assert.equal((await uploadVideoInChunks(file, () => {}, undefined, 7)).id, 42)
  assert.equal(chunks, 2)
})

test('a chunk content conflict fails once and preserves its code and resume credential', async () => {
  localStorage.setItem(`upload:7:${file.name}:${file.size}:${file.lastModified}`, 'conflict-upload')
  let chunks = 0
  globalThis.fetch = async url => {
    if (url.startsWith('/media/upload-status')) return json([])
    if (url === '/media/upload-chunk') {
      chunks += 1
      return Response.json({ code: 40902, message: 'different content', data: null }, { status: 409 })
    }
    throw new Error(`unexpected request ${url}`)
  }
  await assert.rejects(uploadVideoInChunks(file, () => {}, undefined, 7), error =>
    error.code === 40902 && error.status === 409 && /different content/.test(error.message))
  assert.equal(chunks, 1)
  assert.equal(hasUploadProgress(file, 7), true)
})

test('busy completion retries without uploading again and returns the original media', async () => {
  localStorage.setItem(`upload:7:${file.name}:${file.size}:${file.lastModified}`, 'merging-upload')
  let completions = 0
  globalThis.fetch = async url => {
    if (url.startsWith('/media/upload-status')) return json([0])
    if (url === '/media/complete-upload?uploadId=merging-upload') {
      completions += 1
      return completions === 1
        ? Response.json({ code: 40901, message: 'merge in progress', data: null }, { status: 409 })
        : json({ id: 42 })
    }
    return new Response('unexpected write', { status: 400 })
  }
  assert.equal((await uploadVideoInChunks(file, () => {}, undefined, 7)).id, 42)
  assert.equal(completions, 2)
  assert.equal(hasUploadProgress(file, 7), false)
})

test('busy chunk and completion retries are bounded and retain the same resume credential', async () => {
  for (const phase of ['chunk', 'complete']) {
    const key = `upload:7:${file.name}:${file.size}:${file.lastModified}`
    localStorage.setItem(key, 'busy-upload')
    let attempts = 0
    const progress = []
    globalThis.fetch = async (url, options) => {
      if (url.startsWith('/media/upload-status')) return json(phase === 'chunk' ? [] : [0])
      const expected = phase === 'chunk' ? '/media/upload-chunk' : '/media/complete-upload?uploadId=busy-upload'
      assert.equal(url, expected)
      if (phase === 'chunk') assert.equal(options.body.get('uploadId'), 'busy-upload')
      attempts += 1
      return Response.json({ code: 40901, message: 'still busy', data: null }, { status: 409 })
    }
    await assert.rejects(uploadVideoInChunks(file, update => progress.push(update), undefined, 7), error =>
      error.code === 40901 && error.status === 409)
    assert.equal(attempts, 4)
    assert.equal(localStorage.getItem(key), 'busy-upload')
    assert.deepEqual(progress.filter(update => update.retryingCount).map(update => update.retryAttempt), [1, 2, 3])
  }
})

test('cancelling completion backoff stops retries and retains the credential', async () => {
  localStorage.setItem(`upload:7:${file.name}:${file.size}:${file.lastModified}`, 'busy-upload')
  const controller = new AbortController()
  let completions = 0
  globalThis.fetch = async url => {
    if (url.startsWith('/media/upload-status')) return json([0])
    assert.equal(url, '/media/complete-upload?uploadId=busy-upload')
    completions += 1
    return Response.json({ code: 40901, message: 'busy', data: null }, { status: 409 })
  }
  await assert.rejects(uploadVideoInChunks(file, update => {
    if (update.retryingCount) controller.abort()
  }, controller.signal, 7), error => error.aborted === true)
  assert.equal(completions, 1)
  assert.equal(hasUploadProgress(file, 7), true)
})

test('initialization errors preserve HTTP status and business code', async () => {
  globalThis.fetch = async url => {
    assert.ok(url.startsWith('/media/init-upload'))
    return Response.json({ code: 42900, message: 'try later', data: null }, { status: 429 })
  }
  await assert.rejects(uploadVideoInChunks(file, () => {}, undefined, 7), error =>
    error.status === 429 && error.code === 42900)
})

test('server extension limits apply even if a browser reports a video MIME type', () => {
  assert.match(validateVideoFile(new File(['x'], 'unsupported.wmv', { type: 'video/x-ms-wmv' })), /仅支持/)
  assert.equal(validateVideoFile(new File(['x'], 'SUPPORTED.MP4')), '')
  assert.match(validateVideoFile(new File([], 'empty.mp4')), /大小为 0/)
})

test('legacy progress is migrated only after ownership is verified', async () => {
  const legacyKey = `upload:${file.name}:${file.size}:${file.lastModified}`
  localStorage.setItem(legacyKey, 'legacy-upload')
  globalThis.fetch = async url => {
    if (url.startsWith('/media/upload-status')) return json([0])
    if (url.startsWith('/media/complete-upload')) return new Response('retry later', { status: 503 })
    throw new Error('must not upload again')
  }
  await assert.rejects(uploadVideoInChunks(file, () => {}, undefined, 7), /retry later/)
  assert.equal(localStorage.getItem(legacyKey), null)
  assert.equal(hasUploadProgress(file, 7), true)
  assert.equal(hasUploadProgress(file, 8), false)
})

test('another account can start a new upload without destroying legacy progress', async () => {
  const legacyKey = `upload:${file.name}:${file.size}:${file.lastModified}`
  localStorage.setItem(legacyKey, 'legacy-upload')
  globalThis.fetch = async url => {
    if (url.startsWith('/media/upload-status')) return new Response('forbidden', { status: 403 })
    if (url.startsWith('/media/init-upload')) return json('new-upload')
    if (url === '/media/upload-chunk') return json(null)
    if (url.startsWith('/media/complete-upload')) return json({ id: 42 })
    throw new Error(`unexpected request ${url}`)
  }
  assert.equal((await uploadVideoInChunks(file, () => {}, undefined, 8)).id, 42)
  assert.equal(localStorage.getItem(legacyKey), 'legacy-upload')
})

test('failed storage migration preserves the legacy receipt for another retry', async () => {
  const legacyKey = `upload:${file.name}:${file.size}:${file.lastModified}`
  localStorage.setItem(legacyKey, 'legacy-upload')
  localStorage.setItem = () => { throw new DOMException('Storage full', 'QuotaExceededError') }
  globalThis.fetch = async url => {
    if (url.startsWith('/media/upload-status')) return json([0])
    if (url.startsWith('/media/complete-upload')) return new Response('retry later', { status: 503 })
    throw new Error('must not upload again')
  }
  await assert.rejects(uploadVideoInChunks(file, () => {}, undefined, 7), /retry later/)
  assert.equal(localStorage.getItem(legacyKey), 'legacy-upload')
})

test('cancelling while merging is reported as cancellation and retains progress', async () => {
  const controller = new AbortController()
  globalThis.fetch = async url => {
    if (url.startsWith('/media/init-upload')) return json('upload-id')
    if (url === '/media/upload-chunk') return json(null)
    if (url.startsWith('/media/complete-upload')) {
      controller.abort()
      throw new DOMException('cancelled', 'AbortError')
    }
    throw new Error(`unexpected request ${url}`)
  }
  await assert.rejects(uploadVideoInChunks(file, () => {}, controller.signal, 7), error => error.aborted === true)
  assert.equal(hasUploadProgress(file, 7), true)
})
