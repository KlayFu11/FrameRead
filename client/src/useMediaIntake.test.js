import assert from 'node:assert/strict'
import test, { beforeEach } from 'node:test'
import { clearAuthToken, setAuthToken } from './api.js'
import { UploadAbortedError } from './chunkUpload.js'
import { useMediaIntake } from './useMediaIntake.js'

const target = new File(['video'], 'a.mp4', { lastModified: 1 })
const media = { id: 21, filename: target.name, status: 'COMPLETED' }
const source = 'https://example.com/a.mp4'
const deferred = () => {
  let resolve
  const promise = new Promise(done => { resolve = done })
  return { promise, resolve }
}

beforeEach(() => {
  const values = new Map()
  globalThis.localStorage = {
    getItem: key => values.get(key) ?? null,
    setItem: (key, value) => values.set(key, value),
    removeItem: key => values.delete(key)
  }
  setAuthToken('account-one')
})

function setup(options = {}) {
  const calls = []
  let selection = 'A'
  let navigationVersion = 0
  const select = id => {
    selection = id
    navigationVersion += 1
  }
  const journal = {
    add: async url => { calls.push(['journal:add', url]); return { id: 'clue' } },
    patch: async (id, update) => { calls.push(['journal:patch', id, update]); await options.patch?.(id, update) },
    remove: async id => { calls.push(['journal:remove', id]) }
  }
  const intake = useMediaIntake({
    userId: () => 1,
    showMessage: (message, error) => calls.push(['message', message, Boolean(error)]),
    requestLogin: () => assert.fail('already authenticated'),
    refreshMediaList: async (...args) => { calls.push(['refresh']); return options.refreshMediaList?.(...args) },
    getImportJournal: options.getImportJournal ?? (() => journal),
    refreshImportClues: async () => { calls.push(['clues']) },
    openMedia: item => { calls.push(['open', item]); select(item.id) },
    captureNavigation: () => {
      const version = navigationVersion
      return () => version === navigationVersion
    },
    request: async (...args) => {
      calls.push(['request', ...args])
      return options.request ? options.request(...args) : Response.json(media)
    },
    uploadChunks: options.uploadChunks ?? (async () => media)
  })
  return { ...intake, calls, select, selection: () => selection }
}

for (const kind of ['local', 'url']) {
  const start = intake => {
    if (kind === 'local') return intake.startUpload(target)
    intake.videoUrl.value = source
    return intake.handleUrlUpload()
  }

  test(`${kind}: saving refreshes the library and opens only the still-selected intake flow`, async () => {
    const intake = setup()
    await start(intake)
    assert.deepEqual(intake.calls.filter(([event]) => ['refresh', 'open'].includes(event)), [
      ['refresh'], ['open', media]
    ])
    assert.equal(intake.savedMedia.value, null)
    assert.equal(intake.uploading.value, false)
  })

  test(`${kind}: selection generation is checked after the list refresh even for A → B → A`, async () => {
    const refreshStarted = deferred()
    const refreshed = deferred()
    const intake = setup({ refreshMediaList: () => { refreshStarted.resolve(); return refreshed.promise } })
    const saving = start(intake)
    await refreshStarted.promise
    intake.select('B')
    intake.select('A')
    refreshed.resolve([media])
    await saving
    assert.equal(intake.selection(), 'A')
    assert.deepEqual(intake.savedMedia.value, media)
    intake.openSavedMedia()
    assert.equal(intake.selection(), media.id)
    assert.equal(intake.savedMedia.value, null)
    assert.equal(intake.calls.filter(([event]) => event === 'request').length, kind === 'url' ? 1 : 0)
  })
}

test('session change during import body reading invalidates the old response', async () => {
  const reading = deferred()
  const body = deferred()
  const intake = setup({ request: async () => ({ ok: true, json: () => { reading.resolve(); return body.promise } }) })
  intake.videoUrl.value = source
  const saving = intake.handleUrlUpload()
  await reading.promise
  const resumingRequest = intake.calls.find(([event]) => event === 'request')[2]
  assert.equal(resumingRequest.signal.aborted, false)
  clearAuthToken()
  intake.reset()
  setAuthToken('account-two')
  assert.equal(resumingRequest.signal.aborted, true)
  body.resolve(media)
  await saving
  assert.equal(intake.calls.some(([event]) => ['journal:patch', 'refresh', 'open'].includes(event)), false)
  assert.equal(intake.uploading.value, false)
  assert.equal(intake.savedMedia.value, null)
  assert.equal(intake.videoUrl.value, '')
})

test('deleting a saved target invalidates its pending open action without changing current selection', async () => {
  const result = deferred()
  const intake = setup({ uploadChunks: () => result.promise })
  const saving = intake.startUpload(target)
  intake.select('B')
  result.resolve(media)
  await saving
  assert.equal(intake.savedMedia.value.id, media.id)
  intake.discardMedia(String(media.id))
  intake.openSavedMedia()
  assert.equal(intake.selection(), 'B')
  assert.equal(intake.savedMedia.value, null)
})

test('cancel stops local upload and retains the same resumable file, with no automatic navigation', async () => {
  let attempts = 0
  const progressKey = 'upload:1:a.mp4:5:1'
  const intake = setup({
    uploadChunks: (file, onProgress, signal, userId) => {
      assert.equal(userId, 1)
      assert.equal(file, target)
      if (++attempts === 2) return Promise.resolve(media)
      localStorage.setItem(progressKey, 'original-upload-id')
      onProgress({ completedChunks: 1, totalChunks: 2, percent: 50 })
      return new Promise((_, reject) => signal.addEventListener('abort', () => reject(new UploadAbortedError()), { once: true }))
    }
  })
  const saving = intake.startUpload(target)
  intake.cancelUpload()
  await saving
  assert.equal(intake.resumableFile.value, target)
  assert.deepEqual(intake.resumableChunks.value, { done: 1, total: 2 })
  assert.equal(intake.uploading.value, false)
  assert.equal(intake.calls.some(([event]) => event === 'open'), false)
  await intake.resumeUpload()
  assert.equal(attempts, 2)
  assert.equal(intake.resumableFile.value, null)
  assert.equal(intake.selection(), media.id)
})

test('uncertain URL result leaves its clue for reconciliation without a second POST', async () => {
  const intake = setup({ request: async () => new Response('gateway disconnected', { status: 502 }) })
  intake.videoUrl.value = source
  await intake.handleUrlUpload()
  assert.equal(intake.calls.filter(([event]) => event === 'request').length, 1)
  assert.equal(intake.calls.some(([event]) => ['journal:remove', 'journal:patch', 'open'].includes(event)), false)
  assert.match(intake.calls.at(-1)[1], /结果待核对/)
  assert.equal(intake.uploading.value, false)
})

test('a late local save cannot repopulate a new account session after reset', async () => {
  const result = deferred()
  let uploadSignal
  const intake = setup({ uploadChunks: (_file, _progress, signal) => {
    uploadSignal = signal
    return result.promise
  } })
  const saving = intake.startUpload(target)
  clearAuthToken()
  intake.reset()
  setAuthToken('account-two')
  result.resolve(media)
  await saving
  assert.equal(uploadSignal.aborted, true)
  assert.equal(intake.uploading.value, false)
  assert.equal(intake.savedMedia.value, null)
  assert.equal(intake.calls.some(([event]) => ['refresh', 'open', 'message'].includes(event)), false)
})

test('deletion while the library refresh is pending prevents a saved target from reopening', async () => {
  const started = deferred()
  const refreshed = deferred()
  const intake = setup({ refreshMediaList: () => { started.resolve(); return refreshed.promise } })
  const saving = intake.startUpload(target)
  await started.promise
  intake.discardMedia(media.id)
  refreshed.resolve([])
  await saving
  assert.equal(intake.savedMedia.value, null)
  assert.equal(intake.calls.some(([event]) => event === 'open'), false)
  assert.equal(intake.uploading.value, false)
})

for (const timing of ['before-body', 'during-patch']) {
  test(`URL save removes its clue when deletion happens ${timing}`, async () => {
    const started = deferred()
    const release = deferred()
    const intake = setup({
      request: async () => ({ ok: true, json: async () => {
        if (timing === 'before-body') { started.resolve(); await release.promise }
        return media
      } }),
      patch: async () => { if (timing === 'during-patch') { started.resolve(); await release.promise } }
    })
    intake.videoUrl.value = source
    const saving = intake.handleUrlUpload()
    await started.promise
    intake.discardMedia(media.id)
    release.resolve()
    await saving
    assert.deepEqual(intake.calls.filter(([event]) => event === 'journal:remove'), [['journal:remove', 'clue']])
    assert.equal(intake.calls.some(([event]) => ['refresh', 'open'].includes(event)), false)
    assert.equal(intake.savedMedia.value, null)
    assert.equal(intake.uploading.value, false)
  })
}
