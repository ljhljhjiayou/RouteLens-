import { afterEach, expect, it, vi } from 'vitest'
import { mount, flushPromises, enableAutoUnmount } from '@vue/test-utils'
import { createMemoryHistory } from 'vue-router'
import { createAppRouter } from '../src/router'
import App from '../src/App.vue'
import { describe, explain, phase, follow, ms, stages, Failure } from '../src/evaluation'

enableAutoUnmount(afterEach)
afterEach(() => { sessionStorage.clear(); vi.unstubAllGlobals() })
const session={csrf:'csrf',prompt:'固定测试内容',version:1,mode:'live'}
const taskId='aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee'
const row={ taskId, cursor:2, events:[], state:'SUCCEEDED', report:{
  created:'2026-01-01', reason:'OK', used:1, occupied:0,
  measurement:{ firstByteNs:100000000, characterReason:'SINGLE_BATCH', tokenReason:'NO_USAGE' },
}}
it('开发入口直达，旧演示不建立会话，旧真实书签只恢复本人任务', async () => {
  const fetcher = vi.fn().mockResolvedValueOnce(Response.json(session))
    .mockResolvedValueOnce(Response.json(session)).mockResolvedValueOnce(Response.json(row))
  vi.stubGlobal('fetch', fetcher)
  const router = createAppRouter(createMemoryHistory(), true)
  sessionStorage.setItem('rl.current.demo','invalid')
  await router.push('/evaluate')
  const view = mount(App, {global:{plugins:[router]}})
  await flushPromises()
  expect(fetcher.mock.calls[0]?.[0]).toBe('/__rl/live/api/evaluation/session')
  expect(view.text()).not.toMatch(/免费演示|示例报告/)
  await view.get('input[type=password]').setValue('fake')
  await router.push('/evaluate/demo')
  await flushPromises()
  expect(fetcher).toHaveBeenCalledTimes(1)
  expect(view.find('form').exists()).toBe(false)
  expect(view.text()).not.toContain('fake')
  sessionStorage.setItem('rl.current.live',JSON.stringify({key:taskId,taskId,cursor:0}))
  await router.push('/evaluate/live?old=1#test')
  await flushPromises()
  expect(router.currentRoute.value.fullPath).toBe('/evaluate')
  expect(fetcher.mock.calls.map(c=>c[0])).toEqual(['/__rl/live/api/evaluation/session',
    '/__rl/live/api/evaluation/session','/__rl/live/api/evaluation/tasks/'+taskId])
  expect(view.text()).toContain('测评成功')
})

async function page() {
  const router=createAppRouter(createMemoryHistory())
  await router.push('/evaluate')
  const view=mount(App,{global:{plugins:[router]}})
  await flushPromises()
  return {view,router}
}

it('离线可返回介绍页',async()=>{
  vi.stubGlobal('fetch',vi.fn().mockRejectedValue(new Error()))
  const {view,router}=await page()
  expect(view.text()).toContain('不可用')
  expect(view.find('form').exists()).toBe(false)
  await router.push('/')
  await flushPromises()
  expect(view.find('a[href="/evaluate"]').exists()).toBe(true)
})

it('修改计划取消确认，丢失回执只读查单，刷新不重发',async()=>{
  const request=vi.fn().mockResolvedValueOnce(Response.json(session))
    .mockRejectedValueOnce(new Error()).mockResolvedValueOnce(Response.json(row))
    .mockResolvedValueOnce(Response.json(session)).mockResolvedValueOnce(Response.json(row))
  vi.stubGlobal('fetch',request)
  const {view}=await page()
  const [address,model,secret,checkbox]=view.findAll('input')
  await address!.setValue('http://relay.example')
  await model!.setValue('m')
  await secret!.setValue('secret-marker')
  expect(checkbox!.attributes('disabled')).toBeDefined()
  await address!.setValue('https://relay.example/v1')
  await checkbox!.setValue(true)
  await model!.setValue('m:v1')
  expect(view.get('.columns button').attributes('disabled')).toBeDefined()
  await checkbox!.setValue(true)
  const form=view.get('form')
  await Promise.all([form.trigger('submit'),form.trigger('submit')])
  await flushPromises()
  expect(request.mock.calls[2]![0]).toBe('/api/evaluation/submission')
  expect(request.mock.calls[1]![1].headers['Idempotency-Key']).toEqual(request.mock.calls[2]![1].headers['Idempotency-Key'])
  expect(view.text()).toContain('100.0 ms')
  expect(view.text()).toContain('同一批次')
  expect(view.text()).not.toContain('secret-marker')
  expect(Object.keys(JSON.parse(sessionStorage.getItem('rl.current')!)).sort()).toEqual(['cursor','key','taskId'])
  view.unmount()
  expect((await page()).view.text()).toContain('测评成功')
  expect(request.mock.calls.filter(c=>c[1].method==='POST')).toHaveLength(1)
})

it('旧演示服务禁止操作',async()=>{
  vi.stubGlobal('fetch',vi.fn().mockResolvedValueOnce(Response.json({...session,mode:'demo'})))
  const {view}=await page()
  expect(view.find('form,button').exists()).toBe(false)
  expect(view.text()).toContain('不可用')
})

it('回执丢失且查询未确认时不重提',async()=>{
  const request=vi.fn().mockResolvedValueOnce(Response.json(session))
    .mockRejectedValueOnce(new Error()).mockResolvedValueOnce(new Response(null,{status:404}))
  vi.stubGlobal('fetch',request)
  const {view}=await page()
  const [address,model,secret,checkbox]=view.findAll('input')
  await address!.setValue('https://relay.example/v1')
  await model!.setValue('m')
  await secret!.setValue('synthetic')
  await checkbox!.setValue(true)
  await view.get('form').trigger('submit')
  await flushPromises()
  expect(JSON.parse(request.mock.calls[1]![1].body)).toEqual({version:1,confirmed:true,
    root:'https://relay.example/v1',model:'m',secret:'synthetic'})
  expect(view.text()).toContain('受理未确认')
  expect(request).toHaveBeenCalledTimes(3)
})

it('跨块中文、心跳和多行数据', async()=>{
  const bytes=new TextEncoder().encode(': 心跳\r\n\r\nid:1\r\nevent:accepted\r\ndata: {"text":"中",\r\ndata: "elapsedNs":1}\r\n\r\n')
  const body=new ReadableStream({start(c){for(const b of bytes)c.enqueue(Uint8Array.of(b));c.close()}})
  const reader=stages(body)
  expect((await reader.next()).value).toEqual({seq:1,kind:'accepted',elapsedNs:1})
  await expect(reader.next()).rejects.toBeInstanceOf(Failure)
})

it('重复事件去重，跳号退出并核对快照',async()=>{
  const data=[1,1,3].map(i=>'id:'+i+'\nevent:accepted\ndata:{}\n\n').join('')
  vi.stubGlobal('fetch',vi.fn().mockResolvedValueOnce(Response.json({token:'once'})).mockResolvedValueOnce(new Response(data)))
  const accept=vi.fn()
  await follow(taskId,0,'csrf',new AbortController().signal,accept)
  expect(accept).toHaveBeenCalledTimes(1)
})

it.each([204,400,429])('过期重签并处理 %i', async status=>{
  const fetcher=vi.fn().mockResolvedValueOnce(Response.json({token:'1'}))
    .mockResolvedValueOnce(new Response(null,{status:404})).mockResolvedValueOnce(Response.json({token:'2'}))
    .mockResolvedValueOnce(new Response(null,{status,headers:{'Retry-After':'2'}}))
  vi.stubGlobal('fetch',fetcher)
  const promise=follow(taskId,2,'csrf',new AbortController().signal,vi.fn())
  if(status===429) await expect(promise).rejects.toMatchObject({status,delay:2})
  else await promise
  expect(fetcher.mock.calls[3]![1].headers['Last-Event-ID']).toBe('2')
})

it('有限退避、会话过期与离页终止',async()=>{
  vi.useFakeTimers({toFake:['setTimeout','clearTimeout']})
  try {
    sessionStorage.setItem('rl.current',JSON.stringify({key:taskId,taskId,cursor:2}))
    const request=vi.fn().mockResolvedValueOnce(Response.json(session))
      .mockImplementation(()=>Promise.resolve(new Response(null,{status:503})))
    vi.stubGlobal('fetch',request)
    const {view}=await page()
    for (const delay of [1000,2000,4000]) {
      await vi.advanceTimersByTimeAsync(delay)
      await flushPromises()
    }
    expect(request).toHaveBeenCalledTimes(5)
    expect(view.text()).toContain('手动查询')
    request.mockResolvedValueOnce(new Response(null,{status:401}))
    await view.get('.columns button').trigger('click')
    await flushPromises()
    expect(view.text()).toContain('临时身份已失效')
    view.unmount()
    expect(request.mock.calls[1]![1].signal.aborted).toBe(true)
  } finally { vi.useRealTimers() }
})

it('拒绝未知模式，不显示真实表单',async()=>{
  vi.stubGlobal('fetch',vi.fn().mockResolvedValueOnce(Response.json({...session,mode:'other'})))
  const {view}=await page()
  expect(view.find('input').exists()).toBe(false)
  expect(view.text()).toContain('不可用')
})

it('状态与单位',()=>{
  expect(describe('FAILED_RECEIVED','NO_VISIBLE_TEXT')).toBe('无有效正文')
  expect(describe('UNKNOWN','EMPTY_BODY')).toContain('空响应')
  expect(describe('UNKNOWN','INCOMPLETE_STREAM')).toContain('输出中断')
  expect(describe('FAILED_UNSENT','TARGET')).toContain('未发送')
  expect(explain('AUTHENTICATION')).toContain('认证失败')
  expect(explain('OBSERVER_ERROR')).toBe('本地测量异常')
  expect(explain('NO_USAGE')).toBe('未提供可用用量')
  expect(explain('CONFLICT')).toBe('用量冲突')
  expect(ms(null)).toBe('—')
})

it.each([['{"code":"TASK_CAPACITY"}',429,true],['{}',429,false],['{',429,false],
  ['{"code":"TASK_CAPACITY"}',503,false]] as const)('提交回执 %s %i',async(body,status,full)=>{
  const request=vi.fn().mockResolvedValueOnce(Response.json(session))
    .mockResolvedValueOnce(new Response(body,{status})).mockResolvedValueOnce(new Response(null,{status:404}))
  vi.stubGlobal('fetch',request)
  const {view}=await page()
  expect(view.text()).toContain('自动执行')
  const inputs=view.findAll('input')
  for (const [i,v] of ['https://a.example','model','fake-key',true].entries()) await inputs[i]!.setValue(v)
  await view.get('form').trigger('submit')
  await flushPromises()
  expect(sessionStorage.length).toBe(full ? 0 : 1)
  expect(JSON.stringify(sessionStorage)).not.toContain('fake-key')
  expect(request).toHaveBeenCalledTimes(full ? 2 : 3)
  if (full) {
    expect(view.text()).toContain('未受理、未发送')
    expect(view.findAll('input').map(x=>(x.element as HTMLInputElement).value).slice(0,3))
      .toEqual(['https://a.example','model',''])
    expect(view.get('button:not(.secondary)').attributes('disabled')).toBeDefined()
  } else expect(request.mock.calls[2]![0]).toContain('submission')
})

it('排队、断线和旧快照不会覆盖已确认阶段',async()=>{
  vi.useFakeTimers({toFake:['setTimeout','clearTimeout']})
  try {
    const waiting={taskId,cursor:1,state:'QUEUED',events:[{seq:1,kind:'accepted',elapsedNs:null}],report:null}
    expect(phase({...waiting,state:'CLAIMED'})).toBe('已领取')
    expect(phase({...waiting,state:'SENDING'})).toBe('准备发送')
    expect(describe('FAILED_UNSENT','DISPATCH_TIMEOUT')).toContain('派发超时')
    expect(describe('UNKNOWN','DISPATCH_TIMEOUT')).not.toContain('未发送')
    expect(describe('NEED_AUTH',null)).toContain('授权时间不足')
    sessionStorage.setItem('rl.current',JSON.stringify({key:taskId,taskId,cursor:1}))
    let stream!: ReadableStreamDefaultController<Uint8Array>
    const response=()=>new Response(new ReadableStream<Uint8Array>({start(c){stream=c}}))
    const request=vi.fn().mockResolvedValueOnce(Response.json(session)).mockResolvedValueOnce(Response.json(waiting))
      .mockResolvedValueOnce(Response.json({token:'once'})).mockImplementationOnce(response)
      .mockResolvedValueOnce(Response.json(waiting)).mockResolvedValueOnce(Response.json({token:'again'}))
      .mockImplementationOnce(response).mockResolvedValueOnce(Response.json(row))
    vi.stubGlobal('fetch',request)
    const {view}=await page()
    expect(view.text()).toContain('等待执行')
    await view.get('.switcher button').trigger('click')
    await view.get('.switcher button').trigger('click')
    const push=async(seq:number,kind:string)=>{
      stream.enqueue(new TextEncoder().encode('id:'+seq+'\nevent:'+kind+'\ndata:{}\n\n'))
      await flushPromises()
    }
    expect(view.text()).toContain('取消测评')
    await push(2,'sending')
    expect(view.text()).not.toContain('取消测评')
    expect(view.text()).toContain('准备发送')
    await push(3,'first_byte')
    stream.close()
    await flushPromises()
    expect(view.text()).toContain('连接中断')
    await vi.advanceTimersByTimeAsync(1000)
    await flushPromises()
    expect(view.text()).toContain('已收到首字节')
    expect(request.mock.calls[6]![1].headers['Last-Event-ID']).toBe('3')
    await push(3,'first_byte')
    await push(4,'first_text')
    expect(view.text()).toContain('已收到首段有效文本')
    await push(5,'terminal')
    expect(view.text()).toContain('测评成功')
    expect(request.mock.calls.some(c=>c[0].endsWith('/tasks'))).toBe(false)
  } finally { vi.useRealTimers() }
})

it.each(['snapshot','subscription'])('%s 限流只读恢复，上游 429 保留已用次数',async source=>{
  vi.useFakeTimers({toFake:['setTimeout','clearTimeout']})
  try {
    sessionStorage.setItem('rl.current',JSON.stringify({key:taskId,taskId,cursor:1}))
    const request=vi.fn().mockResolvedValueOnce(Response.json(session))
    if (source==='subscription') request.mockResolvedValueOnce(Response.json({...row,state:'QUEUED',report:null}))
    request.mockResolvedValueOnce(Response.json({code:'TASK_CAPACITY'},{status:429}))
      .mockResolvedValueOnce(Response.json({...row,state:'FAILED_RECEIVED',report:{...row.report,reason:'LIMITED',httpStatus:429}}))
    vi.stubGlobal('fetch',request)
    const {view}=await page()
    await vi.advanceTimersByTimeAsync(1000)
    await flushPromises()
    expect(view.text()).toContain('上游限流')
    expect(view.text()).toContain('HTTP 429')
    expect(view.text()).not.toContain('未发送')
    expect(sessionStorage.getItem('rl.current')).toContain(taskId)
    expect(request.mock.calls.some(c=>c[0].endsWith('/tasks'))).toBe(false)
  } finally { vi.useRealTimers() }
})

it.each(['cancel','lost','sending','expired','late'])('跟踪中取消，%s 不重发',async mode=>{
  const queued = {taskId,state:'QUEUED',cursor:1,events:[],report:null}
  const done = {...row,state:'CANCELLED',report:{...row.report,reason:'CANCELLED',used:0}}
  const fetcher = vi.fn().mockResolvedValueOnce(Response.json(session))
    .mockResolvedValueOnce(Response.json(queued)).mockImplementationOnce(()=>new Promise(()=>{}))
  let finish!: (r:Response)=>void
  fetcher.mockImplementationOnce(()=>new Promise<Response>(resolve=>{finish=resolve}))
    .mockResolvedValueOnce(mode==='expired'?new Response(null,{status:401}):Response.json(done))
  vi.stubGlobal('fetch',fetcher)
  sessionStorage.setItem('rl.current',JSON.stringify({key:taskId,taskId,cursor:1}))
  const {view}=await page()
  const button=view.findAll('button').find(b=>b.text()==='取消测评')!
  await Promise.all([button.trigger('click'),button.trigger('click')])
  expect(fetcher.mock.calls[3]![0]).toBe('/api/evaluation/tasks/'+taskId+'/cancel')
  expect(fetcher.mock.calls[3]![1].headers['X-CSRF']).toBe('csrf')
  if (mode==='late') view.unmount()
  finish(mode==='expired'||mode==='lost'?new Response(null,{status:mode==='lost'?503:401}):
    Response.json(mode==='sending'?{...queued,state:'SENDING'}:done))
  await flushPromises()
  if (mode==='late') expect(fetcher).toHaveBeenCalledTimes(4)
  else if (mode==='expired') {
    expect(view.text()).toContain('临时身份已失效')
    expect(fetcher).toHaveBeenCalledTimes(4)
  }
  else if (mode==='sending') expect(view.text()).toContain('可能产生费用')
  else expect(view.text()).toContain('测评已取消，未发送')
  expect(fetcher.mock.calls.filter(c=>c[0].endsWith('/cancel'))).toHaveLength(1)
  expect(fetcher.mock.calls.some(c=>c[0].endsWith('/tasks'))).toBe(false)
  expect(describe('UNKNOWN','CANCELLED')).toBe('结果待核实')
})

it('只有提交键时只查单，收到终态立即隐藏取消并等待报告',async()=>{
  sessionStorage.setItem('rl.current',JSON.stringify({key:taskId,cursor:0}))
  let lookup!: (r:Response)=>void
  let stream!: ReadableStreamDefaultController<Uint8Array>
  const fetcher=vi.fn().mockResolvedValueOnce(Response.json(session))
    .mockImplementationOnce(()=>new Promise<Response>(resolve=>{lookup=resolve}))
    .mockResolvedValueOnce(Response.json({token:'once'}))
    .mockImplementationOnce(()=>new Response(new ReadableStream<Uint8Array>({start(c){stream=c}})))
    .mockImplementationOnce(()=>new Promise(()=>{}))
  vi.stubGlobal('fetch',fetcher)
  const {view}=await page()
  expect(view.text()).not.toContain('取消测评')
  expect(fetcher.mock.calls[1]![0]).toContain('/submission')
  lookup(Response.json({taskId,cursor:1,state:'CLAIMED',events:[],report:null}))
  await flushPromises()
  expect(view.text()).toContain('取消测评')
  stream.enqueue(new TextEncoder().encode('id:2\nevent:terminal\ndata:{}\n\n'))
  await flushPromises()
  expect(view.text()).not.toMatch(/取消测评|已进入发送流程|已取消，未发送/)
  expect(view.text()).toContain('正在核对结果')
  expect(fetcher.mock.calls.at(-1)![0]).toBe('/api/evaluation/tasks/'+taskId)
})
