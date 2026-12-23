import { reasons } from './model'
import { onScopeDispose, reactive } from 'vue'
import { ApiError, errorMessage, request } from '../../app/http'

type Query = Record<string, string | number | string[] | undefined>
export function path(endpoint: string, query: Query = {}) {
  const params = new URLSearchParams()
  for (const [key, value] of Object.entries(query)) {
    if (value !== undefined && String(value).trim()) params.set(key, String(value).trim())
  }
  return '/api/m1/' + endpoint + (params.size ? '?' + params : '')
}

const messages: Record<string, string> = {
  TIME_RULE_VIOLATION: '所选时段不符合当前规则，请核对时间和时长。',
  RESOURCE_CONFLICT: '该座位在所选时段已被占用或不可用，请换座位或时段。',
  USER_TIME_CONFLICT: '你已有重叠时段的预约，请更换时段。',
  VERSION_CONFLICT: '记录已更新，请核对最新内容。',
  SNAPSHOT_MISMATCH: '座位或预约状态已更新，请核对最新内容后再试。',
  STATE_CONFLICT: '当前状态不允许此操作，请核对最新记录。',
  DUPLICATE_APPEAL: '该违约已有申诉，请查看申诉详情。',
  CODE_INVALID: '签到码不正确，请核对当前教室当日编码。',
  CHECKIN_WINDOW_CLOSED: '当前不在签到时段内。',
}
export function explain(error: unknown) {
  if (!(error instanceof ApiError)) return '连接中断或响应异常，请检查网络后重试。'
  if (error.status === 403) return '没有此操作或空间的权限，授权可能已变化。'
  if (error.status === 404) return '记录不存在或当前不可见。'
  if (error.status === 429) return '尝试过于频繁，请在 ' + (error.retryAfterSeconds ?? 300) + ' 秒后重试。'
  if (error.status >= 500) return '服务暂不可用，请稍后重试。'
  if (error.code === 'RESOURCE_CONFLICT') {
    const categories = error.body?.details?.conflicts?.map(item => reasons[(item as {category: string}).category]).filter(Boolean)
    if (categories?.length) return '该时段无法预约，原因是' + categories.join('、') + '。请换座位或时段。'
  }
  return [messages[error.code] || errorMessage(error), ...error.fields.map(f => f.field + ' · ' + f.reason)].join(' ')
}

// Only the last read can replace the current view, even if the transport ignores abort.
export function useRead<T>() {
  const state = reactive({ value: null as T | null, busy: false, error: '' }) as { value: T | null; busy: boolean; error: string }
  let active: AbortController | undefined
  function clear() {
    active?.abort()
    Object.assign(state, { value: null, busy: false, error: '' })
  }
  onScopeDispose(clear)
  async function load(url: string, keep = false, readTimeoutMs?: number) {
    active?.abort()
    active = new AbortController()
    const { signal } = active
    if (!keep) state.value = null
    state.busy = true
    state.error = ''
    try {
      const data = await request<T>(url, { signal, readTimeoutMs })
      if (!signal.aborted) { state.value = data; return data }
    } catch (e) {
      if (!signal.aborted) { state.value = null; state.error = explain(e) }
    } finally {
      if (!signal.aborted) state.busy = false
    }
  }
  return { state, load, clear }
}

// Keep the original bytes and key only in form memory. Never persist a code or appeal.
export function useWrite<T extends { id: string }>() {
  const state = reactive({ busy: false, unknown: false, retryAfter: undefined as number | undefined, error: '', code: '', status: 0 })
  let pending: { url: string; body: string; key: string } | undefined
  const controller = new AbortController()
  onScopeDispose(() => { controller.abort(); pending = undefined })
  function clear() {
    if (state.busy || state.unknown) return
    pending = undefined
    Object.assign(state, { error: '', code: '', status: 0 })
  }
  async function send(url?: string, body?: object) {
    if (state.busy || controller.signal.aborted) return
    if (url && body && !state.unknown) {
      const serialized = JSON.stringify(body)
      if (!pending || pending.url !== url || pending.body !== serialized)
        pending = { url, body: serialized, key: crypto.randomUUID() }
    }
    if (!pending) return
    state.busy = true
    state.error = state.code = ''
    state.status = 0
    state.retryAfter = undefined
    try {
      const record = await request<T>(pending.url, { method: 'POST', body: JSON.parse(pending.body),
        idempotencyKey: pending.key, signal: controller.signal })
      if (!record?.id) throw new Error('缺少结果编号')
      if (controller.signal.aborted) return
      state.unknown = false
      pending = undefined
      return record
    } catch (e) {
      if (controller.signal.aborted) return
      if (e instanceof ApiError) { state.code = e.code; state.status = e.status; state.retryAfter = e.retryAfterSeconds }
      state.unknown = !state.status || state.status >= 500 || state.status === 408 || state.code === 'OPERATION_IN_PROGRESS'
      state.error = explain(e)
    } finally { state.busy = false }
  }
  return { state, send, clear }
}
