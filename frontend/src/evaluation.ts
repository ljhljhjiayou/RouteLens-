export type Session = { mode: 'live', prompt: string, csrf: string, version: number }
export type Stage = { seq: number, kind: string, elapsedNs: number | null }
export type Report = {
  reason: string | null, httpStatus: number | null, totalTokens: number | null,
  created: string, used: number, occupied: number, limit: number,
  measurement: {
    firstByteNs: number | null, firstTextNs: number | null, lastTextNs: number | null,
    endNs: number | null, charactersPerSecond: number | null, estimatedTokensPerSecond: number | null,
    characterReason: string | null, tokenReason: string | null, completionTokens: number | null
  }
}
export type Snapshot = { taskId: string, state: string, events: Stage[], cursor: number, report: Report | null }
export type Intent = { key: string, taskId?: string, cursor: number }

export class Failure extends Error {
  constructor(readonly status: number, readonly delay = 0, readonly field?: string) { super('请求未完成') }
}

export class CapacityRejected extends Failure {}

export function phase(row: Snapshot) {
  if (row.report) return ''
  const kinds = new Set(row.events.map(e => e.kind))
  if (kinds.has('terminal')) return '正在核对结果'
  if (kinds.has('first_text')) return '已收到首段有效文本'
  if (kinds.has('first_byte')) return '已收到首字节'
  if (kinds.has('sending') || row.state === 'SENDING') return '准备发送'
  if (row.state === 'CLAIMED') return '已领取'
  return row.state === 'QUEUED' ? '已受理，等待执行' : '正在核对结果'
}

export async function api<T>(path: string, signal: AbortSignal, key?: string, csrf?: string, body?: string, base = ''): Promise<T> {
  const headers: Record<string,string> = { 'X-RouteLens': '1' }
  if (key) headers['Idempotency-Key'] = key
  if (csrf) {
    headers['X-CSRF'] = csrf
    headers['Content-Type'] = 'application/json'
  }
  const request = fetch(base + '/api/evaluation/' + path, {
    headers, body, method: csrf ? 'POST' : 'GET', cache: 'no-store',
    mode: 'same-origin', redirect: 'error', signal: AbortSignal.any([signal, AbortSignal.timeout(15000)]),
  })
  body = undefined
  const response = await request
  if (!response.ok) {
    const capacity = path === 'tasks' && !!csrf && response.status === 429
    const detail = capacity || path === 'plans/preview' ? await response.json().catch(() => null) : null
    if (capacity && detail?.code === 'TASK_CAPACITY') throw new CapacityRejected(429)
    throw new Failure(response.status, Number(response.headers.get('Retry-After')) || 0, detail?.field)
  }
  return response.json()
}

export async function* stages(body: ReadableStream<Uint8Array>) {
  const reader = body.getReader()
  const decoder = new TextDecoder('utf-8', { fatal: true })
  let buffer = ''
  try {
    while (true) {
      const { value, done } = await reader.read()
      if (done) throw new Failure(0)
      buffer += decoder.decode(value, { stream: true })
      buffer = buffer.replaceAll('\r\n','\n')
      if (buffer.length > 65536) throw new Failure(0)
      let end
      while ((end = buffer.indexOf('\n\n')) >= 0) {
        const lines = buffer.slice(0, end).split('\n')
        buffer = buffer.slice(end + 2)
        const data = lines.filter(l => l.startsWith('data:')).map(l => l.slice(5)).join('\n')
        if (!data) continue
        const seq = Number(lines.find(l => l.startsWith('id:'))?.slice(3))
        const kind = lines.find(l => l.startsWith('event:'))?.slice(6).trim()
        if (!kind || !Number.isSafeInteger(seq)) throw new Failure(400)
        const row = JSON.parse(data)
        yield { seq, kind, elapsedNs: row.elapsedNs ?? null } as Stage
      }
    }
  } finally { await reader.cancel().catch(() => {}) }
}

export async function follow(id: string, cursor: number, csrf: string, signal: AbortSignal, accept: (event: Stage)=>void, base = '') {
  const path = 'tasks/' + id
  for (let renewal = 0; renewal < 2; renewal++) {
    const { token } = await api<{token:string}>(path + '/subscription', signal, undefined, csrf, undefined, base)
    const response = await fetch(base + '/api/' + path + '/events', {
      signal, redirect: 'error', mode: 'same-origin', cache: 'no-store',
      headers: { Authorization: 'Bearer ' + token, 'Last-Event-ID': String(cursor) },
    })
    if (response.status === 204 || response.status === 400) return
    if (response.status === 404 && renewal === 0) continue
    if (!response.ok || !response.body) throw new Failure(response.status, Number(response.headers.get('Retry-After')) || 0)
    for await (const row of stages(response.body)) {
      if (row.seq <= cursor) continue
      if (row.seq !== cursor + 1) return
      cursor = row.seq
      accept(row)
      if (row.kind === 'terminal') return
    }
  }
}

export function ms(value: number | null) {
  return value == null ? '—' : (value / 1e6).toFixed(1) + ' ms'
}

export function describe(state: string, reason: string | null) {
  if (state === 'CANCELLED') return '测评已取消，未发送'
  if (state === 'SUCCEEDED') return '测评成功'
  if (reason === 'NO_VISIBLE_TEXT') return '无有效正文'
  if (reason === 'EMPTY_BODY') return '空响应，结果待核实'
  if (reason === 'INCOMPLETE_STREAM') return '输出中断，结果待核实'
  if (state === 'UNKNOWN') return '结果待核实'
  if (state === 'NEED_AUTH') return '授权时间不足或已失效，未发送'
  if (state === 'FAILED_UNSENT' && reason === 'DISPATCH_TIMEOUT') return '派发超时，未发送'
  if (state === 'FAILED_UNSENT') return '请求未发送'
  if (state === 'LIMIT_REACHED') return '额度不足，未发送'
  return '请求失败'
}

const reasons: Record<string,string> = {
  OBSERVER_ERROR:'本地测量异常',
  SINGLE_BATCH:'正文集中在同一批次', ZERO_INTERVAL:'首末文本间隔为零', NO_USAGE:'未提供可用用量',
  CONFLICT:'用量冲突', NON_TEXT_OR_UNKNOWN:'含非文本输出或思考用量不明', AUTHENTICATION:'密钥认证失败',
  FORBIDDEN:'无模型访问权限', LIMITED:'上游限流', SERVER:'上游服务异常', TIMEOUT:'请求超时',
  TARGET:'目标校验未通过', TLS:'证书校验未通过', PROTOCOL:'响应协议异常', TOO_LARGE:'响应超限',
  EMPTY_BODY:'没有收到任何实体字节', NO_VISIBLE_TEXT:'流已结束，但没有有效文本',
  INCOMPLETE_STREAM:'未收到完整结束标志', CONNECTION:'连接失败', UNSAFE:'响应未通过安全检查',
  REDIRECT:'已拦截重定向', NEED_AUTH:'临时授权不可用', EXPIRED:'临时授权已到期',
}
export const explain = (code: string | null) => code && reasons[code] || '证据不足'
