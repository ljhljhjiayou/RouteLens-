import { afterEach, expect, it, vi } from 'vitest'
import { mount, flushPromises, enableAutoUnmount } from '@vue/test-utils'
import { createMemoryHistory } from 'vue-router'
import { createAppRouter } from '../src/router'
import App from '../src/App.vue'
import { describe, explain, follow, ms, stages, Failure } from '../src/evaluation'

enableAutoUnmount(afterEach)
afterEach(() => { sessionStorage.clear(); vi.unstubAllGlobals() })
const session={csrf:'csrf',prompt:'固定测试内容',version:1,mode:'live'}
const taskId='aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee'
const row={ taskId, cursor:2, events:[], state:'SUCCEEDED', report:{
  created:'2026-01-01', reason:'OK', used:1, occupied:0,
  measurement:{ firstByteNs:100000000, characterReason:'SINGLE_BATCH', tokenReason:'NO_USAGE' },
}}
it('选择后才建立会话，切换时销毁密钥，服务模式不符时禁止提交', async () => {
  const fetcher = vi.fn()
    .mockResolvedValueOnce(Response.json(session))
    .mockResolvedValueOnce(Response.json(session))
    .mockResolvedValueOnce(Response.json(session))
  vi.stubGlobal('fetch', fetcher)
  const router = createAppRouter(createMemoryHistory(), true)
  await router.push('/evaluate')
  const view = mount(App, {global:{plugins:[router]}})
  await flushPromises()
  expect(fetcher).not.toHaveBeenCalled()
  const password = 'input[type=password]'
  await router.push('/evaluate/live')
  await flushPromises()
  expect(fetcher.mock.calls[0]?.[0]).toBe('/__rl/live/api/evaluation/session')
  await view.get(password).setValue('fake')
  await router.push('/evaluate/demo')
  await flushPromises()
  expect(fetcher.mock.calls[1]?.[0]).toBe('/__rl/demo/api/evaluation/session')
  expect(view.find('form').exists()).toBe(false)
  expect(view.text()).toContain('不可用')
  await router.push('/evaluate/live')
  await flushPromises()
  expect((view.get(password).element as HTMLInputElement).value).toBe('')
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

it('演示拒绝混用真实密钥，无法确认时不重提',async()=>{
  const request=vi.fn().mockResolvedValueOnce(Response.json({...session,mode:'demo'}))
    .mockRejectedValueOnce(new Error()).mockResolvedValueOnce(new Response(null,{status:404}))
  vi.stubGlobal('fetch',request)
  const {view}=await page()
  expect(view.find('input[type=password]').exists()).toBe(false)
  await view.get('input').setValue(true)
  await view.get('form').trigger('submit')
  await flushPromises()
  expect(JSON.parse(request.mock.calls[1]![1].body)).toEqual({version:1,confirmed:true,scenario:'success'})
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
