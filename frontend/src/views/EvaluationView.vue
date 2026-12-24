<script setup lang="ts">
import { computed, ref, watch, nextTick } from 'vue'
import PlanEditor from '../PlanEditor.vue'
import { useEvaluation } from '../useEvaluation'
import { describe, explain, ms, phase } from '../evaluation'
import '../styles/evaluation.css'

const props = defineProps<{ mode?: 'live' | 'demo' }>()
const { session, snapshot, intent, root, model, secret, scenario, confirmed, busy, offline, message,
  demo, errors, invalid, submit, observe, reset } = useEvaluation(props.mode)
const planning = ref(false)
function switchView() {
  secret.value = ''
  confirmed.value = false
  planning.value = !planning.value
}
const report = computed(() => snapshot.value?.report)
const metrics = computed(() => report.value?.measurement)
const heading = ref<HTMLElement>()
const touched = ref<Record<string, boolean>>({})
const phases: Record<string,string> = {
  accepted:'任务已受理', sending:'准备发送', first_byte:'收到首字节', first_text:'收到首段有效文本', terminal:'已完成结算',
}
const samples: Record<string,string> = {
  success:'正常响应', empty:'完整结束 · 无有效正文', zero:'空响应 · 零字节', interrupted:'输出中断',
}
watch(report, async value => { if (value) { await nextTick(); heading.value?.focus() } })
function again() { touched.value={}; reset() }
</script>

<template>
  <div class="bench">
    <div class="intro">
      <div><small>ROUTELENS　/　{{ planning ? 'PLAN' : 'CHAT COMPLETIONS' }}</small><h1>{{ planning ? '模型与费用预览' : '单次线路测评' }}</h1></div>
      <span v-if="session" class="mode">{{ demo ? '模拟演示 · 不产生模型费用' : '真实线路 · 可能产生费用' }}</span>
    </div>
    <nav v-if="session && !demo && !offline" class="switcher">
      <button type="button" class="secondary" @click="switchView">{{ planning ? '退出计划并清空草稿 · 返回单次测评' : '批量与双端计划 · 手填预览无需密钥' }}</button>
      <p v-if="planning && intent">原单次任务仍保留，可返回查看进度。</p>
    </nav>
    <section v-if="offline || !session" class="panel" role="status">
      <h2>{{ message }}</h2>
      <p v-if="offline && mode">请确认{{ mode === 'demo' ? '免费演示' : '真实测评' }}服务已启动，允许浏览器会话存储后刷新页面。也可以切换到另一种模式。</p>
      <p v-else-if="offline">按演示指南启动免费演示，或在本机启用任务、进度和测评服务后，从后端同源地址打开 /evaluate。请允许会话存储。</p>
      <RouterLink to="/">返回首页</RouterLink>
    </section>
    <PlanEditor v-else-if="planning && !demo" :session="session" :base="mode ? '/__rl/live' : ''" />
    <div v-else class="columns">
      <div>
        <form v-if="!intent" class="panel" autocomplete="off" @submit.prevent="submit" @keydown.enter="!demo && ($event.target as HTMLElement).tagName==='INPUT' && $event.preventDefault()">
          <h2>{{ demo ? '选择演示场景' : '填写线路信息' }}</h2>
          <label v-if="demo">模拟上游
            <select v-model="scenario"><option v-for="(name,id) in samples" :key="id" :value="id">{{ name }}</option></select>
          </label>
          <template v-else>
            <label>API 根地址
              <input v-model="root" required maxlength="2048" placeholder="https://relay.example/v1" aria-describedby="root-error" @blur="touched.root=true" />
            </label>
            <span id="root-error">{{ touched.root ? errors.root : '' }}</span>
            <label>模型 ID
              <input v-model="model" required maxlength="65536" placeholder="保留版本与分组后缀" aria-describedby="model-error" @blur="touched.model=true" />
            </label>
            <span id="model-error">{{ touched.model ? errors.model : '' }}</span>
            <label>临时 API Key
              <input v-model="secret" type="password" autocomplete="new-password" required maxlength="8192" placeholder="仅用于本次请求" aria-describedby="secret-error" @blur="touched.secret=true" />
            </label>
            <span id="secret-error">{{ touched.secret ? errors.secret : '' }}</span>
          </template>
          <div class="plan">
            <strong>请求预览　·　流式</strong>
            <p v-if="demo">本机模拟线路 / demo-v1 · {{ samples[scenario] }}</p>
            <p v-else>{{ errors.root ? '待填写地址' : root }} · {{ model || '待填写模型' }}</p>
            <p>{{ session.prompt }}</p>
            <b>最多 1 次请求 · 不自动重试</b>
          </div>
          <p v-if="!demo">任务可能排队。受理后，授权时间充足时会自动执行，可能产生费用。关闭页面不会取消任务。授权时间不足时不会发送。</p>
          <label class="consent">
            <input v-model="confirmed" type="checkbox" :disabled="invalid" />
            {{ demo ? '已核对场景与固定提示词' : '我有权使用此线路，已核对计划并同意可能产生的费用，实际扣费以上游账单为准。' }}
          </label>
          <button :disabled="!confirmed || invalid || busy">{{ demo ? '运行免费演示' : '确认并发起一次测评' }}</button>
          <p v-if="message" role="alert">{{ message }}</p>
        </form>
        <section v-else class="panel">
          <h2>执行进度</h2>
          <p class="mono">{{ intent.taskId || '等待受理回执' }}</p>
          <strong v-if="snapshot && !report">{{ phase(snapshot) }}</strong>
          <ol aria-live="polite">
            <li v-for="event in snapshot?.events" :key="event.seq">
              {{ phases[event.kind] }} <b>{{ ms(event.elapsedNs) }}</b>
            </li>
          </ol>
          <p role="status">{{ message }}</p>
          <button v-if="!busy && !report" @click="observe()">查询原任务</button>
          <button v-if="!busy" class="secondary" @click="again">{{ report ? '开始新测评' : '放弃跟踪，返回表单' }}</button>
          <p v-if="!report">离开页面不会取消已提交的任务。再次测评可能重复计费。</p>
        </section>
      </div>
      <section v-if="report && metrics && snapshot" class="panel results">
        <small>单次报告　/　样本量 1</small>
        <h2 ref="heading" tabindex="-1" :class="{warn:snapshot.state!=='SUCCEEDED'}">{{ describe(snapshot.state,report.reason) }}</h2>
        <p v-if="snapshot.state === 'NEED_AUTH' || (snapshot.state === 'FAILED_UNSENT' && report.reason === 'DISPATCH_TIMEOUT')">如需再次测评，请重新授权并确认。</p>
        <p v-else-if="report.reason !== 'OK'">{{ explain(report.reason) }}。{{ report.occupied ? '仅保留部分证据，请核对上游记录，避免重复请求。' : '请核对线路配置与上游状态。' }}</p>
        <p>{{ new Date(report.created).toLocaleString() }}　HTTP {{ report.httpStatus ?? '—' }}</p>
        <dl class="times">
          <div><dt>首字节 TTFB</dt><dd>{{ ms(metrics.firstByteNs) }}</dd></div>
          <div><dt>首文本 TTFT</dt><dd>{{ ms(metrics.firstTextNs) }}</dd></div>
          <div><dt>末文本时间</dt><dd>{{ ms(metrics.lastTextNs) }}</dd></div>
          <div><dt>结束耗时</dt><dd>{{ ms(metrics.endNs) }}</dd></div>
        </dl>
        <dl class="rows">
          <dt>可见字符/秒</dt><dd>{{ metrics.charactersPerSecond?.toFixed(2) ?? '— ' + explain(metrics.characterReason) }}</dd>
          <dt>估算 Token/秒</dt><dd>{{ metrics.estimatedTokensPerSecond?.toFixed(2) ?? '— ' + explain(metrics.tokenReason) }}</dd>
          <dt>上游完成 / 总 Token</dt><dd>{{ metrics.completionTokens ?? '—' }} / {{ report.totalTokens ?? '—' }}</dd>
          <dt>任务请求额度</dt><dd>已用 {{ report.used }} · 待核实 {{ report.occupied }}</dd>
        </dl>
        <p>Token 速度按上游自报用量估算，包含首段等待。— 表示未观测或依据不足。请求次数不等于实际扣费。</p>
      </section>
      <aside v-else class="panel guide">
        <small>单次报告　/　样本量 1</small>
        <h2>{{ intent ? '等待任务结算' : '本次会测量什么？' }}</h2>
        <h3>响应时间</h3><p>分别记录收到首字节和读到首段有效文本的时间。</p>
        <h3>输出速度</h3><p>按可见字符计算。只有用量可信时才提供 Token 速度估算。</p>
        <h3>请求结果</h3><p>区分有效回答、空响应和输出中断。单次结果不能证明线路来源或长期稳定性。</p>
      </aside>
    </div>
  </div>
</template>
