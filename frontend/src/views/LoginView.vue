<script setup lang="ts">
import { reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useAuthStore } from '@/stores/auth'

const auth = useAuthStore()
const router = useRouter()
const route = useRoute()

const mode = ref<'login' | 'register'>('login')
const submitting = ref(false)
const form = reactive({
  username: '',
  password: '',
  nickname: ''
})

async function handleSubmit() {
  if (!form.username.trim() || !form.password) {
    ElMessage.warning('请填写用户名和密码')
    return
  }
  submitting.value = true
  try {
    if (mode.value === 'login') {
      await auth.login(form.username.trim(), form.password)
      ElMessage.success('登录成功')
    } else {
      await auth.register(form.username.trim(), form.password, form.nickname.trim() || undefined)
      ElMessage.success('注册并登录成功')
    }
    const redirect = typeof route.query.redirect === 'string' ? route.query.redirect : '/workflows'
    await router.push(redirect)
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <div class="auth-page">
    <div class="auth-card">
      <div class="auth-header">
        <div class="logo-badge">FC</div>
        <h1>FlowCraft</h1>
        <p>可视化自动化与 AI 工作流编排平台</p>
      </div>

      <el-segmented
        v-model="mode"
        :options="[
          { label: '账号登录', value: 'login' },
          { label: '注册账号', value: 'register' }
        ]"
        block
        style="margin-bottom: 20px"
      />

      <el-form label-position="top" @submit.prevent="handleSubmit">
        <el-form-item label="用户名">
          <el-input v-model="form.username" placeholder="3-32位字母或数字" autocomplete="username" />
        </el-form-item>
        <el-form-item v-if="mode === 'register'" label="昵称（可选）">
          <el-input v-model="form.nickname" placeholder="用于在控制台显示" />
        </el-form-item>
        <el-form-item label="密码">
          <el-input
            v-model="form.password"
            type="password"
            show-password
            placeholder="至少6位密码"
            autocomplete="current-password"
          />
        </el-form-item>
        <el-button
          type="primary"
          native-type="submit"
          :loading="submitting"
          style="width: 100%; margin-top: 8px"
          size="large"
        >
          {{ mode === 'login' ? '进入工作台' : '创建账号并进入' }}
        </el-button>
      </el-form>
    </div>
  </div>
</template>

<style scoped>
.auth-page {
  min-height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  background: radial-gradient(circle at top left, #1e293b 0%, #0f172a 60%, #020617 100%);
  padding: 20px;
}
.auth-card {
  width: 100%;
  max-width: 400px;
  background: #ffffff;
  border-radius: 16px;
  padding: 32px;
  box-shadow: 0 24px 60px rgba(0, 0, 0, 0.35);
}
.auth-header {
  text-align: center;
  margin-bottom: 24px;
}
.logo-badge {
  width: 48px;
  height: 48px;
  margin: 0 auto 12px;
  border-radius: 12px;
  background: linear-gradient(135deg, #3b82f6, #6366f1);
  color: #fff;
  font-weight: 800;
  font-size: 18px;
  display: flex;
  align-items: center;
  justify-content: center;
}
.auth-header h1 {
  margin: 0 0 6px;
  font-size: 24px;
}
.auth-header p {
  margin: 0;
  color: #64748b;
  font-size: 13px;
}
</style>
