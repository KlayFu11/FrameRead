import test from 'node:test'
import assert from 'node:assert/strict'
import { clampFrameDelta, createFrameDustState, isMotionPureTarget } from './motionEffects.js'

test('clampFrameDelta clamps negative VSync jitter and long tab-switch deltas safely', () => {
  assert.equal(clampFrameDelta(100, 0), 16)
  assert.equal(clampFrameDelta(95, 100), 1)
  assert.equal(clampFrameDelta(116, 100), 16)
  assert.equal(clampFrameDelta(500, 100), 32)
})

test('isMotionPureTarget detects pure reading and form regions cleanly', () => {
  const pureNode = { closest: selector => (selector === '[data-motion-pure="true"]' ? {} : null) }
  const workspaceNode = { closest: () => null }
  assert.equal(isMotionPureTarget(pureNode), true)
  assert.equal(isMotionPureTarget(workspaceNode), false)
  assert.equal(isMotionPureTarget(null), false)
})

test('frame dust engine gates trail distance, caps particle pool and hibernates when idle', () => {
  const state = createFrameDustState(() => 0.5)
  assert.equal(state.isIdle(), true)

  // First pointer move spawns one dust particle; small jitter below 18px does not spam
  assert.equal(state.onMove(100, 100), true)
  assert.equal(state.particles.length, 1)
  assert.equal(state.onMove(108, 105), false)
  assert.equal(state.particles.length, 1)

  // Moving beyond threshold spawns more up to the 26-particle budget
  for (let i = 1; i <= 40; i += 1) {
    state.onMove(100 + i * 24, 100)
  }
  assert.equal(state.particles.length, 26)

  // Click spawns 7 starburst sparks and 1 expanding ring
  state.onClick(240, 180)
  assert.equal(state.rings.length, 1)
  assert.equal(state.particles.length, 33)

  // Advancing time drains all particles, rings and glow so rAF can hibernate cleanly
  state.dampGlow()
  for (let i = 0; i < 80; i += 1) {
    state.step(16)
  }
  assert.equal(state.isIdle(), true)
  assert.equal(state.particles.length, 0)
  assert.equal(state.rings.length, 0)
  assert.equal(state.glow.alpha, 0)
})

test('click starburst lifetime stays within 420-460ms and rapid clicks cap particle and ring pools', () => {
  const state = createFrameDustState(() => 0.5)
  state.onClick(120, 160)
  assert.equal(state.particles.length, 7)
  for (const spark of state.particles) {
    assert.equal(spark.kind, 'spark')
    assert.ok(spark.maxLife >= 420 && spark.maxLife <= 460, `unexpected spark maxLife: ${spark.maxLife}`)
  }

  for (let i = 1; i <= 15; i += 1) {
    state.onClick(120 + i * 10, 160 + i * 5)
  }
  assert.equal(state.particles.length, 54)
  assert.equal(state.rings.length, 6)
  assert.equal(state.rings[0].x, 220)
  assert.equal(state.rings.at(-1).x, 270)
})
