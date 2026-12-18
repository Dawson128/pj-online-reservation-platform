<script setup lang="ts">
import ErrorNotice from '../../shared/ui/ErrorNotice.vue'
defineProps<{ state: { busy: boolean; error: string; unknown?: boolean }; loading?: string }>()
defineEmits<{ retry: [] }>()
</script>
<template>
  <p role="status" v-if="state.busy">{{ loading || '正在加载…' }}</p>
  <div v-else-if="state.error" class="stack">
    <ErrorNotice :error="state.error" />
    <div class="row" v-if="state.unknown">
      <p>结果尚未确认，请留在本页用原请求重试，也可从记录中核验。</p>
      <button class="button button-primary" type="button" @click="$emit('retry')">原键重试</button>
    </div>
    <div v-else-if="state.unknown === undefined">
      <button class="button button-secondary" type="button" @click="$emit('retry')">重新加载</button>
    </div>
  </div>
</template>
