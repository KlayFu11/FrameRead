import assert from 'node:assert/strict'
import { copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import { spawn, spawnSync } from 'node:child_process'
import test from 'node:test'

const bash = process.env.TEST_BASH || 'bash'
const script = resolve(import.meta.dirname, '../s12-instance.sh')
const linuxProcesses = process.platform === 'linux' && existsSync('/proc/self/stat')

function identity(pid) {
  try {
    const stat = readFileSync(`/proc/${pid}/stat`, 'utf8')
    const fields = stat.slice(stat.lastIndexOf(') ') + 2).trim().split(/\s+/)
    return { state: fields[0], group: fields[2], started: fields[19] }
  } catch (error) {
    if (error.code !== 'ENOENT' && error.code !== 'ESRCH') throw error
    return null
  }
}

async function until(predicate) {
  const deadline = Date.now() + 3000
  while (!predicate()) {
    if (Date.now() > deadline) throw new Error('Timed out waiting for the process state')
    await new Promise(resolve => setTimeout(resolve, 20))
  }
}

async function ownedProcess(t, root, name, args) {
  const child = spawn('setsid', args, { cwd: root, stdio: ['ignore', 'pipe', 'ignore'] })
  t.after(() => {
    try { process.kill(-child.pid, 'SIGKILL') } catch (error) { if (error.code !== 'ESRCH') throw error }
  })
  await until(() => identity(child.pid)?.group === String(child.pid))
  const state = identity(child.pid)
  mkdirSync(join(root, 'runtime/s12'), { recursive: true })
  writeFileSync(join(root, `runtime/s12/${name}.pid`), `${child.pid} ${state.started}\n`)
  return child
}

function fixture(t, config = null, stubs = '') {
  const root = mkdtempSync(join(tmpdir(), 'frameread-s12-lifecycle-'))
  t.after(() => rmSync(root, { recursive: true, force: true }))
  mkdirSync(join(root, 'scripts'))
  copyFileSync(script, join(root, 'scripts/s12-instance.sh'))
  writeFileSync(join(root, 'stubs.sh'), `grep() {
  if [[ "$*" == *'/proc/sys/kernel/osrelease'* ]]; then return 0; fi
  command grep "$@"
}
docker() { echo 'unexpected docker invocation' >&2; return 91; }
${stubs}
`)
  if (config !== null) writeFileSync(join(root, '.env'), config)
  return {
    root,
    run(action, env = {}) {
      const result = spawnSync(bash, ['scripts/s12-instance.sh', action], {
        cwd: root, encoding: 'utf8', timeout: 15000,
        env: { ...process.env, WSL_DISTRO_NAME: 'FrameRead-S12', BASH_ENV: './stubs.sh', ...env }
      })
      if (result.error) throw result.error
      return result
    }
  }
}

test('专用入口在其他发行版及宿主环境拒绝启动', () => {
  assert.equal(existsSync(script), true)
  const result = spawnSync(bash, [script, 'preflight'], {
    encoding: 'utf8', env: { ...process.env, WSL_DISTRO_NAME: 'Ubuntu-old' }
  })
  assert.notEqual(result.status, 0)
  assert.match(result.stderr, /FrameRead-S12/)
})

test('未知动作明确失败，不执行设施命令', () => {
  const result = spawnSync(bash, [script, 'unknown-action'], { encoding: 'utf8' })
  assert.notEqual(result.status, 0)
  assert.match(result.stderr, /Usage:/)
})

test('配置文件丢失时仍可停止应用，不调用设施', t => {
  const result = fixture(t).run('stop')
  assert.equal(result.status, 0, result.stderr)
  assert.equal(result.stderr, '')
})

test('没有应用记录时 status 明确失败，且不依赖配置文件', t => {
  const result = fixture(t).run('status')
  assert.equal(result.status, 1, result.stderr)
  assert.match(result.stdout, /backend is not running/)
  assert.match(result.stdout, /web is not running/)
  assert.equal(result.stderr, '')
})

test('专用设施端口及客户端地址不一致时在联系 Docker 前失败', t => {
  const config = readFileSync(new URL('../acceptance/s12.env.example', import.meta.url), 'utf8')
  const invalid = {
    MYSQL_HOST_PORT: '3307', REDIS_HOST_PORT: '6379', QDRANT_HOST_PORT: '6333',
    MINIO_API_PORT: '9000', MINIO_CONSOLE_PORT: '9001', RMQ_NAMESRV_PORT: '9876',
    RMQ_BROKER_PORT: '10911', RMQ_BROKER_VIP_PORT: '10909', REDIS_HOST: 'redis.remote',
    REDIS_PORT: '6379', QDRANT_URL: 'http://127.0.0.1:6333',
    ROCKETMQ_NAME_SERVER: '127.0.0.1:9876',
    DB_URL: 'jdbc:mysql://127.0.0.1:3307/media_db', VITE_API_BASE_URL: 'http://127.0.0.1:9111'
  }
  for (const [key, value] of Object.entries(invalid)) {
    const result = fixture(t, `${config}\n${key}='${value}'\n`).run('preflight')
    assert.notEqual(result.status, 0, key)
    assert.match(result.stderr, /dedicated loopback endpoints/, key)
    assert.doesNotMatch(result.stderr, /unexpected docker invocation/, key)
  }
})

test('Linux 进程名含空格时仍能核对身份并停止', { skip: !linuxProcesses }, async t => {
  const instance = fixture(t)
  const args = [process.execPath, '-e', 'process.title="S12 worker"; setInterval(() => {}, 1000)']
  const backend = await ownedProcess(t, instance.root, 'backend', args)
  const web = await ownedProcess(t, instance.root, 'web', args)
  await until(() => readFileSync(`/proc/${backend.pid}/comm`, 'utf8').trim() === 'S12 worker')
  await until(() => readFileSync(`/proc/${web.pid}/comm`, 'utf8').trim() === 'S12 worker')
  const result = instance.run('status')
  assert.equal(result.status, 0, result.stdout + result.stderr)
  const stopped = instance.run('stop')
  assert.equal(stopped.status, 0, stopped.stderr)
  await until(() => [backend, web].every(child => !identity(child.pid) || identity(child.pid).state === 'Z'))
})

test('Linux 停止应用时同时终止其专属进程组中的子进程', { skip: !linuxProcesses }, async t => {
  const instance = fixture(t)
  const backend = await ownedProcess(t, instance.root, 'backend', ['bash', '-c', 'sleep 120 & printf "%s\\n" "$!"; wait'])
  let output = ''
  backend.stdout.on('data', chunk => { output += chunk.toString() })
  await until(() => /^\d+\n$/.test(output))
  const nestedPid = Number(output.trim())
  assert.equal(identity(nestedPid).group, String(backend.pid))
  const result = instance.run('stop')
  assert.equal(result.status, 0, result.stderr)
  await until(() => !identity(nestedPid) || identity(nestedPid).state === 'Z')
})

test('Linux 拒绝对启动时钟不匹配的进程发送信号', { skip: !linuxProcesses }, async t => {
  const instance = fixture(t)
  const backend = await ownedProcess(t, instance.root, 'backend', ['sleep', '120'])
  const started = identity(backend.pid).started
  writeFileSync(join(instance.root, 'runtime/s12/backend.pid'), `${backend.pid} ${Number(started) - 1}\n`)
  const result = instance.run('stop')
  assert.equal(result.status, 0, result.stderr)
  assert.match(result.stderr, /identity no longer matches; no signal sent/)
  assert.equal(identity(backend.pid).started, started)
  assert.notEqual(identity(backend.pid).state, 'Z')
})

test('Linux 应用仍在运行时拒绝重建，保留运行进程和产物', { skip: !linuxProcesses }, async t => {
  const config = readFileSync(new URL('../acceptance/s12.env.example', import.meta.url), 'utf8')
  const instance = fixture(t, config)
  const backend = await ownedProcess(t, instance.root, 'backend', ['sleep', '120'])
  const result = instance.run('build')
  assert.notEqual(result.status, 0)
  assert.match(result.stderr, /Stop S12 applications before rebuilding/)
  assert.doesNotMatch(result.stderr, /unexpected docker invocation/)
  assert.notEqual(identity(backend.pid).state, 'Z')
})

test('Linux 一个应用拒绝停止时仍停止另一个应用并保留失败记录', { skip: !linuxProcesses }, async t => {
  const instance = fixture(t, null, 'sleep() { :; }')
  const backend = await ownedProcess(t, instance.root, 'backend', ['sleep', '120'])
  const web = await ownedProcess(t, instance.root, 'web', [
    process.execPath, '-e', 'process.on("SIGTERM", () => {}); console.log("ready"); setInterval(() => {}, 1000)'
  ])
  let ready = false
  web.stdout.on('data', chunk => { ready ||= chunk.toString().includes('ready') })
  await until(() => ready)
  const result = instance.run('stop')
  assert.equal(result.status, 1, result.stderr)
  assert.match(result.stderr, /web did not stop; retained its identity record/)
  assert.equal(existsSync(join(instance.root, 'runtime/s12/web.pid')), true)
  assert.equal(existsSync(join(instance.root, 'runtime/s12/backend.pid')), false)
  await until(() => !identity(backend.pid) || identity(backend.pid).state === 'Z')
  assert.notEqual(identity(web.pid).state, 'Z')
})

test('Linux 前端启动失败会清理本次后端及其子进程', {
  skip: !linuxProcesses || !existsSync('/var/run/docker.sock')
}, async t => {
  const config = readFileSync(new URL('../acceptance/s12.env.example', import.meta.url), 'utf8')
  const instance = fixture(t, config, `docker() {
  case "$1" in
    info) echo 'test-engine s12-fixture /var/lib/docker';;
    compose) cat "$ROOT/compose-fixture.json";;
    image) echo 'sha256:test-fixture';;
    *) return 91;;
  esac
}
java() { :; }
node() { :; }
npm() { :; }
ffmpeg() { :; }
ffprobe() { :; }
tesseract() { :; }
ss() { :; }
curl() { return 7; }
`)
  const ports = {
    mysql: [[13307, 3306]], redis: [[16379, 6379]], qdrant: [[16333, 6333]],
    minio: [[19000, 9000], [19001, 9001]], rmqnamesrv: [[19876, 9876]],
    rmqbroker: [[11909, 11909], [11911, 11911]]
  }
  writeFileSync(join(instance.root, 'compose-fixture.json'), JSON.stringify({
    services: Object.fromEntries(Object.entries(ports).map(([name, bindings]) => [name, {
      ports: bindings.map(([published, target]) => ({ published: String(published), target, host_ip: '127.0.0.1', protocol: 'tcp' }))
    }]))
  }))
  mkdirSync(join(instance.root, 'server/target'), { recursive: true })
  mkdirSync(join(instance.root, 'client/node_modules/vite/bin'), { recursive: true })
  mkdirSync(join(instance.root, 'bin'))
  writeFileSync(join(instance.root, 'server/target/server-0.0.1-SNAPSHOT.jar'), '')
  writeFileSync(join(instance.root, 'client/node_modules/vite/bin/vite.js'), '')
  writeFileSync(join(instance.root, 'scripts/dev-up.sh'), 'exit 0\n')
  writeFileSync(join(instance.root, 'bin/java'), `#!/usr/bin/env bash
sleep 120 &
printf '%s %s\\n' "$$" "$!" > runtime/s12/fault-app.pids
wait
`, { mode: 0o755 })
  writeFileSync(join(instance.root, 'bin/node'), `#!/usr/bin/env bash
for _ in $(seq 1 100); do
  [[ ! -s runtime/s12/fault-app.pids ]] || exit 23
  sleep 0.01
done
exit 24
`, { mode: 0o755 })
  const result = instance.run('up', { PATH: `${join(instance.root, 'bin')}:${process.env.PATH}` })
  assert.notEqual(result.status, 0, result.stdout + result.stderr)
  assert.match(result.stderr, /web exited|An application exited/)
  const pids = readFileSync(join(instance.root, 'runtime/s12/fault-app.pids'), 'utf8').trim().split(' ').map(Number)
  t.after(() => {
    for (const pid of pids) {
      try { process.kill(pid, 'SIGKILL') } catch (error) { if (error.code !== 'ESRCH') throw error }
    }
  })
  await until(() => pids.every(pid => !identity(pid) || identity(pid).state === 'Z'))
  assert.equal(existsSync(join(instance.root, 'runtime/s12/backend.pid')), false)
  assert.equal(existsSync(join(instance.root, 'runtime/s12/web.pid')), false)
})
