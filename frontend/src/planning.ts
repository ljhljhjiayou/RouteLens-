import { Failure } from './evaluation'

export type Side = 'a' | 'b'
export const protocols = { CHAT:'Chat Completions', RESPONSES:'Responses', MESSAGES:'Messages' }
export function target() {
  return { root:'', protocol:'CHAT' as keyof typeof protocols, secret:'', confirmed:false,
    ids:[] as string[], selected:[] as string[], search:'', message:'', pending:false }
}
export function cell(model = '') {
  return { model, input:'', output:'', mode:'', currency:'', perCall:'', inputPrice:'', outputPrice:'', stale:false }
}
type Cell = ReturnType<typeof cell>
export type Row = { id:number } & Record<Side, Cell>
export type Directory = { ids:string[], status:string, reason:string }
const notices:Record<string,string> = {
  AVAILABLE:'已获取当前页，列表可能不完整', PARTIAL:'仅部分候选可用', EMPTY:'目录为空',
  UNSAFE:'响应含敏感信息，已拦截', INVALID:'目录格式无效', ALREADY_HANDLED:'查询已处理，请重新确认',
  AUTHENTICATION:'认证失败', FORBIDDEN:'无访问权限', TIMEOUT:'目录超时', TOO_LARGE:'目录过大',
  LIMITED:'上游限流', NOT_FOUND:'上游未提供目录',
}
export function directoryNotice(result: Directory) {
  return (notices[result.status] ?? notices[result.reason] ?? '目录不可用') + '，可手填模型。'
}
export const names:Record<string,string> = {
  depth:'测评深度', count:'自定义数量', budget:'预算', requests:'次数', durationSeconds:'总时长', concurrency:'计划并发', amounts:'币种上限',
  currency:'币种', mode:'计价方式', perCall:'按次价', inputPrice:'输入价', outputPrice:'输出价',
  input:'预计输入', output:'预计输出', root:'根地址', model:'模型 ID', protocol:'协议',
  a:'A 端', b:'B 端', defaults:'默认用量', quote:'报价', rows:'分组',
}
export function describePlanError(e:unknown) {
  if (e instanceof Failure) {
    if (e.status === 409) return '版本已更新，请刷新页面重新填写。'
    if (e.status === 413) return '请求超过 65,536 字节，请缩短输入。'
    if (e.status === 429) return '查询繁忙，请稍后重新确认。'
    if (e.status === 400) {
      const field = e.field?.split('.').map(k => /^[0-4]$/.test(k) ? '第 '+(Number(k)+1)+' 组' :
        Object.hasOwn(names,k) ? names[k] : '').join(' ')
      return (field || '请求参数') + ' 无效，请核对填写内容。'
    }
  }
  return '请求未完成，请检查本机服务版本和会话。'
}

function usage(values:{input:string, output:string}, label:string) {
  function count(key:'input'|'output') {
    const value = values[key]
    if (!value) return
    if (!/^\d+$/.test(value) || Number(value)>1e9) throw new Failure(400,0,label+'.'+key)
    return Number(value)
  }
  return {input:count('input'),output:count('output')}
}
export function trial() {
  return {mode:'',count:'',requests:'',input:'',output:'',durationSeconds:'',concurrency:'1',limited:false,
    amounts:[{currency:'USD',amount:''}]}
}
function expand(t:ReturnType<typeof trial>) {
  if (!t.mode) return {planVersion:1}
  function number(value:string,path:string) {
    if (!/^\d+$/.test(value) || !Number.isSafeInteger(Number(value))) throw new Failure(400,0,path)
    return Number(value)
  }
  const amounts:Record<string,string>=Object.create(null)
  if (t.limited) for (const {currency,amount} of t.amounts) {
    if (!/^[A-Z]{3}$/.test(currency) || currency in amounts) throw new Failure(400,0,'budget.amounts')
    amounts[currency]=amount
  }
  return {planVersion:2,depth:{mode:t.mode,count:t.mode==='CUSTOM'?number(t.count,'depth.count'):undefined},
    budget:{requests:number(t.requests,'budget.requests'),input:number(t.input,'budget.input'),
      output:number(t.output,'budget.output'),durationSeconds:number(t.durationSeconds,'budget.durationSeconds'),
      concurrency:number(t.concurrency,'budget.concurrency'),amounts:t.limited?amounts:undefined}}
}
export function payload(paired:boolean, ends:Record<Side,ReturnType<typeof target>>,
                        defaults:{input:string,output:string}, rows:Row[], version:number,t=trial()) {
  function endpoint({root,protocol}:ReturnType<typeof target>) { return {root,protocol} }
  function item(c:Cell, path:string) {
    const quote = c.stale || !c.mode ? undefined : {
      mode:c.mode, currency:c.currency || undefined,
      ...(c.mode==='PER_CALL' ? {perCall:c.perCall || undefined}
        : {inputPrice:c.inputPrice || undefined, outputPrice:c.outputPrice || undefined}),
    }
    return {model:c.model,...usage(c,path),quote}
  }
  return JSON.stringify({...expand(t),promptVersion:version,mode:paired?'PAIRED':'SINGLE',
    a:endpoint(ends.a),b:paired?endpoint(ends.b):undefined,defaults:usage(defaults,'defaults'),
    rows:rows.map((row,i)=>({a:item(row.a,'rows.'+i+'.a'),b:paired?item(row.b,'rows.'+i+'.b'):undefined}))})
}
export type Totals = { requests:number, input:number, output:number, missingInput:number, missingOutput:number,
  known:Record<string,string>, unknown:number }
type Item = {range?:{first:number,last:number,subtotal:string|null,missing:string[]},side:Side,protocol:keyof typeof protocols,model:string,requests:number,outputLimit:number|null,
  input:number|null,output:number|null,inheritedInput:boolean,inheritedOutput:boolean,
  quote:{mode:string|null,currency:string|null,perCall:string|null,inputPrice:string|null,outputPrice:string|null,
    amount:string|null,missing:string[]}}
export type Preview = {check?:{minimumSeconds:number,limits:{amounts:Record<string,string>,durationSeconds:number,concurrency:number},gaps:Record<string,string>},planVersion:number,promptVersion:number,prompt:string,estimatedAt:string,
  groups:{group:number,items:Item[],duplicate:boolean,sameTarget:boolean,summary:Totals}[],
  sides:Partial<Record<Side,Totals>>,total:Totals}
