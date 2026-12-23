<script setup lang="ts">
import { computed } from 'vue'
import { useRoute } from 'vue-router'
import EvaluationView from './EvaluationView.vue'

const route = useRoute()
const mode = computed(() => {
  const value = route.params.mode
  return value === 'live' || value === 'demo' ? value : undefined
})
const choices = [
  { id: 'demo', name: '免费演示', cost: '无需密钥 · 不计费', detail: '用模拟数据体验正常响应、无有效正文、零字节和输出中断，查看各场景的进度与报告。' },
  { id: 'live', name: '真实测评', cost: '需要 API Key · 可能计费', detail: '填写 API 根地址、模型和临时密钥。确认后最多发起一次请求，测量首字节、首段文本和输出速度。' },
]
</script>

<template>
  <div v-if="!mode" class="bench">
    <div class="intro"><div><small>ROUTELENS　/　单次线路测评</small><h1>选择测评模式</h1></div></div>
    <div class="columns">
      <RouterLink v-for="item in choices" :key="item.id" :to="'/evaluate/' + item.id" class="panel choice">
        <small :class="item.id">{{ item.cost }}</small>
        <h2>{{ item.name }}</h2>
        <p>{{ item.detail }}</p>
        <strong>进入{{ item.name }}　→</strong>
      </RouterLink>
    </div>
  </div>
  <template v-else>
    <nav aria-label="切换测评模式">
      <RouterLink v-for="item in choices" :key="item.id" :to="'/evaluate/' + item.id">{{ item.name }}</RouterLink>
      <span>切换不会取消已提交的任务</span>
    </nav>
    <EvaluationView :key="mode" :mode="mode" />
  </template>
</template>

<style scoped>
.bench .columns { align-items: stretch; }
.choice { display:flex; flex-direction:column; color:var(--ink); text-decoration:none; }
.choice:hover, .choice:focus-visible { border-color:var(--teal); box-shadow:0 8px 24px #102a3a0c; }
.choice h2 { margin:16px 0 10px; font-size:26px; }
.choice strong { margin-top:auto; padding-top:16px; color:var(--teal); }
.choice .live { color:#92510a; }
nav { justify-content:flex-start; flex-wrap:wrap; margin-bottom:16px; }
nav a { padding:10px 16px; border-radius:10px; text-decoration:none; font-weight:600; }
.router-link-active { color:white; background:var(--teal); }
nav span { color:#506475; font-size:14px; }
</style>
