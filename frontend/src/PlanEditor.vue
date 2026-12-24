<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { api, type Session } from './evaluation'
import { cell, trial, target, protocols, payload, directoryNotice, describePlanError,
  type Directory, type Side, type Row, type Preview } from './planning'
import PlanSummary from './PlanSummary.vue'
import './styles/planning.css'

const tokenFields = ['input','output'] as const
const props = defineProps<{session:Session,base:string}>()
const paired = ref(false)
const sides = computed<Side[]>(()=>paired.value ? ['a','b'] : ['a'])
const ends = reactive({a:target(), b:target()})
const activeEnds = computed(()=>sides.value.map(side=>({side,end:ends[side]})))
function cells(row:Row) { return sides.value.map(side=>({side,c:row[side]})) }
const budget=reactive(trial())
const limits={requests:'请求次数',input:'输入 Token',output:'输出 Token',durationSeconds:'计划时长（秒）'}
const defaults = reactive({input:'',output:''})
let serial = 0
function newRow() { return {id:++serial,a:cell(),b:cell()} }
const rows = ref<Row[]>([newRow()])
const result = ref<Preview>()
const error = ref('')
const waiting = ref(false)
const jobs:Partial<Record<Side|'preview',AbortController>> = {}

function invalidate() {
  jobs.preview?.abort()
  result.value = undefined
  waiting.value = false
  error.value = ''
}
watch([rows,defaults,paired,budget],invalidate,{deep:true,flush:'sync'})
function clearDirectory(side:Side) {
  jobs[side]?.abort()
  Object.assign(ends[side],{confirmed:false, pending:false, ids:[], selected:[], search:'',message:''})
}
function changeTarget(side:Side) {
  clearDirectory(side)
  ends[side].secret = ''
  for (const row of rows.value) row[side] = cell(row[side].model)
}
function changeKey(side:Side) {
  clearDirectory(side)
  invalidate()
  for (const row of rows.value) if (row[side].mode) row[side].stale = true
}
function togglePair() {
  if (paired.value) {
    if (!window.confirm('切换为单端将移除 B 端全部输入，保留 A 端。继续吗？')) return
    changeTarget('b')
    ends.b = target()
    for (const row of rows.value) row.b = cell()
  }
  paired.value = !paired.value
}
async function query(side:Side) {
  const end = ends[side]
  if (end.pending || !end.confirmed || !end.secret || !end.root) return
  clearDirectory(side)
  const job = jobs[side] = new AbortController()
  end.pending = true
  try {
    const request = api<Directory>('models',job.signal,crypto.randomUUID(),props.session.csrf,
      JSON.stringify({root:end.root,protocol:end.protocol,secret:end.secret,confirmed:true}),props.base)
    // 仅用户输入触发换钥，提交后的清空不会撤销本次查询。
    end.secret = ''
    const response = await request
    if (job.signal.aborted) return
    end.ids = response.ids
    end.message = directoryNotice(response)
  } catch (e) {
    if (!job.signal.aborted) end.message = describePlanError(e)+' 可直接手填。'
  } finally {
    if (!job.signal.aborted) { end.pending = false; end.secret = '' }
  }
}
function selectedCount(side:Side) { return rows.value.filter(row=>row[side].model).length }
function matches(side:Side) {
  const end = ends[side]
  return end.ids.filter(id=>id.toLowerCase().includes(end.search.toLowerCase()))
}
function insert(side:Side) {
  const end = ends[side]
  if (selectedCount(side)+end.selected.length>5) {
    end.message = '最多五组，请减少选择。原行已保留。'
    return
  }
  for (const model of end.selected) {
    const empty = rows.value.find(row=>!row[side].model)
    if (empty) empty[side] = cell(model)
    else rows.value.push({...newRow(),[side]:cell(model)})
  }
  end.selected = []
  end.message = '已加入计划，列表可能不完整，请核对模型及用量。'
}
function move(index:number, delta:number) {
  const [row] = rows.value.splice(index,1)
  if (row) rows.value.splice(index+delta,0,row)
}
async function preview() {
  if (waiting.value) return
  invalidate()
  const job = jobs.preview = new AbortController()
  waiting.value = true
  try {
    const body = payload(paired.value,ends,defaults,rows.value,props.session.version,budget)
    const data = await api<Preview>('plans/preview',job.signal,undefined,props.session.csrf,body,props.base)
    if (!job.signal.aborted) result.value = data
  } catch (e) {
    if (!job.signal.aborted) error.value = describePlanError(e)
  } finally {
    if (!job.signal.aborted) waiting.value = false
  }
}
onBeforeUnmount(()=>{
  invalidate()
  for (const side of sides.value) { clearDirectory(side); ends[side] = target() }
  rows.value = []
})
</script>

<template>
  <div class="planner" @keydown.enter.capture="($event.target as HTMLElement).tagName==='INPUT' && $event.preventDefault()">
    <section class="panel">
      <div class="toolbar">
        <h2>{{ paired ? '双端逐行配对' : '单端批量计划' }}</h2>
        <button type="button" class="secondary pair" @click="togglePair">{{ paired ? '切换单端' : '添加对照端 B' }}</button>
      </div>
      <p>最多 5 组，默认每端每组 1 次流式请求。手填无需密钥，仅在本机估算，不会派发或预留额度。退出或刷新会清空草稿。</p>
      <p>固定提示词 · {{ session.prompt }}</p>
      <div :class="{columns:paired}">
        <article v-for="{side,end} in activeEnds" :key="side" :data-end="side">
          <div class="plan">
            <strong>{{ side.toUpperCase() }} 端　·　已选 {{ selectedCount(side) }} / 5</strong>
            <label>API 根地址<input v-model="end.root" autocomplete="off" placeholder="https://relay.example/v1" @input="changeTarget(side)" /></label>
            <label>协议<select v-model="end.protocol" @change="changeTarget(side)">
              <option v-for="(label,key) in protocols" :key="key" :value="key">{{ label }}</option>
            </select></label>
            <details>
              <summary>查询模型目录（可选）</summary>
              <label>临时 API Key<input v-model="end.secret" type="password" autocomplete="new-password" maxlength="8192" @input="changeKey(side)" /></label>
              <label class="consent"><input v-model="end.confirmed" type="checkbox" :disabled="!end.root || !end.secret || end.pending" />
                仅授权向 {{ end.root || '待填根地址' }} 查询一次 {{ protocols[end.protocol] }} 目录，不授权推理。站点可能记录或收费。</label>
              <button type="button" :disabled="!end.confirmed || end.pending" @click="query(side)">{{ end.pending ? '查询中…' : '查询目录' }}</button>
              <p role="status">{{ end.message }}</p>
              <template v-if="end.ids.length">
                <label>本地搜索<input v-model="end.search" autocomplete="off" type="search" /></label>
                <div class="candidates">
                  <label v-for="id in matches(side)" :key="id" class="consent"><input v-model="end.selected" type="checkbox" :value="id" /><bdi>{{ id }}</bdi></label>
                  <p v-if="!matches(side).length">无匹配，请在下方手填。</p>
                </div>
                <button type="button" :disabled="!end.selected.length" @click="insert(side)">按选择顺序加入（{{ end.selected.length }}）</button>
              </template>
            </details>
          </div>
        </article>
      </div>
      <div class="columns">
        <label v-for="key in tokenFields" :key="key">默认预计{{ key==='input'?'输入':'输出' }} Token
          <input v-model="defaults[key]" inputmode="numeric" placeholder="留空为未知" autocomplete="off" />
        </label>
      </div>
      <p>Responses 与 Messages 输出上限 256，Chat 未设置。改变目标或模型会清除对应报价与用量覆盖，请重新核对。</p>
    </section>
    <section v-for="(row,i) in rows" :key="row.id" class="panel group">
      <div class="toolbar">
        <h2>第 {{ i+1 }} 组</h2>
        <button type="button" class="secondary" :disabled="!i" @click="move(i,-1)">上移</button>
        <button type="button" class="secondary" :disabled="i===rows.length-1" @click="move(i,1)">下移</button>
        <button type="button" class="secondary" :disabled="rows.length===1" @click="rows.splice(i,1)">删除组</button>
      </div>
      <div :class="{columns:paired}">
        <article v-for="{side,c} in cells(row)" :key="side" :data-cell="side">
          <div>
            <div class="toolbar">
              <label>{{ side.toUpperCase() }} 端模型 ID<input :value="c.model" placeholder="手填或从目录加入" autocomplete="off" @input="row[side]=cell(($event.target as HTMLInputElement).value)" /></label>
              <button type="button" class="secondary" @click="row[side]=cell()">移除</button>
            </div>
            <details>
              <summary>预计用量与报价 · {{ c.stale?'待核对':c.mode==='PER_CALL'?'按次':c.mode?'每百万 Token':'选填' }}</summary>
              <div class="columns">
                <label>预计输入<input v-model="c.input" inputmode="numeric" :placeholder="defaults.input || '未知'" /></label>
                <label>预计输出<input v-model="c.output" inputmode="numeric" :placeholder="defaults.output || '未知'" /></label>
              </div>
              <label>计价方式<select v-model="c.mode" @change="c.perCall=c.inputPrice=c.outputPrice=''">
                <option value="">暂无报价</option><option value="PER_CALL">按次</option><option value="PER_MILLION">每百万 Token</option>
              </select></label>
              <template v-if="c.mode">
                <label>币种<input v-model="c.currency" placeholder="USD / CNY" maxlength="3" /></label>
                <label v-if="c.mode==='PER_CALL'">每次单价<input v-model="c.perCall" inputmode="decimal" /></label>
                <div v-else class="columns">
                  <label>每百万输入价<input v-model="c.inputPrice" inputmode="decimal" /></label>
                  <label>每百万输出价<input v-model="c.outputPrice" inputmode="decimal" /></label>
                </div>
                <button v-if="c.stale" type="button" @click="c.stale=false">待核对，当前按未知处理 · 确认此报价</button>
              </template>
            </details>
          </div>
        </article>
      </div>
    </section>
    <section class="panel budget">
        <label>测评深度（每端每模型）
          <select v-model="budget.mode" class="depth">
            <option value="">原单次预览</option><option value="QUICK">快速 · 5 位</option>
            <option value="STANDARD">标准 · 20 位</option><option value="DEEP">深度 · 60 位</option>
            <option value="CUSTOM">自定义 · 1–60 位</option>
          </select>
        </label>
        <template v-if="budget.mode">
          <p>请求位只表示计划请求数量，不代表已有题目。填写整份计划的预算上限，仅供试算。</p>
          <div class="columns">
            <label v-if="budget.mode==='CUSTOM'">每格请求位<input v-model="budget.count" inputmode="numeric" /></label>
            <label v-for="(label,key) in limits" :key="key">{{ label }}<input v-model="budget[key]" :name="key" inputmode="numeric" autocomplete="off" /></label>
            <label>计划并发<select v-model="budget.concurrency"><option>1</option><option>2</option></select></label>
          </div>
          <label class="consent"><input v-model="budget.limited" type="checkbox" />限制各币种费用</label>
          <template v-if="budget.limited">
            <div v-for="(entry,i) in budget.amounts" :key="i" class="columns">
              <label>币种<input v-model="entry.currency" maxlength="3" /></label>
              <label>金额上限<input v-model="entry.amount" inputmode="decimal" /></label>
              <button v-if="budget.amounts.length>1" type="button" class="secondary" @click="budget.amounts.splice(i,1)">移除币种</button>
            </div>
            <button type="button" class="secondary" @click="budget.amounts.push({currency:'',amount:''})">添加币种</button>
          </template>
        </template>
    </section>
    <div class="toolbar">
      <button type="button" class="secondary add" :disabled="rows.length>=5" @click="rows.push(newRow())">＋ 添加组</button>
      <button type="button" class="preview" :disabled="waiting" @click="preview">{{ waiting?'估算中…':'预览计划' }} · {{ rows.length*sides.length }} 格</button>
    </div>
    <p v-if="error" role="alert">{{ error }}</p>
    <PlanSummary v-if="result" :plan="result" :ends="ends" />
  </div>
</template>
