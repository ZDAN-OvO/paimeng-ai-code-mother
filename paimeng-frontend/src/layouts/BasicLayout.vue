<template>
  <a-layout id="basicLayout" class="creation-shell">
    <GlobalHeader v-if="!workspace" :mode="headerMode" />
    <a-layout-content class="content">
      <router-view />
    </a-layout-content>
  </a-layout>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { useRoute } from 'vue-router'
import GlobalHeader from '@/components/GlobalHeader.vue'
import '@/assets/creation.css'

const route = useRoute()
const workspace = computed(() => route.name === '应用对话')
const headerMode = computed(() => {
  if (route.path.startsWith('/admin/')) return 'admin'
  if (route.name === '用户登录' || route.name === '用户注册') return 'auth'
  return 'creation'
})
</script>

<style scoped>
#basicLayout {
  background: var(--paper);
}
.content {
  min-width: 0;
}

.content:has(> .paimeng-auth) {
  display: flex;
}
</style>
