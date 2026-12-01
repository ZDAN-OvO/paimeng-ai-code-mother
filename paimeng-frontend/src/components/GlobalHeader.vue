<template>
  <HomeNavigation :mode="mode" @logout="doLogout" />
</template>

<script setup lang="ts">
import { ref } from 'vue'
import { useRouter } from 'vue-router'
import { message } from 'ant-design-vue'
import { userLogout } from '@/api/userController'
import { useLoginUserStore } from '@/stores/loginUser'
import HomeNavigation from './HomeNavigation.vue'

defineProps<{ mode: 'creation' | 'admin' | 'auth' }>()

const store = useLoginUserStore()
const router = useRouter()
const loggingOut = ref(false)

async function doLogout() {
  if (loggingOut.value) return
  loggingOut.value = true
  try {
    const { data } = await userLogout()
    if (data.code !== 0 || data.data === false) {
      message.error(data.message || '退出登录失败，请重试')
      return
    }
    store.setLoginUser({ userName: '未登录' })
    message.success('已退出登录')
    await router.push('/user/login')
  } catch {
    message.error('退出登录失败，请重试')
  } finally {
    loggingOut.value = false
  }
}
</script>
