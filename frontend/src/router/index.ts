import { createRouter, createWebHistory } from 'vue-router'
import { useAuthStore } from '@/stores/auth'

const router = createRouter({
  history: createWebHistory(),
  routes: [
    {
      path: '/login',
      name: 'login',
      component: () => import('@/views/LoginView.vue'),
      meta: { public: true }
    },
    {
      path: '/',
      component: () => import('@/layouts/AppShell.vue'),
      redirect: '/workflows',
      children: [
        {
          path: 'workflows',
          name: 'workflows',
          component: () => import('@/views/WorkflowListView.vue')
        },
        {
          path: 'workflows/:id/editor',
          name: 'workflow-editor',
          component: () => import('@/views/WorkflowEditorView.vue')
        },
        {
          path: 'templates',
          name: 'templates',
          component: () => import('@/views/PlaceholderView.vue'),
          props: {
            title: '演示模板中心',
            subtitle: '将在 M5 阶段预置 AI 每日早报、Webhook 容错分流、健康巡检 3 套一键模板。'
          }
        },
        {
          path: 'credentials',
          name: 'credentials',
          component: () => import('@/views/PlaceholderView.vue'),
          props: {
            title: '加密凭证库',
            subtitle: '将在 M4 阶段上线 AES-256-GCM 密钥管理，用于安全托管大模型 Key 与通知 Webhook。'
          }
        }
      ]
    }
  ]
})

router.beforeEach((to) => {
  const auth = useAuthStore()
  if (!to.meta.public && !auth.isAuthenticated) {
    return { name: 'login', query: { redirect: to.fullPath } }
  }
  if (to.name === 'login' && auth.isAuthenticated) {
    return { name: 'workflows' }
  }
  return true
})

export default router
