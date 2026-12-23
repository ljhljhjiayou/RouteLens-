// @vitest-environment node
import { createServer, type RequestListener, type Server } from 'node:http'
import { once } from 'node:events'
import { afterEach, expect, it, vi } from 'vitest'
import { check, healthMiddleware, host, path, ports, preflight } from '../local/health'

const servers: Server[] = []
async function listen(handler: RequestListener) {
  const server = createServer(handler)
  servers.push(server)
  server.listen(0, host)
  await once(server, 'listening')
  const address = server.address()
  if (!address || typeof address === 'string') throw Error('missing port')
  return address.port
}
afterEach(() => {
  for (const server of servers.splice(0)) {
    server.close()
    server.closeAllConnections()
  }
  vi.restoreAllMocks()
})
const up = '{"status":"UP"}'
const valid: RequestListener = (_, res) => {
  res.setHeader('Content-Type','application/json')
  res.end(up)
}
async function proxy(port: number, ms?: number) {
  const middleware = healthMiddleware(port, ms)
  const frontend = await listen((req, res) => middleware(req, res, () => res.end('page')))
  return 'http://' + host + ':' + frontend
}

it('parses defaults and session overrides and rejects invalid ports', async () => {
  expect(ports({})).toEqual({ backend:8080, frontend:5173 })
  expect(ports({SERVER_PORT:'18080',RL_FRONTEND_PORT:'5174'})).toEqual({backend:18080,frontend:5174})
  for (const value of ['', 'abc','1023','65536','1.5',' 8080']) {
    expect(()=>ports({SERVER_PORT:value})).toThrow('SERVER_PORT')
    expect(()=>ports({RL_FRONTEND_PORT:value})).toThrow('RL_FRONTEND_PORT')
  }
  expect(()=>ports({SERVER_PORT:'5173'})).toThrow('Duplicate')
  await expect(preflight(ports({}),[8080])).rejects.toThrow('Duplicate')
})
it('leaves the old healthy process alone', async () => {
  const backend = await listen(valid)
  await expect(preflight({backend,frontend:5173},[])).rejects.toThrow('Unavailable')
  expect(await (await fetch('http://'+host+':'+backend)).text()).toBe(up)
})
it('only forwards the exact GET without browser credentials', async () => {
  const requests: unknown[] = []
  const url = await proxy(await listen((req,res)=>{
    requests.push([req.method,req.url,req.headers.cookie,req.headers.authorization])
    valid(req,res)
  }))
  const ok = await fetch(url+path,{headers:{Cookie:'private',Authorization:'private'}})
  expect(await ok.text()).toBe(up)
  expect(ok.headers.get('cache-control')).toBe('no-store')
  for (const [suffix,method,status] of [
    [path+'?url=https://example.org','GET',400], [path,'POST',405],
    ['/__local/actuator/env','GET',404], [path+'/','GET',404],
  ] as const) {
    const res = await fetch(url+suffix,{method})
    expect(res.status).toBe(status)
    expect(res.headers.get('content-type')).toBe('application/json')
  }
  expect(await (await fetch(url+'/actuator/env')).text()).toBe('page')
  expect(requests).toEqual([['GET','/actuator/health',undefined,undefined]])
})
it('distinguishes timeout from refusal', async () => {
  const backend = await listen(()=>{})
  const url = await proxy(backend,100)
  expect((await fetch(url+path)).status).toBe(504)
  servers[0]!.close()
  expect((await fetch(url+path)).status).toBe(502)
})
it.each([
  [200,'application/json',up,0],
  [200,'application/vnd.spring-boot.actuator.v3+json; charset=utf-8',up,0],
  [200,'text/html','<html>private</html>',1],
  [200,'application/json','',1],
  [200,'application/json','{}',1],
  [200,'application/json','{"status":"UP","extra":"private"}',1],
  [200,'application/json','{"status":"DOWN"}',1],
  [302,'application/json',up,1],
  [503,'application/json',up,1],
] as const)('validates %i %s %s',async(status,type,body,exit)=>{
  const log = vi.spyOn(console,'log').mockImplementation(()=>{})
  const backend = await listen(valid)
  const frontend = await listen((_,res)=>{
    res.writeHead(status,{'Content-Type':type,Location:'http://'+host+':'+backend})
    res.end(body)
  })
  expect(await check({backend,frontend})).toBe(exit)
  expect(log).toHaveBeenCalledWith('direct',expect.any(String),'OK')
  expect(log).toHaveBeenCalledWith('proxy',expect.any(String),exit?'FAILED':'OK')
  expect(JSON.stringify(log.mock.calls)).not.toContain('private')
})
it('reports a hung backend independently',async()=>{
  const log=vi.spyOn(console,'log').mockImplementation(()=>{})
  expect(await check({backend:await listen(()=>{}),frontend:await listen(valid)},200)).toBe(1)
  expect(log).toHaveBeenCalledWith('direct',expect.any(String),'TIMEOUT')
})
