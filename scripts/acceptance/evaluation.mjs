import { readFile, readdir } from 'node:fs/promises'
import { resolve } from 'node:path'
import { pathToFileURL } from 'node:url'

export async function validateEvaluation(directory, expectedNames) {
  if (!expectedNames.length || new Set(expectedNames).size !== expectedNames.length) {
    throw new Error('Expected task names must be nonempty and unique')
  }
  const expectedFiles = expectedNames.map((_, index) => `${String(index + 1).padStart(2, '0')}.json`)
  const files = (await readdir(directory)).filter(name => /^\d+\.json$/.test(name)).sort()
  const errors = []
  const criticWarnings = []
  if (JSON.stringify(files) !== JSON.stringify([...expectedFiles].sort())) {
    errors.push('Evaluation artifact set does not match the golden task count')
  }
  let executed = 0
  for (let index = 0; index < expectedFiles.length; index++) {
    if (!files.includes(expectedFiles[index])) continue
    let artifact
    try {
      artifact = JSON.parse(await readFile(resolve(directory, expectedFiles[index]), 'utf8'))
    } catch {
      errors.push(`${expectedFiles[index]}: unreadable evaluation artifact`)
      continue
    }
    executed++
    const metrics = artifact?.metrics
    const scoreValid = score => typeof score === 'number' && Number.isFinite(score) && score >= 0.8 && score <= 1
    if (artifact?.name !== expectedNames[index] || artifact?.success !== true ||
        artifact?.failureClass !== null || metrics?.structuredValid !== true ||
        !scoreValid(metrics?.claimEvidenceSupportRate) || !scoreValid(artifact?.keywordCoverage) ||
        typeof metrics?.criticPassed !== 'boolean') {
      errors.push(`${expectedFiles[index]}: task identity, outcome or original scoring threshold failed`)
    }
    if (metrics?.criticPassed === false) criticWarnings.push(expectedNames[index])
  }
  return { passed: errors.length === 0, expected: expectedNames.length, executed, criticWarnings, errors }
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  const [directory] = process.argv.slice(2)
  if (!directory) {
    console.error('Usage: node scripts/acceptance/evaluation.mjs EVALUATION_ARTIFACT_DIRECTORY')
    process.exitCode = 2
  } else {
    try {
      const golden = JSON.parse(await readFile(resolve(import.meta.dirname,
        '../../server/src/main/resources/evaluation/golden-video-tasks.json'), 'utf8'))
      const result = await validateEvaluation(directory, golden.map(task => task.name))
      console.log(JSON.stringify(result, null, 2))
      if (!result.passed) process.exitCode = 1
    } catch {
      console.error('Evaluation verification could not read the golden tasks or artifact directory')
      process.exitCode = 2
    }
  }
}
