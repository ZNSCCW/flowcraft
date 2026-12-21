<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { createWorkflowApi, deleteWorkflowApi, listWorkflowsApi } from '@/api/workflow'
import type { WorkflowSummary } from '@/types/workflow'

const router = useRouter()
const loading = ref(false)
const workflows = ref<WorkflowSummary[]>([])
const createVisible = ref(false)
const creating = ref(false)

const createForm = reactive({
  name: '',
  description: ''
})

async function loadList() {
  loading.value = true
  try {
    workflows.value = await listWorkflowsApi()
  } finally {
    loading.value = false
  }
}

async function handleCreate() {
  if (!createForm.name.trim()) {
    ElMessage.warning('请输入工作流名称')
    return
  }
  creating.value = true
  try {
    const created = await createWorkflowApi({
      name: createForm.name.trim(),
      description: createForm.description.trim()
    })
    createVisible.value = false
    createForm.name = ''
    createForm.description = ''
    ElMessage.success('工作流已创建')
    await router.push(`/workflows/${created.id}/editor`)
  } finally {
    creating.value = false
  }
}

async function handleDelete(item: WorkflowSummary) {
  try {
    await ElMessageBox.confirm(`确认删除工作流「${item.name}」吗？`, '删除确认', {
      type: 'warning'
    })
  } catch {
    return
  }
  await deleteWorkflowApi(item.id)
  ElMessage.success('已删除')
  await loadList()
}

onMounted(loadList)
</script>

<template>
  <div class="page-wrap">
    <div class="page-header">
      <div>
        <h2>我的工作流</h2>
        <p class="subtitle">基于 DAG 编排你的自动化与 AI 流水线</p>
      </div>
      <el-button type="primary" @click="createVisible = true">+ 新建工作流</el-button>
    </div>

    <el-card shadow="never" v-loading="loading">
      <el-empty v-if="!loading && workflows.length === 0" description="还没有工作流，点右上角新建第一条流水线吧">
        <el-button type="primary" @click="createVisible = true">立即创建</el-button>
      </el-empty>

      <el-table v-else :data="workflows" style="width: 100%">
        <el-table-column prop="name" label="名称" min-width="200">
          <template #default="{ row }">
            <el-link type="primary" @click="router.push(`/workflows/${row.id}/editor`)">
              {{ row.name }}
            </el-link>
          </template>
        </el-table-column>
        <el-table-column prop="description" label="描述" min-width="240" show-overflow-tooltip />
        <el-table-column prop="status" label="状态" width="120">
          <template #default="{ row }">
            <el-tag :type="row.status === 'PUBLISHED' ? 'success' : 'info'" size="small">
              {{ row.status }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="updatedAt" label="最近更新" width="190" />
        <el-table-column label="操作" width="180" fixed="right">
          <template #default="{ row }">
            <el-button size="small" type="primary" plain @click="router.push(`/workflows/${row.id}/editor`)">
              编排画布
            </el-button>
            <el-button size="small" type="danger" plain @click="handleDelete(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-dialog v-model="createVisible" title="新建工作流" width="460px">
      <el-form label-position="top">
        <el-form-item label="工作流名称" required>
          <el-input v-model="createForm.name" placeholder="例如：每日技术早报流水线" />
        </el-form-item>
        <el-form-item label="简介（可选）">
          <el-input
            v-model="createForm.description"
            type="textarea"
            :rows="3"
            placeholder="简要说明这条工作流的用途"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="creating" @click="handleCreate">创建并进入画布</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.page-wrap {
  padding: 24px 28px;
}
.page-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 20px;
}
.page-header h2 {
  margin: 0 0 4px;
  font-size: 22px;
}
.subtitle {
  margin: 0;
  color: #64748b;
  font-size: 13px;
}
</style>
