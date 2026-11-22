import test from 'node:test'
import assert from 'node:assert/strict'
import { createImportJournal, safeSourceHint, sourceErrorText, needsImportReconciliation } from '../lib/sourceImport.js'

test('journal persists only safe clues scoped to backend and trusted account', async () => {
  const data = new Map()
  const storage = { get: async key => data.get(key), set: async (key, value) => data.set(key, value), remove: async key => data.delete(key) }
  const journal = createImportJournal(storage, 'http://backend', 7, () => 100)
  const row = await journal.add('https://user:secret@example.com/private/token?signature=secret', { goal: 'summarize', mode: 'AUTO' })
  assert.equal(row.hint, 'example.com')
  assert.equal(JSON.stringify([...data.values()]).includes('secret'), false)
  assert.equal((await createImportJournal(storage, 'http://backend', 8).list()).records.length, 0)
  await journal.patch(row.id, { mediaId: 12, state: 'SAVED', url: 'secret' })
  assert.equal((await journal.list()).records[0].mediaId, 12)
  assert.equal(JSON.stringify([...data.values()]).includes('secret'), false)
  await journal.clear()
  assert.equal((await journal.list()).records.length, 0)
})

test('journal bounds lifetime and count; legacy account never writes storage', async () => {
  let now = 1
  const data = new Map()
  const storage = { get: async key => data.get(key), set: async (key, value) => data.set(key, value), remove: async key => data.delete(key) }
  const journal = createImportJournal(storage, 'backend', 9, () => now++)
  for (let i = 0; i < 11; i++) await journal.add('https://example.com/' + i)
  assert.equal((await journal.list()).records.length, 10)
  assert.equal((await journal.list()).discarded, true)
  now = 172_800_000
  const expired = await journal.list()
  assert.equal(expired.records.length, 0)
  assert.equal(expired.discarded, true)
  const legacy = createImportJournal(storage, 'backend', null)
  await legacy.add('https://example.com/sensitive')
  assert.equal((await legacy.list()).records.length, 1)
  assert.equal(data.size, 1)
})

test('safe hints never retain signed input; known stage errors differ from uncertain persistence', () => {
  assert.equal(safeSourceHint('https://youtube.com/watch?v=abcdefghijk&signature=secret'), 'youtube:abcdefghijk')
  assert.equal(safeSourceHint('https://www.bilibili.com/video/BV1234567890?p=2&token=secret'), 'bilibili:BV1234567890:p2')
  assert.equal(safeSourceHint('https://www.bilibili.com/zh-Hans/video/BV1234567890/?p=2&token=secret'), 'bilibili:BV1234567890:p2')
  assert.equal(needsImportReconciliation({ status: 503, reason: 'SOURCE_FETCH_UNAVAILABLE' }), false)
  assert.equal(needsImportReconciliation({ status: 503, reason: 'SOURCE_PERSISTENCE_FAILED' }), true)
  assert.equal(needsImportReconciliation(new Error('lost response')), true)
  assert.match(sourceErrorText({ stage: 'DOWNLOAD', reason: 'SOURCE_TIMEOUT', message: '获取超时' }), /下载.*获取超时/)
})

test('storage failure retains new clues in session memory and reports the loss', async () => {
  const journal = createImportJournal({ get: async () => [], set: async () => { throw new Error('quota') }, remove: async () => {} }, 'backend', 7)
  const clue = await journal.add('https://example.com/private?token=secret')
  const result = await journal.list()
  assert.equal(result.records[0].id, clue.id)
  assert.equal(result.sessionOnly, true)
  assert.equal(result.discarded, true)
  await journal.patch(clue.id, { mediaId: 9, state: 'SAVED' })
  assert.equal((await journal.list()).records[0].mediaId, 9)
})

test('reading clues and adding a clue concurrently cannot erase the new record', async () => {
  let rows = []
  const storage = { get: async () => rows, set: async (_, value) => { rows = value }, remove: async () => { rows = [] } }
  const journal = createImportJournal(storage, 'backend', 7)
  await Promise.all([journal.list(), journal.add('https://example.com/video')])
  assert.equal((await journal.list()).records.length, 1)
})

test('two journal instances cannot overwrite a successful save when another import is rejected', async () => {
  let rows = []
  const storage = { get: async () => structuredClone(rows), set: async (_, value) => { rows = structuredClone(value) }, remove: async () => { rows = [] } }
  const first = createImportJournal(storage, 'shared-backend', 7)
  const second = createImportJournal(storage, 'shared-backend', 7)
  const [saved, rejected] = await Promise.all([first.add('https://example.com/one'), second.add('https://example.com/two')])
  await second.remove(rejected.id)
  await first.patch(saved.id, { mediaId: 71, state: 'SAVED', resolvedMode: 'LEARNING' })
  const records = (await first.list()).records
  assert.equal(records.length, 1)
  assert.equal(records[0].mediaId, 71)
  assert.equal(records[0].resolvedMode, 'LEARNING')
})
