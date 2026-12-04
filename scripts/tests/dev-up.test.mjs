import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { copyFileSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'

function startup(t, extra = '', args = []) {
  const root = mkdtempSync(path.join(tmpdir(), 'frameread-up-'))
  t.after(() => rmSync(root, {recursive: true, force: true}))
  mkdirSync(path.join(root, 'scripts'))
  copyFileSync(new URL('../dev-up.sh', import.meta.url), path.join(root, 'scripts/dev-up.sh'))
  writeFileSync(path.join(root, '.env'), `DB_PASSWORD=test
MYSQL_ROOT_PASSWORD=test
REDIS_PASSWORD=test
MINIO_SECRET_KEY=test
QDRANT_API_KEY=test
DB_USERNAME=user
MYSQL_APP_USER=user
unset SILICONFLOW_API_KEY
LLM_API_KEY=test
ASR_API_KEY=test
QDRANT_URL=http://127.0.0.1:16333
MINIO_ENDPOINT=http://127.0.0.1:19000
OCR_COMMAND=ocr_test
${extra}`)
  writeFileSync(path.join(root, 'stubs.sh'), `docker() {
  if [[ -n "\${CHECK_S12_DOCKER:-}" ]]; then
    [[ "$DOCKER_HOST" == unix:///var/run/docker.sock && "$COMPOSE_PROJECT_NAME" == frameread-s12 &&
       "$DOCKER_CONFIG" == "$PWD/runtime/s12/docker-config" && -z "\${DOCKER_CONTEXT:-}" &&
       -z "\${DOCKER_TLS_VERIFY:-}" && -z "\${DOCKER_CERT_PATH:-}" ]] || return 93
  fi
  echo "$*" >&2
  if [[ "$*" == *clusterList* && -z "\${NO_BROKER:-}" ]]; then echo broker-a; fi
}
curl() { echo "\${!#}" >&2; }
java() { echo 'openjdk version "21"' >&2; }
node() { echo v22.0.0; }
ffmpeg() { :; }
ffprobe() { :; }
ocr_test() { echo eng; if [[ -z "\${NO_CHINESE:-}" ]]; then echo chi_sim; fi; }
tesseract() { ocr_test "$@"; }
sleep() { :; }
`)
  const r = spawnSync(process.env.TEST_BASH || 'bash', ['scripts/dev-up.sh', ...args], {
    cwd: root, env: {...process.env, BASH_ENV: './stubs.sh'}, encoding: 'utf8', timeout: 30000, windowsHide: true
  })
  if (r.error) throw r.error
  return r
}

test('independent credentials start infrastructure and probe the configured endpoints', t => {
  const r = startup(t)
  assert.equal(r.status, 0, r.stderr)
  assert.match(r.stderr, /16333\/healthz/)
  assert.match(r.stderr, /19000\/minio\/health\/live/)
  assert.match(r.stderr, /updateTopic/)
})

test('S12 pins the Docker target after loading local configuration', t => {
  const r = startup(t, `WSL_DISTRO_NAME=FrameRead-S12
CHECK_S12_DOCKER=1
DOCKER_HOST=tcp://external:2375
DOCKER_CONTEXT=other
DOCKER_CONFIG=/other
DOCKER_TLS_VERIFY=1
DOCKER_CERT_PATH=/other
COMPOSE_PROJECT_NAME=other`, ['--s12'])
  assert.equal(r.status, 0, r.stderr)
  assert.match(r.stderr, /updateTopic/)
})

test('unregistered broker fails before topic creation', t => {
  const r = startup(t, 'NO_BROKER=1\nSILICONFLOW_API_KEY=test')
  assert.notEqual(r.status, 0)
  assert.match(r.stderr, /broker registration/i)
  assert.doesNotMatch(r.stderr, /updateTopic/)
})

test('missing OCR language data prevents infrastructure startup', t => {
  const r = startup(t, 'NO_CHINESE=1\nSILICONFLOW_API_KEY=test')
  assert.notEqual(r.status, 0)
  assert.match(r.stderr, /chi_sim/)
  assert.doesNotMatch(r.stderr, /compose/)
})
