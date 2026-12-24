<script setup lang="ts">
import { names, protocols, type Preview, type Side, type Totals } from './planning'
defineProps<{plan:Preview,ends:Record<Side,{root:string}>}>()

function totals(t:Totals) {
  const money = Object.entries(t.known).map(([currency,n])=>n+' '+currency).join(' / ')
  const complete = !t.unknown && Object.keys(t.known).length===1
  function tokens(value:number, missing:number) {
    if (missing === t.requests) return '未知'
    return missing ? '已知 '+value+'（缺 '+missing+' 项）' : String(value)
  }
  return [t.requests+' 次', '输入 '+tokens(t.input,t.missingInput), '输出 '+tokens(t.output,t.missingOutput),
    money ? (complete ? '预计总额 ' : '已知小计 ')+money : '费用未知', '未知 '+t.unknown+' 项'].join(' · ')
}
function units(value:number|null, inherited:boolean) {
  return value===null?'未知':value+(inherited?'（默认）':'（单格）')
}
</script>

<template>
  <section class="panel summary" aria-live="polite">
    <small>PREVIEW　/　V{{ plan.planVersion }}</small>
    <h2>计划预览 · 未派发，未预留额度</h2>
    <strong>{{ totals(plan.total) }}</strong>
    <p v-for="(sum,side) in plan.sides" :key="side">{{ side.toUpperCase() }} 端 · {{ sum && totals(sum) }}</p>
    <p>服务端估算于 {{ new Date(plan.estimatedAt).toLocaleString() }}。用量与报价均为用户手填，不含目录费用，不代表实际扣费或费用上限。</p>
    <p>流式 · 提示词 v{{ plan.promptVersion }} · {{ plan.prompt }}</p>
    <p>协议参数可能不同，目录与计划不能证明模型来源、可用性或性能。</p>
    <article v-for="group in plan.groups" :key="group.group" class="plan">
      <strong>第 {{ group.group }} 组 · {{ totals(group.summary) }}</strong>
      <p v-if="group.duplicate">重复组，已独立计次。</p>
      <p v-if="group.sameTarget">两端目标与协议相同，对照意义有限。</p>
      <div :class="{columns:group.items.length>1}">
        <div v-for="item in group.items" :key="item.side">
          <h3>{{ item.side.toUpperCase() }} · <bdi>{{ item.model }}</bdi></h3>
          <p>{{ ends[item.side].root }} · {{ protocols[item.protocol] }} × {{ item.requests }}</p>
          <p>输出上限 {{ item.outputLimit ?? '未设置' }} · 预计输入 {{ units(item.input,item.inheritedInput) }} / 输出 {{ units(item.output,item.inheritedOutput) }} Token</p>
          <p v-if="item.quote.mode==='PER_CALL'">每次 {{ item.quote.perCall ?? '未知' }} {{ item.quote.currency }}</p>
          <p v-if="item.quote.mode==='PER_MILLION'">每百万 Token · 输入 {{ item.quote.inputPrice ?? '未知' }} / 输出 {{ item.quote.outputPrice ?? '未知' }} {{ item.quote.currency }}</p>
          <b v-if="item.quote.amount!==null">{{ item.quote.amount }} {{ item.quote.currency }}</b>
          <b v-else>费用未知 · 缺少{{ item.quote.missing.map(k=>names[k]).join('、') }}</b>
        </div>
      </div>
    </article>
  </section>
</template>
