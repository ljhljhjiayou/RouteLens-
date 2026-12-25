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

it('仅允许本机同源和固定测评路径，拒绝旧演示路径、Cookie 及来源', async () => {
  let calls=0
  const live = createServer((req,res) => {
    calls++
    if (req.url?.endsWith('/models') || req.url?.endsWith('/preview'))
      return res.end([req.headers['idempotency-key'],req.headers.authorization,req.headers.cookie].join('|'))
    if (req.url?.endsWith('/events'))
      return res.end([req.headers.authorization,req.headers['last-event-id'],req.headers.cookie].join('|'))
    if (req.url?.endsWith('/submission')) return res.writeHead(302,{Location:'/'}).end()
    res.setHeader('Set-Cookie','rl_browser=test; Path=/api/evaluation; HttpOnly; SameSite=Strict')
    res.end([req.url,req.headers.origin,req.headers.cookie,req.headers['x-csrf']].join('|'))
  })
  const front = createServer()
  try {
    const port = await start(live)
    expect(() => evaluationProxy(0)).toThrow()
    const proxy = evaluationProxy(port)
    front.on('request',(req,res) => proxy(req,res,()=>res.end()))
    const origin = 'http://127.0.0.1:' + await start(front)
    const base = origin + '/__rl/live/api/evaluation/'
    const old = origin + '/__rl/demo/api/evaluation/'
    for (const path of ['session','tasks','models','plans/preview']) {
      expect((await fetch(old+path,{method:path==='session'?'GET':'POST',headers:{origin}})).status).toBe(404)
    }
    expect(calls).toBe(0)
    const session = await fetch(base+'session')
    expect(session.headers.get('set-cookie')).toBe('rl_browser=test; Path=/__rl/live/api/evaluation; HttpOnly; SameSite=Strict')
    expect((await fetch(base+'submission')).status).toBe(502)
    const stream=origin+'/__rl/live/api/tasks/aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee/events'
    const headers={authorization:'Bearer synthetic','last-event-id':'2',cookie:'rl_browser=x'}
    expect(await (await fetch(stream,{headers})).text()).toBe('Bearer synthetic|2|')
    expect((await fetch(stream.replace('/live/','/demo/'),{headers})).status).toBe(404)
    expect((await fetch(base+'session?key=bad')).status).toBe(404)
    expect((await fetch(base+'tasks',{method:'POST'})).status).toBe(403)
    for (const headers of [new Headers({origin:'https://example.org'}), new Headers({origin,forwarded:'bad'})]) {
      expect((await fetch(base+'tasks',{method:'POST',headers})).status).toBe(403)
    }
    const cancel = base+'tasks/aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee/cancel'
    const post = {method:'POST',headers:{origin,'x-csrf':'test',cookie:'other=x; rl_browser=y'}}
    expect(await (await fetch(cancel,post)).text()).toBe(cancel.slice(cancel.indexOf('/api/'))+'|http://127.0.0.1:'+port+'|rl_browser=y|test')
    expect((await fetch(cancel)).status).toBe(404)
    for (const bad of [cancel+'?x',cancel+'/',cancel.replace('aaaaaaaa','bad')])
      expect((await fetch(bad,post)).status).toBe(404)
    for (const headers of [new Headers({origin:'https://example.org'}),new Headers({origin,forwarded:'bad'})])
      expect((await fetch(cancel,{method:'POST',headers})).status).toBe(403)
    const saved = await fetch(base+'tasks',{method:'POST',headers:{origin,'x-csrf':'test',cookie:'other=x; rl_browser=y'}})
    expect(await saved.text()).toBe('/api/evaluation/tasks|http://127.0.0.1:'+port+'|rl_browser=y|test')
    for (const path of ['models','plans/preview']) {
      const options = {method:'POST',headers:{origin,'idempotency-key':'test',authorization:'blocked',cookie:'rl_browser=x; other=y'}}
      const url = base + path
      expect(await (await fetch(url,options)).text()).toBe('test||rl_browser=x')
      expect((await fetch(old+path,options)).status).toBe(404)
      expect((await fetch(url+'?bad',options)).status).toBe(404)
      expect((await fetch(url,{...options,headers:{origin,forwarded:'bad'}})).status).toBe(403)
    }
    live.removeAllListeners('request')
    live.on('request',(_req,res)=>res.writeHead(429,{'Content-Type':'application/json'}).end('{"code":"TASK_CAPACITY"}'))
    const rejected=await fetch(origin+'/__rl/live/api/evaluation/tasks',{method:'POST',headers:{origin}})
    expect(rejected.status).toBe(429)
    expect(await rejected.json()).toEqual({code:'TASK_CAPACITY'})
    live.close()
    live.closeAllConnections()
    expect((await fetch(base+'session')).status).toBe(502)
  } finally {
    for (const server of [front,live]) if (server.listening) server.close()
  }
})
