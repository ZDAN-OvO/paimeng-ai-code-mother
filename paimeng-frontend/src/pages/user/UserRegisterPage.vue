<template>
  <section class="paimeng-auth" aria-labelledby="register-title">
    <div class="paimeng-panel paimeng-auth-card">
      <h1 id="register-title" class="paimeng-heading">注册</h1>
      <a-form
        class="paimeng-form"
        :model="formState"
        name="register"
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
          :help="accountError || undefined"
          :validate-status="accountError ? 'error' : undefined"
        >
          <a-input
            v-model:value="formState.userAccount"
            autocomplete="username"
            @update:value="accountError = ''"
          />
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
            autocomplete="new-password"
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
        <a-form-item
          label="确认密码"
          name="checkPassword"
          :dependencies="['userPassword']"
          :rules="[
            { required: true, whitespace: true, message: '请确认密码' },
            { validator: validateCheckPassword },
          ]"
        >
          <a-input
            v-model:value="formState.checkPassword"
            :type="showConfirmation ? 'text' : 'password'"
            autocomplete="new-password"
          >
            <template #suffix>
              <button
                type="button"
                class="paimeng-field-action"
                :disabled="submitting"
                :aria-label="showConfirmation ? '隐藏确认密码' : '显示确认密码'"
                @mousedown.prevent
                @click="showConfirmation = !showConfirmation"
              >
                <EyeInvisibleOutlined v-if="showConfirmation" aria-hidden="true" />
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
          注册
        </a-button>
      </a-form>
      <p class="paimeng-auth-switch">已有账号？<RouterLink to="/user/login">去登录</RouterLink></p>
    </div>
  </section>
</template>

<script setup lang="ts">
import { nextTick, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { EyeInvisibleOutlined, EyeOutlined } from '@ant-design/icons-vue'
import type { FormProps } from 'ant-design-vue'
import { userRegister } from '@/api/userController'

const router = useRouter()
const formState = reactive<API.UserRegisterRequest>({
  userAccount: '',
  userPassword: '',
  checkPassword: '',
})
const showPassword = ref(false)
const showConfirmation = ref(false)
const submitting = ref(false)
const accountError = ref('')
const submitError = ref('')

async function validateCheckPassword(_: unknown, value?: string) {
  if (value && value !== formState.userPassword) throw new Error('两次输入密码不一致')
}

const focusFirstError: NonNullable<FormProps['onFinishFailed']> = ({ errorFields }) => {
  submitError.value = ''
  const firstField = errorFields[0]?.name.join('_')
  if (firstField) document.getElementById('register_' + firstField)?.focus()
}

async function handleSubmit(values: API.UserRegisterRequest) {
  if (submitting.value) return
  if (accountError.value) {
    document.getElementById('register_userAccount')?.focus()
    return
  }
  submitting.value = true
  submitError.value = ''
  try {
    const { data } = await userRegister(values)
    if (data.code === 0) {
      await router.replace({
        path: '/user/login',
        state: { registeredAccount: values.userAccount },
      })
      return
    }
    if (data.message === '账号重复') {
      accountError.value = '该账号已注册，请换一个账号'
      submitting.value = false
      await nextTick()
      document.getElementById('register_userAccount')?.focus()
      return
    }
    submitError.value = data.message || '注册失败，请重试'
  } catch {
    submitError.value = '无法注册，请检查网络后重试'
  } finally {
    submitting.value = false
  }
}
</script>
