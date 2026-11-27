import assert from 'node:assert/strict'
import { mkdtemp, rm, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import test from 'node:test'
import { validateEvaluation } from '../acceptance/evaluation.mjs'

const names = ['语音与画面互补', '冲突保留不确定性']
const artifact = name => ({ name, success: true, failureClass: null, keywordCoverage: 0.8,
  metrics: { structuredValid: true, claimEvidenceSupportRate: 0.8, criticPassed: true } })

async function fixture(t, artifacts) {
  const directory = await mkdtemp(join(tmpdir(), 'frameread-evaluation-'))
  t.after(() => rm(directory, { recursive: true, force: true }))
  for (let index = 0; index < artifacts.length; index++) {
    await writeFile(join(directory, `${String(index + 1).padStart(2, '0')}.json`),
      JSON.stringify(artifacts[index]), 'utf8')
  }
  return directory
}

test('核对每例与原阈值并保留 Critic 警告', async t => {
  const first = artifact(names[0])
  first.metrics.criticPassed = false
  const directory = await fixture(t, [first, artifact(names[1])])
  const result = await validateEvaluation(directory, names)
  assert.equal(result.passed, true)
  assert.equal(result.executed, 2)
  assert.deepEqual(result.criticWarnings, [names[0]])
})

test('进程退出成功不能掩盖缺例、异常、重复或低于评分门槛', async t => {
  const lowScore = artifact(names[0])
  lowScore.metrics.claimEvidenceSupportRate = 0.79
  const failed = artifact(names[0])
  failed.failureClass = 'java.lang.IllegalStateException'
  for (const artifacts of [[artifact(names[0])], [lowScore, artifact(names[1])],
    [failed, artifact(names[1])], [artifact(names[0]), artifact(names[0])],
    [artifact(names[0]), artifact(names[1]), artifact('unexpected')]]) {
    const directory = await fixture(t, artifacts)
    const result = await validateEvaluation(directory, names)
    assert.equal(result.passed, false)
    assert.ok(result.errors.length > 0)
  }
})
