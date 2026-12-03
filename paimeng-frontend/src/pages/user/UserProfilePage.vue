<template>
  <section class="profile-page" aria-labelledby="profile-title">
    <h1 id="profile-title" class="paimeng-heading">个人资料</h1>
    <div class="profile-sections">
      <section class="paimeng-panel profile-panel" aria-labelledby="profile-details-title">
        <h2 id="profile-details-title" class="paimeng-panel-title">头像和昵称</h2>
        <div class="profile-panel-grid">
          <a-form
            name="profile"
            class="paimeng-form"
            layout="vertical"
            :model="form"
            :disabled="profileBusy"
            @finish="save"
            @finish-failed="focusFirstError"
          >
            <div class="avatar-field">
              <div role="img" aria-label="头像预览">
                <UserAvatar :src="preview" :name="form.userName" :size="72" />
              </div>
              <div>
                <div class="paimeng-form-actions">
                  <a-button
                    id="profile-select-avatar"
                    class="paimeng-button-secondary"
                    aria-describedby="profile-avatar-note"
                    @click="fileInput?.click()"
                  >
                    选择图片
                  </a-button>
                  <a-button
                    class="paimeng-button-secondary"
                    :disabled="profileBusy || !preview"
                    @click="setAvatar({ mode: 'DEFAULT' })"
                  >
                    恢复默认头像
                  </a-button>
                </div>
                <p id="profile-avatar-note" class="avatar-note">
                  保存后的头像图片可通过公开地址访问。
                </p>
                <input
                  ref="fileInput"
                  type="file"
                  accept="image/jpeg,image/png,image/webp"
                  :disabled="profileBusy"
                  hidden
                  @change="openCrop"
                />
              </div>
            </div>

            <a-form-item label="昵称" name="userName" :rules="[{ validator: validateName }]">
              <a-input
                v-model:value="form.userName"
                autocomplete="nickname"
                @update:value="saveError = ''"
              />
              <template #extra>
                <span>{{ nameLength }} / {{ maxProfileNameLength }} 个可见字符</span>
              </template>
            </a-form-item>
            <p v-if="saveError" class="paimeng-form-error" role="alert">{{ saveError }}</p>
            <a-button
              class="paimeng-button-primary"
              type="primary"
              html-type="submit"
              :loading="saving"
            >
              保存资料
            </a-button>
          </a-form>
          <aside class="account-info" aria-labelledby="profile-account-title">
            <h3 id="profile-account-title">账号信息</h3>
            <dl>
              <dt>账号</dt>
              <dd>{{ store.loginUser.userAccount ?? '—' }}</dd>
              <dt>角色</dt>
              <dd>{{ roleLabel }}</dd>
              <dt>注册时间</dt>
              <dd>{{ joinedDate }}</dd>
            </dl>
          </aside>
        </div>
      </section>

      <ChangePasswordForm
        :disabled="saving || !!cropSource"
        @update:submitting="changingPassword = $event"
      />
      <ProfileMemorySection v-if="store.loginUser.id" :key="store.loginUser.id" />
    </div>
    <AvatarCropModal
      v-if="cropSource"
      :source="cropSource"
      @cancel="closeCrop"
      @confirm="useCrop"
    />
  </section>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, reactive, ref } from 'vue'
import { message, type FormProps } from 'ant-design-vue'
import { profileRequestError, saveUserProfile, type ProfileAvatar } from '@/api/userProfile'
import UserAvatar from '@/components/UserAvatar.vue'
import { useLoginUserStore } from '@/stores/loginUser'
import {
  countProfileNameCharacters,
  maxProfileNameLength,
  validateProfileName,
} from '@/utils/profileName'
import AvatarCropModal from './AvatarCropModal.vue'
import ChangePasswordForm from './ChangePasswordForm.vue'
import ProfileMemorySection from './ProfileMemorySection.vue'

const store = useLoginUserStore()
const roleLabel = computed(() => {
  const role = store.loginUser.userRole
  if (role === 'admin') return '管理员'
  if (role === 'user') return '普通用户'
  return role || '—'
})
const joinedDate = computed(() => store.loginUser.createTime?.slice(0, 10) || '—')
const form = reactive({ userName: store.loginUser.userName ?? '' })
const avatar = ref<ProfileAvatar>({ mode: 'KEEP' })
const avatarUrl = ref('')
const cropSource = ref<File>()
const fileInput = ref<HTMLInputElement>()
const saving = ref(false)
const changingPassword = ref(false)
const saveError = ref('')

const preview = computed(() => {
  if (avatar.value.mode === 'UPLOAD') return avatarUrl.value
  if (avatar.value.mode === 'KEEP') return store.loginUser.userAvatar
  return undefined
})
const profileBusy = computed(() => saving.value || changingPassword.value)
const nameLength = computed(() => countProfileNameCharacters(form.userName))

function setAvatar(nextAvatar: ProfileAvatar) {
  const nextUrl = nextAvatar.mode === 'UPLOAD' ? URL.createObjectURL(nextAvatar.file) : ''
  if (avatarUrl.value) URL.revokeObjectURL(avatarUrl.value)
  avatar.value = nextAvatar
  avatarUrl.value = nextUrl
  saveError.value = ''
}

onBeforeUnmount(() => {
  if (avatarUrl.value) URL.revokeObjectURL(avatarUrl.value)
})

function openCrop(event: Event) {
  const input = event.currentTarget as HTMLInputElement
  cropSource.value = input.files?.[0]
  input.value = ''
}

async function closeCrop() {
  cropSource.value = undefined
  await nextTick()
  document.getElementById('profile-select-avatar')?.focus()
}

function useCrop(file: File) {
  setAvatar({ mode: 'UPLOAD', file })
  void closeCrop()
}

async function validateName(_: unknown, value: string) {
  const error = validateProfileName(value)
  if (error) throw new Error(error)
}

const focusFirstError: NonNullable<FormProps['onFinishFailed']> = () => {
  saveError.value = ''
  document.getElementById('profile_userName')?.focus()
}

async function save() {
  if (profileBusy.value || cropSource.value) return
  const loginUser = store.loginUser
  saving.value = true
  saveError.value = ''
  try {
    const { data } = await saveUserProfile(form.userName.trim(), avatar.value)
    if (data.code !== 0 || !data.data) {
      saveError.value = data.message || '保存失败，请重试'
      return
    }
    if (store.loginUser !== loginUser) return
    store.setLoginUser(data.data)
    form.userName = data.data.userName ?? ''
    setAvatar({ mode: 'KEEP' })
    message.success('资料已保存')
  } catch (error) {
    saveError.value = profileRequestError(error, '保存失败，请检查网络后重试')
  } finally {
    saving.value = false
  }
}
</script>

<style scoped>
.profile-page {
  width: min(100%, 1000px);
  margin-inline: auto;
  padding: clamp(24px, 5vw, 48px) clamp(16px, 4vw, 32px);
}

.profile-sections {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 16px;
  margin-top: 20px;
}

.profile-panel {
  padding: clamp(16px, 4vw, 26px);
}

.profile-panel-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.35fr) minmax(0, 1fr);
  gap: 24px;
}

.account-info {
  align-self: start;
  padding: 16px;
  border: 1px solid var(--line);
  border-radius: 10px;
  background: var(--paper);
}

.account-info h3 {
  margin: 0 0 12px;
  font-size: 14px;
}

.account-info dl {
  display: grid;
  grid-template-columns: max-content minmax(0, 1fr);
  gap: 8px 16px;
  margin: 0;
}

.account-info dt {
  color: var(--muted);
}

.account-info dd {
  margin: 0;
  overflow-wrap: anywhere;
}

.avatar-field {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 14px;
  margin-bottom: 20px;
}

.avatar-note {
  margin: 8px 0 0;
  color: var(--muted);
  font-size: 13px;
}

@media (max-width: 700px) {
  .profile-panel-grid {
    grid-template-columns: minmax(0, 1fr);
    gap: 16px;
  }
}
</style>
