import { createRouter, type RouterHistory } from 'vue-router'
import UserLayout from '../layouts/UserLayout.vue'
import AdminLayout from '../layouts/AdminLayout.vue'

export function createAppRouter(history: RouterHistory, separated = false) {
  const router = createRouter({
    history,
    routes: [
      {
        path: '/',
        component: UserLayout,
        children: [{
          path: '',
          component: () => import('../views/HomeView.vue'),
          meta: { title: '线路测评' },
        }, {
          path: separated ? 'evaluate/:mode(demo|live)?' : 'evaluate',
          component: separated ? () => import('../views/EvaluationEntry.vue') : () => import('../views/EvaluationView.vue'),
          meta: { title: '单次测评' },
        }],
      },
      {
        path: '/admin',
        component: AdminLayout,
        children: [{
          path: '',
          component: () => import('../views/AdminView.vue'),
          meta: { title: '管理中心' },
        }],
      },
      {
        path: '/:pathMatch(.*)*',
        component: () => import('../views/NotFoundView.vue'),
        meta: { title: '页面未找到' },
      },
    ],
  })
  router.afterEach((to, _from, failure) => {
    if (!failure) document.title = `${to.meta.title} · RouteLens`
  })
  return router
}
