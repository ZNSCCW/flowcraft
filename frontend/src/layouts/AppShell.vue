<script setup lang="ts">
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useAuthStore } from '@/stores/auth'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

const activeMenu = computed(() => {
  if (route.path.startsWith('/workflows')) return '/workflows'
  return route.path
})

function handleLogout() {
  auth.logout()
  router.push('/login')
}
</script>

<template>
  <div class="app-shell">
    <aside class="sidebar">
      <div class="brand" @click="router.push('/workflows')">
        <span class="brand-dot" />
        <span>FlowCraft</span>
      </div>
      <el-menu :default-active="activeMenu" router class="nav-menu">
        <el-menu-item index="/workflows">工作流工作台</el-menu-item>
        <el-menu-item index="/templates">演示模板中心</el-menu-item>
        <el-menu-item index="/credentials">加密凭证库</el-menu-item>
      </el-menu>
      <div class="sidebar-footer">
        <div class="user-chip">
          <span class="user-name">{{ auth.user?.nickname || auth.user?.username || 'Developer' }}</span>
          <el-button text size="small" type="danger" @click="handleLogout">退出</el-button>
        </div>
      </div>
    </aside>
    <main class="main-stage">
      <router-view />
    </main>
  </div>
</template>

<style scoped>
.app-shell {
  display: flex;
  height: 100vh;
  overflow: hidden;
}
.sidebar {
  width: 224px;
  background: #0f172a;
  color: #f8fafc;
  display: flex;
  flex-direction: column;
  flex-shrink: 0;
}
.brand {
  height: 60px;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 0 20px;
  font-size: 18px;
  font-weight: 700;
  letter-spacing: 0.4px;
  cursor: pointer;
  border-bottom: 1px solid rgba(255, 255, 255, 0.08);
}
.brand-dot {
  width: 10px;
  height: 10px;
  border-radius: 50%;
  background: linear-gradient(135deg, #38bdf8, #6366f1);
  box-shadow: 0 0 12px rgba(56, 189, 248, 0.7);
}
.nav-menu {
  flex: 1;
  border-right: none;
  background: transparent;
  --el-menu-text-color: #cbd5e1;
  --el-menu-hover-bg-color: rgba(255, 255, 255, 0.06);
  --el-menu-active-color: #38bdf8;
}
.sidebar-footer {
  padding: 14px 16px;
  border-top: 1px solid rgba(255, 255, 255, 0.08);
}
.user-chip {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 13px;
}
.user-name {
  color: #e2e8f0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.main-stage {
  flex: 1;
  overflow: auto;
  display: flex;
  flex-direction: column;
}
</style>
