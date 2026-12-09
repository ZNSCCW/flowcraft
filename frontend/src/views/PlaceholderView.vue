<script setup lang="ts">
defineProps<{
  title: string
  subtitle: string
}>()
</script>

<template>
  <div class="placeholder-wrap">
    <el-card shadow="never">
      <el-empty :description="subtitle">
        <template #image>
          <div class="badge">{{ title }}</div>
        </template>
      </el-empty>
    </el-card>
  </div>
</template>

<style scoped>
.placeholder-wrap {
  padding: 28px;
}
.badge {
  font-size: 20px;
  font-weight: 700;
  color: #3b82f6;
}
</style>
