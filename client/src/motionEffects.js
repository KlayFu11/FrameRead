const MAX_PARTICLES = 26
const MAX_TOTAL_PARTICLES = 54
const MAX_RINGS = 6
const TRAIL_STEP_PX = 18
const DUST_COLORS = ['147, 197, 253', '219, 234, 254', '96, 165, 250']

/** 判断事件落点是否处于纯净阅读/输入区（侧栏、弹窗、输入框内关闭光标粒子与光斑）。 */
export function isMotionPureTarget(target) {
  return Boolean(target && typeof target.closest === 'function' && target.closest('[data-motion-pure="true"]'))
}

/** 钳位帧间隔，防止 Chrome 首个 rAF VSync 时间戳早于事件时间戳导致负 dt。 */
export function clampFrameDelta(now, lastTs) {
  if (!lastTs) return 16
  const diff = now - lastTs
  if (!Number.isFinite(diff) || diff <= 0) return 1
  return Math.min(32, diff)
}

/** 方案 B（帧尘微澜）纯状态内核：微尘拖尾、点击星芒与空闲自动休眠判定。 */
export function createFrameDustState(random = Math.random) {
  const particles = []
  const rings = []
  const glow = { x: -999, y: -999, alpha: 0, targetAlpha: 0 }
  let lastX = -999
  let lastY = -999

  const spawnTrailDust = (x, y, vx, vy) => {
    if (particles.length >= MAX_PARTICLES) return
    particles.push({
      x: x + (random() - 0.5) * 8,
      y: y + (random() - 0.5) * 8,
      vx: vx * 0.08 + (random() - 0.5) * 0.45,
      vy: vy * 0.08 - 0.25 - random() * 0.35,
      size: 1.1 + random() * 1.4,
      life: 0,
      maxLife: 460 + random() * 200,
      color: DUST_COLORS[Math.floor(random() * DUST_COLORS.length)],
      kind: 'dust'
    })
  }

  const onMove = (x, y) => {
    const dx = lastX < -500 ? 0 : x - lastX
    const dy = lastY < -500 ? 0 : y - lastY
    const dist = lastX < -500 ? TRAIL_STEP_PX : Math.hypot(dx, dy)
    glow.x = x
    glow.y = y
    glow.targetAlpha = 1
    if (dist >= TRAIL_STEP_PX) {
      spawnTrailDust(x, y, dx, dy)
      lastX = x
      lastY = y
      return true
    }
    return false
  }

  const onClick = (x, y) => {
    const count = 7
    const baseAngle = random() * Math.PI * 2
    for (let i = 0; i < count; i += 1) {
      const angle = baseAngle + (Math.PI * 2 * i) / count + (random() - 0.5) * 0.28
      const speed = 1.6 + random() * 1.4
      particles.push({
        x,
        y,
        vx: Math.cos(angle) * speed,
        vy: Math.sin(angle) * speed,
        size: 1.6 + (i % 2) * 0.7,
        life: 0,
        maxLife: 420 + (i % 3) * 20,
        color: i % 2 === 0 ? '219, 234, 254' : '147, 197, 253',
        kind: 'spark'
      })
    }
    if (particles.length > MAX_TOTAL_PARTICLES) {
      particles.splice(0, particles.length - MAX_TOTAL_PARTICLES)
    }
    rings.push({ x, y, r: 5, maxR: 34, life: 0, maxLife: 420 })
    if (rings.length > MAX_RINGS) {
      rings.splice(0, rings.length - MAX_RINGS)
    }
  }

  const dampGlow = () => {
    glow.targetAlpha = 0
  }

  const step = (dt) => {
    const safeDt = Math.max(1, Math.min(32, dt))
    const k = safeDt / 16.67

    glow.alpha = Math.max(0, Math.min(1, glow.alpha + (glow.targetAlpha - glow.alpha) * 0.14 * k))
    glow.targetAlpha *= Math.pow(0.86, k)
    if (glow.alpha <= 0.004) glow.alpha = 0

    for (let i = rings.length - 1; i >= 0; i -= 1) {
      const ring = rings[i]
      ring.life += safeDt
      if (ring.life >= ring.maxLife) rings.splice(i, 1)
    }

    for (let i = particles.length - 1; i >= 0; i -= 1) {
      const p = particles[i]
      p.life += safeDt
      if (p.life >= p.maxLife) {
        particles.splice(i, 1)
        continue
      }
      const drag = p.kind === 'spark' ? 0.91 : 0.96
      p.vx *= Math.pow(drag, k)
      p.vy *= Math.pow(drag, k)
      p.x += p.vx * k
      p.y += p.vy * k
    }
  }

  const isIdle = () => particles.length === 0 && rings.length === 0 && glow.alpha <= 0.004

  const reset = () => {
    particles.length = 0
    rings.length = 0
    glow.alpha = 0
    glow.targetAlpha = 0
    lastX = -999
    lastY = -999
  }

  return { particles, rings, glow, onMove, onClick, dampGlow, step, isIdle, reset }
}

/**
 * 挂载 FrameRead 混合动效控制器：
 * 1) 方案 B 帧尘微澜按需休眠 Canvas（空闲自动停表 0fps）
 * 2) 卡片/上传区局部冰蓝表面柔光 + 斜切中缝纵坐标光流联动（事件委托，自动适配动态列表）
 */
export function mountFrameReadMotion({ canvas, root = document }) {
  if (!canvas || typeof window === 'undefined') return { destroy() {} }
  const ctx = canvas.getContext?.('2d')
  if (!ctx) return { destroy() {} }

  const reduced = () => window.matchMedia?.('(prefers-reduced-motion: reduce)')?.matches === true
  const state = createFrameDustState()
  let rafId = 0
  let lastTs = 0
  let activeSurface = null

  const clearSurface = () => {
    if (!activeSurface) return
    activeSurface.style.setProperty('--gl-on', '0')
    activeSurface = null
  }

  const resize = () => {
    const dpr = Math.min(window.devicePixelRatio || 1, 2)
    canvas.width = Math.floor(window.innerWidth * dpr)
    canvas.height = Math.floor(window.innerHeight * dpr)
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0)
  }

  const stopLoop = () => {
    if (!rafId) return
    window.cancelAnimationFrame(rafId)
    rafId = 0
    lastTs = 0
    ctx.clearRect(0, 0, window.innerWidth, window.innerHeight)
  }

  const draw = () => {
    ctx.clearRect(0, 0, window.innerWidth, window.innerHeight)
    const { glow, rings, particles } = state

    if (glow.alpha > 0.004) {
      const grad = ctx.createRadialGradient(glow.x, glow.y, 0, glow.x, glow.y, 82)
      grad.addColorStop(0, `rgba(147, 197, 253, ${(glow.alpha * 0.065).toFixed(4)})`)
      grad.addColorStop(0.55, `rgba(59, 130, 246, ${(glow.alpha * 0.022).toFixed(4)})`)
      grad.addColorStop(1, 'rgba(11, 12, 16, 0)')
      ctx.fillStyle = grad
      ctx.beginPath()
      ctx.arc(glow.x, glow.y, 82, 0, Math.PI * 2)
      ctx.fill()
    }

    for (let i = 0; i < rings.length; i += 1) {
      const rg = rings[i]
      const t = Math.max(0, Math.min(1, rg.life / rg.maxLife))
      const ease = 1 - Math.pow(1 - t, 3)
      const radius = Math.max(0.5, rg.r + (rg.maxR - rg.r) * ease)
      const alpha = (1 - t) * 0.58
      ctx.strokeStyle = `rgba(147, 197, 253, ${alpha.toFixed(3)})`
      ctx.lineWidth = Math.max(0.4, 1.2 - t * 0.6)
      ctx.beginPath()
      ctx.arc(rg.x, rg.y, radius, 0, Math.PI * 2)
      ctx.stroke()
    }

    for (let i = 0; i < particles.length; i += 1) {
      const p = particles[i]
      const t = Math.max(0, Math.min(1, p.life / p.maxLife))
      const alpha = p.kind === 'spark'
        ? (t < 0.2 ? t / 0.2 : 1 - (t - 0.2) / 0.8) * 0.9
        : Math.sin(t * Math.PI) * 0.68
      const rad = Math.max(0.4, p.size * (1 - t * 0.45))
      ctx.fillStyle = `rgba(${p.color}, ${Math.max(0, alpha).toFixed(3)})`
      ctx.beginPath()
      ctx.arc(p.x, p.y, rad, 0, Math.PI * 2)
      ctx.fill()
    }
  }

  const tick = (now) => {
    const dt = clampFrameDelta(now, lastTs)
    lastTs = now
    state.step(dt)
    draw()
    if (state.isIdle()) {
      stopLoop()
      return
    }
    rafId = window.requestAnimationFrame(tick)
  }

  const startLoop = () => {
    if (rafId || document.hidden || reduced()) return
    lastTs = 0
    rafId = window.requestAnimationFrame(tick)
  }

  const handlePointerMove = (e) => {
    if (e.pointerType === 'touch' || reduced() || isMotionPureTarget(e.target)) {
      state.dampGlow()
      clearSurface()
      return
    }

    const surface = e.target?.closest?.('.motion-surface') || null
    if (activeSurface && activeSurface !== surface) {
      activeSurface.style.setProperty('--gl-on', '0')
    }
    activeSurface = surface
    if (surface) {
      const rect = surface.getBoundingClientRect()
      const x = Math.round(e.clientX - rect.left)
      const y = Math.round(e.clientY - rect.top)
      surface.style.setProperty('--gx', `${x}px`)
      surface.style.setProperty('--gy', `${y}px`)
      surface.style.setProperty('--seam-y', `${y}px`)
      surface.style.setProperty('--gl-on', '1')
    }

    state.onMove(e.clientX, e.clientY)
    startLoop()
  }

  const handlePointerDown = (e) => {
    if (e.button !== 0 || reduced() || isMotionPureTarget(e.target)) return
    state.onClick(e.clientX, e.clientY)
    startLoop()
  }

  const handlePointerLeave = () => {
    state.dampGlow()
    clearSurface()
  }

  const handleVisibilityChange = () => {
    if (document.hidden) {
      stopLoop()
      state.reset()
      clearSurface()
    }
  }

  resize()
  window.addEventListener('resize', resize, { passive: true })
  window.addEventListener('blur', handlePointerLeave)
  root.addEventListener('pointermove', handlePointerMove, { passive: true })
  root.addEventListener('pointerdown', handlePointerDown)
  root.addEventListener('pointerleave', handlePointerLeave)
  document.addEventListener('visibilitychange', handleVisibilityChange)

  return {
    destroy() {
      stopLoop()
      state.reset()
      clearSurface()
      window.removeEventListener('resize', resize)
      window.removeEventListener('blur', handlePointerLeave)
      root.removeEventListener('pointermove', handlePointerMove)
      root.removeEventListener('pointerdown', handlePointerDown)
      root.removeEventListener('pointerleave', handlePointerLeave)
      document.removeEventListener('visibilitychange', handleVisibilityChange)
    }
  }
}
