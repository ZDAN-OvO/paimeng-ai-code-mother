<template>
  <section class="paimeng-panel profile-panel" aria-labelledby="change-password-title">
    <h2 id="change-password-title" class="paimeng-panel-title">修改密码</h2>
    <div class="password-grid">
      <a-form
        name="change-password"
        class="paimeng-form"
        layout="vertical"
        :model="form"
        :disabled="disabled || submitting"
        aria-describedby="change-password-note"
        @finish="submit"
        @finish-failed="focusFirstError"
      >
        <a-form-item
          v-for="field in fields"
          :key="field.name"
          :name="field.name"
          :label="field.label"
          :rules="field.rules"
          :dependencies="field.dependencies"
        >
          <a-input
            v-model:value="form[field.name]"
            :type="visible[field.name] ? 'text' : 'password'"
            :autocomplete="field.autocomplete"
            @update:value="submitError = ''"
          >
            <template #suffix>
              <button
                class="paimeng-field-action"
                type="button"
                :disabled="disabled || submitting"
                :aria-label="(visible[field.name] ? '隐藏' : '显示') + field.label"
                @mousedown.prevent
                @click="visible[field.name] = !visible[field.name]"
              >
                <EyeInvisibleOutlined v-if="visible[field.name]" aria-hidden="true" />
                <EyeOutlined v-else aria-hidden="true" />
              </button>
            </template>
          </a-input>
        </a-form-item>

        <p v-if="submitError" class="paimeng-form-error" role="alert">{{ submitError }}</p>
        <a-button
          type="primary"
          class="paimeng-button-primary"
          html-type="submit"
          :loading="submitting"
        >
          修改密码
        </a-button>
      </a-form>
      <aside class="security-note" aria-labelledby="profile-security-title">
        <h3 id="profile-security-title">安全提示</h3>
        <p id="change-password-note">修改成功后，所有设备都需要重新登录。</p>
      </aside>
    </div>
  </section>
</template>

<script setup lang="ts">
import { reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { message, type FormItemProps, type FormProps } from 'ant-design-vue'
import { EyeInvisibleOutlined, EyeOutlined } from '@ant-design/icons-vue'
import {
  changeUserPassword,
  profileRequestError,
  type ChangePasswordRequest,
} from '@/api/userProfile'
import { useLoginUserStore } from '@/stores/loginUser'

const props = defineProps<{ disabled: boolean }>()
const emit = defineEmits<{ 'update:submitting': [value: boolean] }>()
const submitting = ref(false)

const router = useRouter()
const store = useLoginUserStore()
const form = reactive<ChangePasswordRequest>({
  currentPassword: '',
  newPassword: '',
  confirmPassword: '',
})
const visible = reactive({ currentPassword: false, newPassword: false, confirmPassword: false })
const submitError = ref('')

async function validateConfirmation(_: unknown, value: string) {
  if (value && value !== form.newPassword) throw new Error('两次输入密码不一致')
}

const fields: Array<{
  name: keyof ChangePasswordRequest
  label: string
  autocomplete: string
  rules: FormItemProps['rules']
  dependencies?: string[]
}> = [
  {
    name: 'currentPassword',
    label: '当前密码',
    autocomplete: 'current-password',
    rules: [{ required: true, whitespace: true, message: '请输入当前密码' }],
  },
  {
    name: 'newPassword',
    label: '新密码',
    autocomplete: 'new-password',
    rules: [
      { required: true, whitespace: true, message: '请输入新密码' },
      { min: 8, message: '新密码至少 8 个字符' },
    ],
  },
  {
    name: 'confirmPassword',
    label: '确认新密码',
    autocomplete: 'new-password',
    rules: [
      { required: true, whitespace: true, message: '请确认新密码' },
      { validator: validateConfirmation },
    ],
    dependencies: ['newPassword'],
  },
]

const focusFirstError: NonNullable<FormProps['onFinishFailed']> = ({ errorFields }) => {
  submitError.value = ''
  const field = errorFields[0]?.name.join('_')
  if (field) document.getElementById('change-password_' + field)?.focus()
}

async function submit() {
  if (props.disabled || submitting.value) return
  const loginUser = store.loginUser
  submitting.value = true
  emit('update:submitting', true)
  submitError.value = ''
  try {
    const { data } = await changeUserPassword({ ...form })
    if (data.code !== 0 || data.data !== true) {
      submitError.value = data.message || '修改密码失败，请重试'
      return
    }
    if (store.loginUser !== loginUser) return
    form.currentPassword = ''
    form.newPassword = ''
    form.confirmPassword = ''
    store.clearLoginUser()
    message.success('密码已修改，请重新登录')
    await router.replace('/user/login')
  } catch (error) {
    submitError.value = profileRequestError(error, '修改密码失败，请检查网络后重试')
  } finally {
    submitting.value = false
    emit('update:submitting', false)
  }
}
</script>

<style scoped>
.password-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.35fr) minmax(0, 1fr);
  gap: 24px;
}

.security-note {
  align-self: start;
  padding: 16px;
  border: 1px solid var(--line);
  border-radius: 10px;
  background: var(--paper);
}

.security-note h3 {
  margin: 0 0 8px;
  font-size: 14px;
}

.security-note p {
  margin: 0;
  color: var(--muted);
  font-size: 13px;
}

@media (max-width: 700px) {
  .password-grid {
    grid-template-columns: minmax(0, 1fr);
    gap: 16px;
  }

  .security-note {
    grid-row: 1;
  }
}
</style>
