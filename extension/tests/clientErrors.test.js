import test from 'node:test'
import assert from 'node:assert/strict'
import { clientErrorAction, restoredReportNotice } from '../lib/clientErrors.js'

test('source uncertainty requests media reconciliation without treating known failures as saves', () => {
  assert.equal(clientErrorAction(new TypeError('connection lost'), 'source'), 'VERIFY_IMPORT')
  assert.equal(clientErrorAction({ status: 503, reason: 'SOURCE_PERSISTENCE_FAILED', stage: 'PERSISTENCE' }, 'source'), 'VERIFY_IMPORT')
  assert.equal(clientErrorAction({ status: 503, reason: 'SOURCE_FETCH_UNAVAILABLE', stage: 'DOWNLOAD' }, 'source'), 'FAIL')
  assert.equal(clientErrorAction({ status: 408 }, 'source'), 'VERIFY_IMPORT')
})

test('analysis uncertainty only rechecks scope and only active conflicts resume work', () => {
  assert.equal(clientErrorAction({ status: 500, reason: 'ANALYSIS_DISPATCH_UNKNOWN' }), 'RECHECK_ANALYSIS')
  assert.equal(clientErrorAction(new TypeError('response lost')), 'RECHECK_ANALYSIS')
  assert.equal(clientErrorAction({ status: 409, reason: 'ANALYSIS_ACTIVE' }), 'RESUME_ANALYSIS')
  assert.equal(clientErrorAction({ status: 409 }), 'RESUME_ANALYSIS')
  assert.equal(clientErrorAction({ status: 409 }, 'revision'), 'FAIL')
  assert.equal(clientErrorAction({ status: 409, reason: 'ANALYSIS_PLAN_INVALID' }), 'FAIL')
  assert.equal(clientErrorAction({ status: 429 }), 'FAIL')
})

test('context and report failures preserve readable media and never resume as active conflicts', () => {
  assert.equal(clientErrorAction({ status: 409, reason: 'SOURCE_CONTEXT_UNAVAILABLE' }), 'CONTEXT_MISSING')
  assert.equal(clientErrorAction({ status: 404, reason: 'SOURCE_MATERIALS_UNAVAILABLE' }, 'read'), 'CONTEXT_MISSING')
  assert.equal(clientErrorAction({ status: 503, reason: 'MATERIAL_CHECK_UNAVAILABLE' }), 'UNVERIFIABLE')
  assert.equal(clientErrorAction({ status: 409, reason: 'REPORT_CHANGED' }, 'revision'), 'REPORT_CHANGED')
  assert.equal(clientErrorAction({ status: 503 }, 'read'), 'UNVERIFIABLE')
})

test('authentication and media ownership boundaries terminate the current view', () => {
  for (const operation of ['source', 'analysis', 'revision', 'read']) {
    assert.equal(clientErrorAction({ status: 401 }, operation), 'SESSION_EXPIRED')
    assert.equal(clientErrorAction({ status: 404 }, operation), 'MEDIA_GONE')
    assert.equal(clientErrorAction({ status: 403 }, operation), 'FAIL')
  }
})

test('restoredReportNotice maps dispatch and recovery expiration reasons consistently', () => {
  assert.equal(restoredReportNotice('ANALYSIS_DISPATCH_EXPIRED'), '派发确认期限已过，已显示此前的报告')
  assert.equal(restoredReportNotice('ANALYSIS_RECOVERY_EXPIRED'), '恢复期限已过，已显示此前的报告')
  assert.equal(restoredReportNotice('ANALYSIS_ATTEMPTS_EXHAUSTED'), '恢复期限已过，已显示此前的报告')
  assert.equal(restoredReportNotice('OTHER_REASON'), '')
  assert.equal(restoredReportNotice(''), '')
  assert.equal(restoredReportNotice(null), '')
  assert.equal(restoredReportNotice(undefined), '')
})
