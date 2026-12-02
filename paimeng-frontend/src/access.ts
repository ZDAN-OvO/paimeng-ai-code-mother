import { useLoginUserStore } from '@/stores/loginUser'
import { message } from 'ant-design-vue'
import router from '@/router'

let initialLoginUser: Promise<void> | undefined

router.beforeEach(async (to) => {
  const store = useLoginUserStore()
  initialLoginUser ??= store.fetchLoginUser().catch(() => {
    initialLoginUser = undefined
  })
  await initialLoginUser

  if (to.path.startsWith('/admin') && store.loginUser.userRole !== 'admin') {
    message.error('没有权限')
    return { path: '/user/login', query: { redirect: to.fullPath } }
  }
  if (to.meta.requiresLogin && !store.loginUser.id) {
    message.warning('请先登录')
    return { path: '/user/login', query: { redirect: to.fullPath } }
  }
})
