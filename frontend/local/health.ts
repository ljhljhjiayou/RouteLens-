import { readFileSync } from 'node:fs'
import { createServer } from 'node:net'
import type { IncomingMessage, ServerResponse } from 'node:http'

export const host = '127.0.0.1'
export const path = '/__local/health'
const upstream = '/actuator/health'

function port(key: string, value: string) {
  if (!/^\d{4,5}$/.test(value) || Number(value) < 1024 || Number(value) > 65535) {
    throw new Error('Invalid port: ' + key)
  }
  return Number(value)
}

export function ports(env: Record<string, string | undefined> = process.env) {
  const backend = port('SERVER_PORT', env.SERVER_PORT ?? '8080')
  const frontend = port('RL_FRONTEND_PORT', env.RL_FRONTEND_PORT ?? '5173')
  if (backend === frontend) throw new Error('Duplicate application port: ' + frontend)
  return { backend, frontend }
}

export async function preflight(app: ReturnType<typeof ports>, middleware: number[]) {
  const all = [app.backend, app.frontend, ...middleware]
  const conflict = all.find((p, i) => all.indexOf(p) !== i)
  if (conflict) throw new Error('Duplicate port: ' + conflict)
  for (const p of all) {
    await new Promise<void>((resolve, reject) => {
      const server = createServer()
      server.once('error', () => reject(new Error('Unavailable port: ' + p)))
      server.listen(p, host, () => server.close(() => resolve()))
    })
  }
}

function middlewarePorts() {
  const file = new URL('../../deploy/middleware/.env', import.meta.url)
  const lines = readFileSync(file, 'utf8').split(/\r?\n/)
  return ['MYSQL_PORT','REDIS_PORT','MQ_PORT','ADMIN_PORT'].map(key => {
    const values = lines.filter(line => line.startsWith(key + '='))
    return port(key, values.length === 1 ? values[0]!.slice(key.length + 1) : '')
  })
}

async function probe(address: string, timeout: number) {
  const signal = AbortSignal.timeout(timeout)
  try {
    const res = await fetch(address, { signal, redirect: 'error', cache: 'no-store' })
    const type = res.headers.get('content-type')?.split(';')[0]?.trim()
    if (res.status !== 200 || !/^application\/(?:[\w.+-]+\+)?json$/i.test(type ?? '')) {
      await res.body?.cancel()
      return 502
    }
    const data = JSON.parse(await res.text())
    return data?.status === 'UP' && Object.keys(data).length === 1 ? data as {status: 'UP'} : 502
  } catch {
    return signal.aborted ? 504 : 502
  }
}

const origin = (p: number) => 'http://' + host + ':' + p

export function healthMiddleware(backend: number, timeout = 4000) {
  return async (req: IncomingMessage, res: ServerResponse, next: () => void) => {
    const url = req.url ?? ''
    if (!/^\/__local(?:[/?]|$)/.test(url)) return next()
    res.setHeader('Cache-Control', 'no-store')
    res.setHeader('Content-Type', 'application/json')
    if (url.includes('?')) res.statusCode = 400
    else if (url !== path) res.statusCode = 404
    else if (req.method !== 'GET') res.statusCode = 405
    else {
      const result = await probe(origin(backend) + upstream, timeout)
      if (typeof result !== 'number') {
        res.end(JSON.stringify(result))
        return
      }
      res.statusCode = result
    }
    res.end('{"error":"local check failed"}')
  }
}

export async function check(app: ReturnType<typeof ports>, timeout = 5000) {
  const targets = [
    ['direct', origin(app.backend) + upstream],
    ['proxy', origin(app.frontend) + path],
  ] as const
  const results = await Promise.all(targets.map(async ([stage, url]) => {
    const status = await probe(url, timeout)
    const ok = typeof status !== 'number'
    console.log(stage, url, ok ? 'OK' : status === 504 ? 'TIMEOUT' : 'FAILED')
    return ok
  }))
  return results.every(Boolean) ? 0 : 1
}

if (import.meta.main) {
  try {
    const app = ports()
    if (process.argv[2] === 'preflight') {
      await preflight(app, middlewarePorts())
      console.log('Ports available', app)
    } else {
      process.exitCode = await check(app)
    }
  } catch (error) {
    console.error(error instanceof Error ? error.message : 'Local configuration failed')
    process.exitCode = 1
  }
}
