// @vitest-environment node
import { expect, it } from 'vitest'
import { createServer, type Server } from 'node:http'
import { once } from 'node:events'
import { evaluationProxy } from '../local/evaluation'

async function start(server: Server) {
  server.listen(0, '127.0.0.1')
  await once(server, 'listening')
  const addr = server.address()
  if (!addr || typeof addr === 'string') throw new Error()
  return addr.port
}

it('仅允许本机同源和固定测评路径，隔离模式、Cookie 及来源', async () => {
  const demo = createServer((req,res) => {
    res.setHeader('Set-Cookie','rl_browser=test; Path=/api/evaluation; HttpOnly; SameSite=Strict')
    res.end([req.url,req.headers.origin,req.headers.cookie,req.headers['x-csrf']].join('|'))
  })
  const live = createServer((req,res) => res.end(req.method==='POST'
    ? [req.headers['idempotency-key'],req.headers.authorization,req.headers.cookie].join('|') : 'live'))
  const front = createServer()
  try {
    const port = await start(demo)
    const other = await start(live)
    expect(() => evaluationProxy(port,port)).toThrow()
    const proxy = evaluationProxy(other,port)
    front.on('request',(req,res) => proxy(req,res,()=>res.end()))
    const origin = 'http://127.0.0.1:' + await start(front)
    const base = origin + '/__rl/demo/api/evaluation/'
    const session = await fetch(base+'session')
    expect(session.headers.get('set-cookie')).toBe('rl_browser=test; Path=/__rl/demo/api/evaluation; HttpOnly; SameSite=Strict')
    expect(await (await fetch(origin+'/__rl/live/api/evaluation/session')).text()).toBe('live')
    expect((await fetch(base+'session?key=bad')).status).toBe(404)
    expect((await fetch(base+'tasks',{method:'POST'})).status).toBe(403)
    for (const headers of [new Headers({origin:'https://example.org'}), new Headers({origin,forwarded:'bad'})]) {
      expect((await fetch(base+'tasks',{method:'POST',headers})).status).toBe(403)
    }
    const saved = await fetch(base+'tasks',{method:'POST',headers:{origin,'x-csrf':'test',cookie:'other=x; rl_browser=y'}})
    expect(await saved.text()).toBe('/api/evaluation/tasks|http://127.0.0.1:'+port+'|rl_browser=y|test')
    for (const path of ['models','plans/preview']) {
      const options = {method:'POST',headers:{origin,'idempotency-key':'test',authorization:'blocked',cookie:'rl_browser=x; other=y'}}
      const url = base.replace('/demo/','/live/') + path
      expect(await (await fetch(url,options)).text()).toBe('test||rl_browser=x')
      expect((await fetch(base+path,options)).status).toBe(404)
      expect((await fetch(url+'?bad',options)).status).toBe(404)
      expect((await fetch(url,{...options,headers:{origin,forwarded:'bad'}})).status).toBe(403)
    }
    live.removeAllListeners('request')
    live.on('request',(_req,res)=>res.writeHead(429,{'Content-Type':'application/json'}).end('{"code":"TASK_CAPACITY"}'))
    const rejected=await fetch(origin+'/__rl/live/api/evaluation/tasks',{method:'POST',headers:{origin}})
    expect(rejected.status).toBe(429)
    expect(await rejected.json()).toEqual({code:'TASK_CAPACITY'})
    demo.close()
    demo.closeAllConnections()
    expect((await fetch(base+'session')).status).toBe(502)
  } finally {
    for (const server of [front,live,demo]) if (server.listening) server.close()
  }
})
