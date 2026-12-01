<template>
  <section class="paimeng-edit" aria-labelledby="app-edit-title">
    <div class="paimeng-edit-header">
      <h1 id="app-edit-title" class="paimeng-heading">编辑应用</h1>
      <RouterLink :to="returnTo" class="paimeng-back-link">
        <ArrowLeftOutlined aria-hidden="true" />
        {{ adminEdit ? '返回应用管理' : '返回对话' }}
      </RouterLink>
    </div>

    <div v-if="loading" class="paimeng-panel paimeng-status" role="status">
      <a-spin size="small" /> 正在加载应用
    </div>
    <div v-else-if="loadError" class="paimeng-panel paimeng-status">
      <span role="alert">{{ loadError }}</span>
      <a-button class="paimeng-button-secondary" @click="retryCount++">重试</a-button>
    </div>

    <div v-else-if="canEdit" class="paimeng-edit-panels" :class="{ 'with-info': adminEdit }">
      <div class="paimeng-panel paimeng-edit-panel">
        <h2 v-if="adminEdit" class="paimeng-panel-title">基本信息</h2>
        <a-form
          class="paimeng-form"
          :model="formData"
          name="editApp"
          ref="formRef"
          layout="vertical"
          :disabled="submitting"
          @finish="handleSubmit"
          @finish-failed="focusFirstError"
        >
          <a-form-item
            label="应用名称"
            name="appName"
            :rules="[
              { required: true, whitespace: true, message: '请输入应用名称' },
              { max: 50, message: '应用名称最多 50 个字符' },
            ]"
          >
            <a-input v-model:value="formData.appName" :maxlength="50" show-count />
          </a-form-item>

          <template v-if="adminEdit">
            <a-form-item
              label="应用封面"
              name="cover"
              extra="填写图片链接，建议尺寸为 400 × 300"
              :rules="[{ type: 'url', message: '请输入有效的图片链接' }]"
            >
              <a-input v-model:value="formData.cover" inputmode="url" />
            </a-form-item>

            <a-image
              v-if="previewCover"
              :src="previewCover"
              :width="160"
              class="paimeng-cover-preview"
              alt="应用封面预览"
            />

            <a-form-item
              label="优先级"
              name="priority"
              extra="设置为 99 可加入精选案例"
              :rules="[
                { required: true, message: '请输入优先级' },
                { type: 'integer', min: 0, max: 99, message: '请输入 0 到 99 的整数' },
              ]"
            >
              <a-input-number v-model:value="formData.priority" :min="0" :max="99" :precision="0" />
            </a-form-item>
          </template>

          <p v-if="saveError" class="paimeng-form-error" role="alert">{{ saveError }}</p>
          <div class="paimeng-form-actions">
            <a-button
              type="primary"
              html-type="submit"
              class="paimeng-button-primary"
              :loading="submitting"
            >
              保存修改
            </a-button>
            <a-button
              v-if="adminEdit"
              class="paimeng-button-secondary"
              :disabled="submitting"
              @click="resetForm"
            >
              重置
            </a-button>
          </div>
        </a-form>
      </div>

      <section v-if="adminEdit && appInfo" class="paimeng-panel paimeng-edit-panel">
        <h2 class="paimeng-panel-title">应用信息</h2>
        <dl class="paimeng-app-facts">
          <dt>应用 ID</dt>
          <dd>{{ appInfo.id }}</dd>
          <dt>创建者</dt>
          <dd><UserInfo :user="appInfo.user" size="small" /></dd>
          <dt>生成类型</dt>
          <dd>{{ formatCodeGenType(appInfo.codeGenType) }}</dd>
          <dt>创建时间</dt>
          <dd>{{ formatTime(appInfo.createTime) }}</dd>
          <dt>更新时间</dt>
          <dd>{{ formatTime(appInfo.updateTime) }}</dd>
          <dt>部署时间</dt>
          <dd>{{ appInfo.deployedTime ? formatTime(appInfo.deployedTime) : '未部署' }}</dd>
          <dt>访问链接</dt>
          <dd>
            <a v-if="publishedUrl" :href="publishedUrl" target="_blank" rel="noopener noreferrer">
              打开发布网站
            </a>
            <span v-else>{{ appInfo.deployKey ? '发布链接不可用' : '未部署' }}</span>
          </dd>
        </dl>
      </section>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { RouteLocationRaw } from 'vue-router'
import { ArrowLeftOutlined } from '@ant-design/icons-vue'
import { message, type FormInstance, type FormProps } from 'ant-design-vue'
import { getAppVoById, getAppVoByIdByAdmin, updateApp, updateAppByAdmin } from '@/api/appController'
import UserInfo from '@/components/UserInfo.vue'
import { getDeployUrl } from '@/config/env'
import { useLoginUserStore } from '@/stores/loginUser'
import { formatCodeGenType } from '@/utils/codeGenTypes'
import { formatTime } from '@/utils/time'

const route = useRoute()
const router = useRouter()
const store = useLoginUserStore()

const appId = computed(() => {
  const id = route.params.id
  return typeof id === 'string' ? id.replace(/^0+(?=\d)/, '') : ''
})
const adminEdit = computed(() => route.name === '后台编辑应用')
const userId = computed(() => store.loginUser.id)
const userRole = computed(() => store.loginUser.userRole)
const returnTo = computed<RouteLocationRaw>(() => {
  if (adminEdit.value) return '/admin/appManage'
  return { name: '应用对话', params: { id: appId.value } }
})

const appInfo = ref<API.AppVO>()
const publishedUrl = computed(() => getDeployUrl(appInfo.value?.deployKey ?? ''))
const canEdit = computed(() => {
  const app = appInfo.value
  if (!userId.value || !app || String(app.id) !== appId.value) return false
  return adminEdit.value ? userRole.value === 'admin' : String(app.userId) === String(userId.value)
})

const loading = ref(true)
const retryCount = ref(0)
const loadError = ref('')
const submitting = ref(false)
const saveError = ref('')
const formRef = ref<FormInstance>()
const formData = reactive({
  appName: '',
  cover: '',
  priority: 0 as number | null,
})

const previewCover = computed(() => (/^https?:\/\//i.test(formData.cover) ? formData.cover : ''))

function resetForm() {
  formData.appName = appInfo.value?.appName ?? ''
  formData.cover = appInfo.value?.cover ?? ''
  formData.priority = appInfo.value?.priority ?? 0
  saveError.value = ''
  formRef.value?.clearValidate()
}

const focusFirstError: NonNullable<FormProps['onFinishFailed']> = ({ errorFields }) => {
  saveError.value = ''
  const firstField = errorFields[0]?.name.join('_')
  if (firstField) document.getElementById('editApp_' + firstField)?.focus()
}

watch(
  [appId, adminEdit, userId, userRole, retryCount],
  async ([id, admin, actor, role], _, onCleanup) => {
    const controller = new AbortController()
    onCleanup(() => controller.abort())
    appInfo.value = undefined
    loadError.value = ''
    submitting.value = false
    loading.value = true

    try {
      if (!actor || (admin && role !== 'admin')) {
        message.warning(admin ? '需要管理员权限' : '请登录后编辑应用')
        await router.replace(admin ? '/user/login' : returnTo.value)
        return
      }

      if (!/^[1-9]\d*$/.test(id)) {
        loadError.value = '应用 ID 无效'
        return
      }

      const getApp = admin ? getAppVoByIdByAdmin : getAppVoById
      // 路由中的长整数 ID 必须以字符串传给后端。
      const { data } = await getApp({ id: id as unknown as number }, { signal: controller.signal })
      if (controller.signal.aborted) return
      if (data.code !== 0 || !data.data) {
        loadError.value = data.message || '无法加载应用，请重试'
        return
      }

      const app = data.data
      if (String(app.id) !== id) {
        loadError.value = '返回的应用与当前页面不一致，请重试'
        return
      }
      if (!admin && String(app.userId) !== String(actor)) {
        message.warning('只有作品所有者可以编辑应用')
        await router.replace(returnTo.value)
        return
      }
      appInfo.value = app
      resetForm()
    } catch {
      if (!controller.signal.aborted) loadError.value = '无法加载应用，请重试'
    } finally {
      if (!controller.signal.aborted) loading.value = false
    }
  },
  { immediate: true },
)

async function handleSubmit() {
  const app = appInfo.value
  if (!canEdit.value || !app?.id || submitting.value) return
  const returnTarget = returnTo.value
  const appName = formData.appName
  const priority = formData.priority
  if (adminEdit.value && priority === null) return
  const editPath = route.path
  const editor = userId.value
  const isCurrent = () =>
    route.path === editPath && userId.value === editor && appInfo.value === app && canEdit.value

  submitting.value = true
  saveError.value = ''
  try {
    const { data } = adminEdit.value
      ? await updateAppByAdmin({
          id: app.id,
          appName,
          cover: formData.cover,
          priority: priority ?? undefined,
        })
      : await updateApp({ id: app.id, appName })
    if (!isCurrent()) return
    if (data.code === 0 && data.data === true) {
      message.success('已保存修改')
      await router.replace(returnTarget)
    } else {
      saveError.value = data.message || '保存失败，请重试'
    }
  } catch {
    if (isCurrent()) saveError.value = '无法保存，请检查网络后重试'
  } finally {
    if (isCurrent()) submitting.value = false
  }
}
</script>
