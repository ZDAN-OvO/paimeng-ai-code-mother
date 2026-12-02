<script setup lang="ts">
import { ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { LogoutOutlined, UserOutlined } from '@ant-design/icons-vue'
import { useLoginUserStore } from '@/stores/loginUser'
import UserAvatar from './UserAvatar.vue'

defineProps<{ mode: 'creation' | 'admin' | 'auth' }>()
defineEmits<{ logout: [] }>()

const route = useRoute()
const store = useLoginUserStore()
const profileOpen = ref(false)

watch(
  () => route.path,
  () => {
    profileOpen.value = false
  },
)

const adminSections = [
  { label: '用户管理', path: '/admin/userManage', routes: ['用户管理'] },
  { label: '应用管理', path: '/admin/appManage', routes: ['应用管理', '后台编辑应用'] },
  { label: '对话管理', path: '/admin/chatManage', routes: ['对话管理', '后台对话详情'] },
]
</script>

<template>
  <header class="home-header" :class="mode + '-header'">
    <div class="home-navigation">
      <RouterLink class="paimeng-wordmark" to="/" aria-label="Paimeng 首页">
        <span class="paimeng-brand-mark" aria-hidden="true">✱</span>
        <span>Paimeng</span>
      </RouterLink>

      <nav
        v-if="mode === 'admin' && store.loginUser.userRole === 'admin'"
        class="view-switch"
        aria-label="管理导航"
      >
        <RouterLink
          v-for="section in adminSections"
          :key="section.path"
          :to="section.path"
          :class="{ selected: section.routes.includes(String(route.name)) }"
        >
          {{ section.label }}
        </RouterLink>
      </nav>
      <nav v-else-if="mode === 'creation'" class="view-switch" aria-label="主导航">
        <RouterLink to="/" :class="{ selected: route.name === '主页' }">首页</RouterLink>
        <RouterLink to="/app/chat" :class="{ selected: route.name === '编辑应用' }">
          工作区
        </RouterLink>
      </nav>

      <RouterLink v-if="mode === 'auth'" class="profile" to="/">返回首页</RouterLink>
      <a-dropdown
        v-else-if="store.loginUser.id"
        v-model:open="profileOpen"
        :trigger="['click']"
        placement="bottomRight"
        destroy-popup-on-hide
      >
        <button
          type="button"
          class="profile"
          :aria-label="'账户 ' + (store.loginUser.userName ?? '无名')"
          aria-haspopup="menu"
          :aria-expanded="profileOpen"
        >
          <UserAvatar
            :size="30"
            :src="store.loginUser.userAvatar"
            :name="store.loginUser.userName"
          />
          <span class="profile-name">{{ store.loginUser.userName ?? '无名' }}</span>
        </button>
        <template #overlay>
          <a-menu @click="profileOpen = false">
            <a-menu-item key="profile">
              <RouterLink to="/user/profile"
                ><UserOutlined aria-hidden="true" /> 个人资料</RouterLink
              >
            </a-menu-item>
            <template v-if="store.loginUser.userRole === 'admin' && mode !== 'admin'">
              <a-menu-item key="admin">
                <RouterLink to="/admin/userManage">进入后台</RouterLink>
              </a-menu-item>
              <a-menu-divider />
            </template>
            <a-menu-item key="logout" @click="$emit('logout')">
              <LogoutOutlined aria-hidden="true" /> 退出登录
            </a-menu-item>
          </a-menu>
        </template>
      </a-dropdown>
      <RouterLink v-else class="profile" to="/user/login">
        <UserOutlined aria-hidden="true" /> 登录
      </RouterLink>
    </div>
  </header>
</template>

<style scoped>
.home-header {
  border-bottom: 1px solid var(--line);
}
.admin-header {
  background: var(--white);
}
.home-navigation {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto minmax(0, 1fr);
  align-items: center;
  gap: 8px;
  max-width: 1360px;
  min-height: 66px;
  margin-inline: auto;
  padding-inline: 32px;
}
.view-switch {
  grid-column: 2;
  display: flex;
  gap: 3px;
  padding: 3px;
  border: 1px solid var(--line);
  border-radius: 9px;
  background: var(--slot);
}
.view-switch a {
  min-width: 64px;
  padding: 4px 13px;
  border-radius: 6px;
  color: var(--muted);
  text-align: center;
  font-size: 13px;
  white-space: nowrap;
}
.view-switch a:hover {
  color: var(--ink);
}
.view-switch .selected {
  color: var(--ink);
  background: var(--white);
  box-shadow: 0 1px 2px #18181b0d;
  font-weight: 600;
}
.profile {
  grid-column: 3;
  display: flex;
  align-items: center;
  gap: 9px;
  justify-self: end;
  min-width: 0;
  padding: 5px 0;
  border: 0;
  background: transparent;
  color: var(--ink);
  cursor: pointer;
  font: inherit;
  font-size: 13px;
  font-weight: 600;
  white-space: nowrap;
}
a.profile:hover {
  color: var(--orange-ink);
}
.profile-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
@media (max-width: 620px) {
  .admin-header .home-navigation {
    grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
    padding-block: 10px;
  }
  .admin-header .view-switch {
    grid-column: 1 / -1;
    grid-row: 2;
    justify-self: center;
  }
  .admin-header .profile {
    grid-column: 2;
  }
}
@media (max-width: 540px) {
  .home-navigation {
    min-height: 58px;
    padding-inline: 15px;
  }
  .creation-header .profile-name {
    display: none;
  }
  .view-switch a {
    min-width: 49px;
    padding-inline: 7px;
  }
}
</style>
