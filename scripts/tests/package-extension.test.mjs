import assert from 'node:assert/strict'
import { mkdtemp, readFile, rm, stat, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import test from 'node:test'
import { packageExtension } from '../package-extension.mjs'

const source = resolve(import.meta.dirname, '../../extension')

test('专用扩展的 API 与权限一致且保留源码开发配置', async t => {
  const directory = await mkdtemp(join(tmpdir(), 'frameread-extension-'))
  t.after(() => rm(directory, { recursive: true, force: true }))
  const original = await readFile(join(source, 'lib/config.js'), 'utf8')
  const destination = join(directory, 'extension')
  await packageExtension({ source, destination, apiBase: 'http://127.0.0.1:19190' })
  const manifest = JSON.parse(await readFile(join(destination, 'manifest.json'), 'utf8'))
  assert.deepEqual(manifest.host_permissions, ['http://127.0.0.1:19190/*'])
  assert.equal(await readFile(join(destination, 'lib/config.js'), 'utf8'),
    "export const API_BASE = 'http://127.0.0.1:19190'\n")
  assert.equal(await readFile(join(source, 'lib/config.js'), 'utf8'), original)
  await stat(join(destination, manifest.background.service_worker))
  await stat(join(destination, manifest.side_panel.default_path))
})

test('拒绝非回环地址、凭证、路径及复用既存输出目录', async t => {
  const directory = await mkdtemp(join(tmpdir(), 'frameread-extension-'))
  t.after(() => rm(directory, { recursive: true, force: true }))
  for (const apiBase of ['https://example.com', 'http://user:secret@127.0.0.1:19190',
    'http://127.0.0.1:19190/api', 'http://127.0.0.1:19190/?a=b']) {
    await assert.rejects(packageExtension({ source, destination: join(directory, 'unused'), apiBase }))
  }
  await writeFile(join(directory, 'keep.txt'), 'keep')
  await assert.rejects(packageExtension({ source, destination: directory, apiBase: 'http://127.0.0.1:19190' }))
  assert.equal(await readFile(join(directory, 'keep.txt'), 'utf8'), 'keep')
  await assert.rejects(packageExtension({ source, destination: source, apiBase: 'http://127.0.0.1:19190' }))
})
