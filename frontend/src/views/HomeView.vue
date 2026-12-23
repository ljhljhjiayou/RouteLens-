<script setup lang="ts">
const dimensions = [
  ['来源线索', '对照模型声明与实际响应，查找线路来源不一致的迹象。'],
  ['模型能力', '用相同的推理和指令任务，比较模型回答的质量。'],
  ['服务稳定性', '观察不同时段的响应速度、超时和错误频率。'],
  ['计费透明度', '对照用量、标价与实际扣费，找出费用差异。'],
]
</script>

<template>
  <section class="hero">
    <div>
      <small>ROUTELENS &nbsp; / &nbsp; 线路观察</small>
      <h1>大模型线路<span>测评</span></h1>
      <p>了解中转线路的模型表现、服务可靠性与实际成本，为选择线路提供参考。</p>
      <RouterLink class="notice" to="/evaluate">开始单次测评　→</RouterLink>
    </div>
    <img src="../assets/routes.svg" alt="" />
  </section>
  <section class="overview">
    <h2>计划测评的四个维度</h2>
    <ol>
      <li v-for="([title, detail], index) in dimensions" :key="title">
        <h3><span>0{{ index + 1 }}</span>{{ title }}</h3>
        <p>{{ detail }}</p>
      </li>
    </ol>
  </section>
</template>

<style scoped>
.hero {
  display: grid;
  grid-template-columns: 1.2fr 1fr;
  align-items: center;
  padding: clamp(28px, 5vw, 76px);
  background: radial-gradient(ellipse at 80% 60%, #10494d, transparent 55%), #0c2332;
  border-radius: 24px;
  color: white;
}
.hero img { width: 100%; }
small, h1 span { color: #6aefcc; }
small { letter-spacing: 2px; }
h1 { font-size: clamp(28px, 4.4vw, 60px); margin: 24px 0 12px; }
.hero p { max-width: 25em; font-size: 18px; color: #c6dbe2; }
.notice { display:inline-block; margin-top: 20px; padding:14px 22px; border-radius:10px; font-weight:700; text-decoration:none; background:#6aefcc; color:#102a3a; }
.notice::before {
  content: '';
  display: inline-block;
  width: 7px;
  height: 7px;
  margin: 0 10px 2px 0;
  border-radius: 50%;
  background: var(--teal);
}
.overview { margin: 48px 0; }
ol { display: grid; grid-template-columns: repeat(4, 1fr); padding: 0; gap: 30px; list-style: none; }
li { border-top: 1px solid #c5d7d8; }
h3 span { font: 16px monospace; margin-right: 12px; color: var(--teal); }
@media (max-width: 900px) {
  ol { grid-template-columns: repeat(2, 1fr); }
}
@media (max-width: 720px) {
  .hero, ol { grid-template-columns: 1fr; gap: 14px; }
  .hero img { max-width: 300px; justify-self: center; }
  .hero p { font-size: 16px; }
}
</style>
