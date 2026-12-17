<script setup lang="ts">
import { watch } from 'vue'
import { useRouter } from 'vue-router'
import { session } from '../../app/session'
import './study.css'
const router = useRouter()
watch(() => session.state.phase, phase => {
  if (phase === 'anonymous' && session.state.reason === 'expired')
    void router.replace({ name: 'g5-login', query: { reason: 'expired' } })
})
</script>
<template>
  <div class="g1" v-if="session.state.principal">
    <header class="page-heading">
      <div><p class="eyebrow">校园空间 · 北京时间</p><h1>{{ $route.meta.title }}</h1></div>
    </header>
    <RouterView :key="session.state.principal.userId + $route.fullPath" />
  </div>
</template>
