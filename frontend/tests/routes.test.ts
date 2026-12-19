import { afterEach, expect, it } from 'vitest'
import { enableAutoUnmount, flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createMemoryHistory } from 'vue-router'
import App from '../src/App.vue'
import { createAppRouter } from '../src/router'

enableAutoUnmount(afterEach)

async function visit(path: string) {
  const router = createAppRouter(createMemoryHistory())
  await router.push(path)
  const page = mount(App, { global: { plugins: [router] } })
  expect(router.currentRoute.value.fullPath).toBe(path)
  expect(page.find('form, input, button, table').exists()).toBe(false)
  return { page, router }
}

function expectHome(page: VueWrapper) {
  expect(document.title).toBe('线路测评 · RouteLens')
  expect(page.get('nav').attributes('aria-label')).toBe('用户导航')
  expect(page.get('nav').text()).toContain('RouteLens')
  expect(page.get('h1').text()).toBe('大模型线路测评')
  expect(page.text()).toContain('中转线路')
  expect(page.text()).not.toContain('管理')
  expect(page.find('[href="/admin"]').exists()).toBe(false)
}

it('首页介绍用途且不提供管理或测评操作', async () => {
  expectHome((await visit('/')).page)
})

it('管理入口说明未接入，返回后仅显示用户导航', async () => {
  const { page, router } = await visit('/admin')
  expect(document.title).toBe('管理中心 · RouteLens')
  expect(page.get('nav').attributes('aria-label')).toBe('管理导航')
  expect(page.get('main').text()).toBe('管理中心管理功能尚未接入，当前仅展示管理区入口。')
  await page.get('a[href="/"]').trigger('click')
  await flushPromises()
  expect(router.currentRoute.value.fullPath).toBe('/')
  expectHome(page)
})

it.each(['/unknown?from=test#here', '/admin/unknown'])('%s 保留地址并可返回首页', async path => {
  const { page, router } = await visit(path)
  expect(document.title).toBe('页面未找到 · RouteLens')
  expect(page.get('h1').text()).toBe('页面未找到')
  expect(page.find('nav').exists()).toBe(false)
  await page.get('a[href="/"]').trigger('click')
  await flushPromises()
  expect(router.currentRoute.value.fullPath).toBe('/')
  expectHome(page)
})
