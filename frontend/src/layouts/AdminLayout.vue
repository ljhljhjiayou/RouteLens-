<template>
  <header class="admin">
    <nav class="wrap" aria-label="管理导航">
      <RouterLink class="brand" to="/admin"><img src="../assets/lens.svg" alt="" />RouteLens 管理中心</RouterLink>
      <RouterLink to="/">返回首页</RouterLink>
    </nav>
  </header>
  <main class="wrap"><RouterView /></main>
</template>

<style scoped>
.admin { background: var(--ink); color: white; }
.admin a { color: inherit; }
</style>
