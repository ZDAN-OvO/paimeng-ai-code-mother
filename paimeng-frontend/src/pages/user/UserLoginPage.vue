<template>
  <section class="paimeng-auth" aria-labelledby="login-title">
    <div class="paimeng-panel paimeng-auth-card">
      <h1 id="login-title" class="paimeng-heading">登录</h1>
      <a-form
        class="paimeng-form"
        :model="formState"
        name="login"
        layout="vertical"
        :disabled="submitting"
        @finish="handleSubmit"
        @finish-failed="focusFirstError"
      >
        <a-form-item
          label="账号"
          name="userAccount"
          :rules="[
            { required: true, whitespace: true, message: '请输入账号' },
            { min: 4, message: '账号至少 4 个字符' },
          ]"
        >
          <a-input v-model:value="formState.userAccount" autocomplete="username" />
        </a-form-item>
        <a-form-item
          label="密码"
          name="userPassword"
          :rules="[
            { required: true, whitespace: true, message: '请输入密码' },
            { min: 8, message: '密码至少 8 个字符' },
          ]"
        >
          <a-input
            v-model:value="formState.userPassword"
            :type="showPassword ? 'text' : 'password'"
            autocomplete="current-password"
          >
            <template #suffix>
              <button
                type="button"
                class="paimeng-field-action"
                :disabled="submitting"
                :aria-label="showPassword ? '隐藏密码' : '显示密码'"
                @mousedown.prevent
                @click="showPassword = !showPassword"
              >
                <EyeInvisibleOutlined v-if="showPassword" aria-hidden="true" />
                <EyeOutlined v-else aria-hidden="true" />
              </button>
            </template>
          </a-input>
        </a-form-item>
        <p v-if="submitError" class="paimeng-form-error" role="alert">{{ submitError }}</p>
        <a-button
          type="primary"
          html-type="submit"
          class="paimeng-button-primary"
          :loading="submitting"
          block
        >
          登录
        </a-button>
      </a-form>
      <p class="paimeng-auth-switch">
        还没有账号？<RouterLink to="/user/register">去注册</RouterLink>
      </p>
    </div>
  </section>
</template>

<script setup lang="ts">
import { nextTick, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { EyeInvisibleOutlined, EyeOutlined } from '@ant-design/icons-vue'
import type { FormProps } from 'ant-design-vue'
import { userLogin } from '@/api/userController'
import { useLoginUserStore } from '@/stores/loginUser'

const router = useRouter()
const store = useLoginUserStore()
const registeredAccount = router.options.history.state.registeredAccount
const formState = reactive<API.UserLoginRequest>({
  userAccount: typeof registeredAccount === 'string' ? registeredAccount : '',
  userPassword: '',
})
const showPassword = ref(false)
const submitting = ref(false)
const submitError = ref('')

const focusFirstError: NonNullable<FormProps['onFinishFailed']> = ({ errorFields }) => {
  submitError.value = ''
  const firstField = errorFields[0]?.name.join('_')
  if (firstField) document.getElementById('login_' + firstField)?.focus()
}

async function handleSubmit(values: API.UserLoginRequest) {
  if (submitting.value) return
  submitting.value = true
  submitError.value = ''
  try {
    const { data } = await userLogin(values)
    if (data.code === 0 && data.data) {
      store.setLoginUser(data.data)
      await router.replace('/')
      return
    }
    submitError.value = data.message || '登录失败，请重试'
    if (data.code === 40000) {
      submitting.value = false
      await nextTick()
      document.getElementById('login_userPassword')?.focus()
    }
  } catch {
    submitError.value = '无法登录，请检查网络后重试'
  } finally {
    submitting.value = false
  }
}
</script>
