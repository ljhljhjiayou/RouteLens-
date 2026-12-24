import { request, type IncomingMessage, type ServerResponse } from 'node:http'

const uuid = '[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}'
const read = new RegExp('^/api/(?:evaluation/(?:session|submission|tasks/'+uuid+')|tasks/'+uuid+'/events)$')
const write = new RegExp('^/api/evaluation/tasks(?:/'+uuid+'/subscription)?$')
const loopback = new Set(['127.0.0.1', '::1', '::ffff:127.0.0.1'])

export function evaluationProxy(live: number, demo: number) {
  if (live === demo || ![live,demo].every(p => Number.isInteger(p) && p >= 1024 && p <= 65535))
    throw new Error('测评端口必须有效且互不相同')

  return (req: IncomingMessage, res: ServerResponse, next: () => void) => {
    const url = req.url ?? ''
    if (!url.startsWith('/__rl/')) return next()
    res.setHeader('Cache-Control','no-store')
    const fail = (status: number) => {
      if (res.headersSent) return res.destroy()
      res.writeHead(status, { 'Content-Type':'application/json' })
      res.end('{"error":"evaluation unavailable"}')
    }
    const match = /^\/__rl\/(demo|live)(\/api\/.*)$/.exec(url)
    const path = match?.[2]
    const post = req.method === 'POST'
    const plan = match?.[1] === 'live' && (path === '/api/evaluation/models' || path === '/api/evaluation/plans/preview')
    if (!path || !(post ? plan || write.test(path) : req.method === 'GET' && read.test(path))) return fail(404)

    // Validate the browser-facing origin before translating it to the fixed local service.
    const h = req.headers
    const port = req.socket.localPort
    if (!port || !loopback.has(req.socket.remoteAddress ?? '') || !loopback.has(req.socket.localAddress ?? '')
      || !['localhost','127.0.0.1','[::1]'].some(name => h.host === name + ':' + port)
      || (h['sec-fetch-site'] !== undefined && h['sec-fetch-site'] !== 'same-origin')
      || ((post || h.origin !== undefined) && h.origin !== 'http://' + h.host)
      || Object.keys(h).some(k => k === 'forwarded' || k.startsWith('x-forwarded-'))) return fail(403)

    const mode = match[1]
    const target = mode === 'live' ? live : demo
    if (target === port) return fail(502)
    const headers: Record<string,string> = {}
    const stream = path.endsWith('/events')
    for (const key of stream ? ['authorization','last-event-id'] :
        ['x-routelens','x-csrf','idempotency-key','content-type']) {
      const value = h[key]
      if (typeof value === 'string') headers[key] = value
    }
    if (!stream) {
      const session = h.cookie?.split(/;\s*/).filter(c => c.startsWith('rl_browser='))
      if (session && session.length > 1) return fail(403)
      if (session?.[0]) headers.cookie = session[0]
    }
    if (post) headers.origin = 'http://127.0.0.1:' + target
    const upstream = request({hostname:'127.0.0.1',port:target,path,method:req.method,headers}, reply => {
      const code = reply.statusCode ?? 502
      if (code >= 300 && code < 400) { reply.destroy(); return fail(502) }
      for (const key of ['content-type','retry-after']) {
        const value = reply.headers[key]
        if (value) res.setHeader(key, value)
      }
      const cookie = reply.headers['set-cookie']?.[0]
      if (path === '/api/evaluation/session' && cookie?.startsWith('rl_browser=') && /;\s*Path=\/api\/evaluation(;|$)/i.test(cookie))
        res.setHeader('Set-Cookie', cookie.replace(/Path=\/api\/evaluation/i,'Path=/__rl/'+mode+'/api/evaluation'))
      res.writeHead(code)
      reply.on('error', () => res.destroy())
      reply.pipe(res)
    })
    upstream.setTimeout(stream ? 30000 : 15000, () => upstream.destroy())
    upstream.on('error', () => { if (!res.destroyed) fail(502) })
    res.on('close', () => upstream.destroy())
    req.on('error', () => upstream.destroy())
    req.pipe(upstream)
  }
}
