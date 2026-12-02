<template>
  <a-avatar class="user-avatar" :src="src || undefined" :size="size" alt="" aria-hidden="true">
    <template #icon>
      <svg class="user-avatar-default" viewBox="0 0 64 64" aria-hidden="true">
        <text x="32" y="32" text-anchor="middle" dominant-baseline="central">
          {{ character }}
        </text>
      </svg>
    </template>
  </a-avatar>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { profileAvatarCharacter } from '@/utils/profileName'

const props = defineProps<{
  src?: string | null
  name?: string | null
  size?: number | 'small' | 'default' | 'large'
}>()

const character = computed(() => profileAvatarCharacter(props.name))
</script>

<style scoped>
.user-avatar {
  flex: none;
  color: #554b3c;
  background: #edeae1;
  border: 1px solid #e3e0d8;
}

.user-avatar :deep(img) {
  object-fit: cover;
}

.user-avatar-default {
  display: block;
  width: 100%;
  height: 100%;
  fill: currentColor;
  font-size: 30px;
  font-weight: 600;
}
</style>
