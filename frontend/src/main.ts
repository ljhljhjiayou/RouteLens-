import { createApp } from 'vue'
import { createWebHistory } from 'vue-router'
import App from './App.vue'
import { createAppRouter } from './router'
import './styles/base.css'

createApp(App).use(createAppRouter(createWebHistory(), import.meta.env.DEV)).mount('#app')
