<script setup lang="ts">
import type { Page } from './model'
defineProps<{ data: Page<unknown> }>()
defineEmits<{ change: [number] }>()
</script>
<template>
  <div class="row pager">
    <button type="button" v-if="data.page > 1" class="button button-secondary" @click="$emit('change', data.page - 1)">上一页</button>
    <span>共 {{ data.total }} 条 · 第 {{ data.page }} 页</span>
    <button type="button" v-if="data.page * data.pageSize < data.total" class="button button-secondary" @click="$emit('change', data.page + 1)">下一页</button>
  </div>
</template>
