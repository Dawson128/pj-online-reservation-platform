import { execFileSync } from 'node:child_process'
import { pathToFileURL } from 'node:url'

const repository = 'Dawson128/pj-online-reservation-platform'
export function gateState(payload, commit) {
  const trusted = (payload.check_runs ?? []).filter(check =>
    check.name === 'bootstrap-required' && check.head_sha === commit && check.app?.slug === 'github-actions')
  if (!trusted.length) return 'pending'
  const latest = trusted.reduce((a, b) => a.id > b.id ? a : b)
  if (latest.status !== 'completed') return 'pending'
  return latest.conclusion === 'success' ? 'success' : 'failure'
}

async function github(commit) {
  let response
  try {
    response = await fetch(`https://api.github.com/repos/${repository}/commits/${commit}/check-runs?per_page=100&filter=latest`, {
      headers: { Accept: 'application/vnd.github+json', 'User-Agent': 'pj-codearts-ci' },
      signal: AbortSignal.timeout(20_000),
    })
  } catch {
    throw Object.assign(new Error('GitHub gate network request failed'), { retryable: true })
  }
  if (!response.ok) {
    throw Object.assign(new Error(`GitHub gate unavailable (HTTP ${response.status})`), {
      retryable: [403, 429, 500, 502, 503, 504].includes(response.status),
    })
  }
  return response.json()
}

export async function waitForGate(commit, {
  timeoutMs = 1_800_000, intervalMs = 30_000, fetchPayload = github,
  clock = Date.now, sleep = ms => new Promise(resolve => setTimeout(resolve, ms)), log = console.log,
} = {}) {
  if (!/^[0-9a-f]{40}$/.test(commit)) throw new Error('Invalid source commit')
  if (!(timeoutMs > 0 && intervalMs > 0)) throw new Error('Invalid gate deadline')
  const deadline = clock() + timeoutMs
  while (clock() < deadline) {
    let state
    try { state = gateState(await fetchPayload(commit), commit) }
    catch (error) {
      if (!error.retryable) throw error
      state = 'pending'
    }
    if (state === 'success') { log(`PASS GitHub bootstrap-required for exact commit ${commit}`); return }
    if (state === 'failure') throw new Error('GitHub gate failed, skipped or was cancelled; deployment blocked')
    log(`Waiting for GitHub required gate on ${commit}`)
    await sleep(Math.min(intervalMs, Math.max(0, deadline - clock())))
  }
  throw new Error('GitHub required gate did not succeed within the build deadline')
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const commit = execFileSync('git', ['rev-parse', 'HEAD'], { encoding: 'utf8' }).trim()
  await waitForGate(commit, { timeoutMs: Number(process.env.PJ_GITHUB_GATE_TIMEOUT ?? '1800') * 1000 })
}
