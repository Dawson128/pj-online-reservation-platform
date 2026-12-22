import test from 'node:test'
import assert from 'node:assert/strict'
import { gateState, waitForGate } from '../ci/require-github-gates.mjs'
const commit = 'a'.repeat(40)
const checks = (changes = {}) => ({ check_runs: [{
  id: 10, name: 'bootstrap-required', head_sha: commit, app: { slug: 'github-actions' },
  status: 'completed', conclusion: 'success', ...changes,
}] })
const options = extra => {
  let elapsed = 0
  return { timeoutMs: 2, intervalMs: 1, clock: () => elapsed, sleep: async ms => { elapsed += ms }, log: () => {}, ...extra }
}
test('only the exact source and trusted GitHub Actions check succeed', () => {
  assert.equal(gateState(checks(), commit), 'success')
  assert.equal(gateState(checks({ head_sha: 'b'.repeat(40) }), commit), 'pending')
  assert.equal(gateState(checks({ app: { slug: 'other-app' } }), commit), 'pending')
})
test('skipped, cancelled, neutral, timed-out and failed checks block deployment', () => {
  for (const conclusion of ['skipped', 'cancelled', 'failure', 'timed_out', 'neutral', null]) {
    assert.equal(gateState(checks({ conclusion }), commit), 'failure')
  }
})
test('latest rerun controls the gate', () => {
  const payload = checks()
  payload.check_runs.push(...checks({ id: 11, conclusion: 'failure' }).check_runs)
  assert.equal(gateState(payload, commit), 'failure')
})
test('pending check is awaited until success', async () => {
  const payloads = [checks({ status: 'queued' }), checks()]
  await waitForGate(commit, options({ fetchPayload: async () => payloads.shift() }))
  assert.equal(payloads.length, 0)
})
test('missing check times out instead of returning a green result', async () => {
  await assert.rejects(waitForGate(commit, options({ fetchPayload: async () => ({}) })), /deadline/)
})
test('failed check blocks immediately', async () => {
  await assert.rejects(waitForGate(commit, options({ fetchPayload: async () => checks({ conclusion: 'failure' }) })), /blocked/)
})
test('invalid commit is rejected before any request', async () => {
  await assert.rejects(waitForGate('main', options({ fetchPayload: async () => assert.fail('Unexpected request') })), /Invalid source/)
})
test('temporary rate limiting retries but never counts as success', async () => {
  await assert.rejects(waitForGate(commit, options({ fetchPayload: async () => {
    throw Object.assign(new Error('limited'), { retryable: true })
  } })), /deadline/)
})
