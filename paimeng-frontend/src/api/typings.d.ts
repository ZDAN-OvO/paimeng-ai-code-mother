declare namespace API {
  type CreateChatTaskRequest = {
    appId: string
    message: string
    clientRequestId: string
    imageIds?: string[]
  }

  type ChatTaskStatus = 'running' | 'committing' | 'succeeded' | 'success' | 'failed' | 'cancelled'

  type CreateChatTaskResult = {
    taskId: string | null
    appId: string
    status?: ChatTaskStatus
    reused: boolean
    conflict: boolean
    code?: string
    message?: string
  }

  type ActiveChatTask = {
    taskId: string
    appId: string
    status: ChatTaskStatus
    resultCommitted: boolean
    streamAvailable: boolean
    startedAt?: string
    historyPreview?: SourceHistoryPreview
  }

  type ChatTaskResponse<T> = {
    code: number
    data?: T
    message?: string
  }

  type ChatTaskMessageEvent = { taskId: string; d: string }

  type ChatTaskStatusEvent = {
    taskId: string
    phase:
      | 'process_reply'
      | 'tool_running'
      | 'tool_completed'
      | 'tool_failed'
      | 'building'
      | 'repairing'
      | 'committing'
      | 'resync_required'
    message?: string
    attempt?: number
    toolName?: string
    itemId?: string
    label?: string
    text?: string
    target?: string
    summary?: string
    status?: AgentProcessStepStatus
    isError?: boolean
  }

  type AgentProcessOutcome = 'success' | 'failed' | 'cancelled'
  type AgentProcessStepStatus = 'running' | 'completed' | 'failed'

  type AgentProcessItem =
    | { id: string; kind: 'reply'; text: string }
    | {
        id: string
        kind: 'tool'
        toolName?: string
        label?: string
        target?: string
        status: AgentProcessStepStatus
        summary?: string
      }
    | {
        id: string
        kind: 'build'
        attempt?: number
        label?: string
        status: AgentProcessStepStatus
        summary?: string
      }

  type AgentProcessRecord = {
    version: 1
    startedAt: string
    finishedAt: string
    durationMs: number
    outcome: AgentProcessOutcome
    items: AgentProcessItem[]
  }

  type ChatTaskTerminalEvent = {
    taskId: string
    status: AgentProcessOutcome
    code?: string
    message?: string
    content?: string | null
    processRecord?: AgentProcessRecord | null
    chatOnly?: boolean
    buildResult?: Record<string, unknown> | null
  }

  type SourceHistoryPreview = {
    buildId: string
    artifactId: string
    commitId: string
    previewUrl: string
    expiresAt?: string
  }

  type AppSourcePreview = {
    artifactId: string
    commitId: string
    url: string
    expiresAt: string | null
    stale: boolean
  }

  type AppDeploymentConfirmation = {
    artifactId: string
    commitId: string
    token: string
    expiresAt: string
  }

  type AppPublication = {
    artifactId: string
    commitId: string
    url: string | null
    status: 'PUBLISHED' | 'BACKUP_PENDING' | 'BACKUP_UNVERIFIED' | 'CONFIRMATION_EXPIRED'
  }

  type AppSourceStatus = {
    appId: string
    versioned: boolean
    workspaceStatus: 'NEW' | 'ACTIVE' | 'RECLAIMED' | 'DELETING' | null
    delivery: {
      preview: AppSourcePreview | null
      publication: AppPublication | null
      legacyPreview?: { url: string; expiresAt: string } | null
      legacyPublicationUrl?: string | null
    } | null
    draftCommitId?: string | null
    draftDirty?: boolean | null
    latestBuild?: {
      buildId: string
      commitId: string
      status: 'preparing' | 'running' | 'received' | 'succeeded' | 'failed' | 'cancelled'
      artifactId?: string | null
      errorCode?: string | null
    } | null
  }

  type CancelChatTaskResult = {
    taskId?: string
    status?: ChatTaskStatus
    code?: string
    message?: string
  }

  type ChatImageAttachment = {
    id: string
    url: string
    mimeType: string
    sizeBytes: number
    width: number
    height: number
  }

  type AppAddRequest = {
    initPrompt?: string
    initImageIds?: string[]
  }

  type AppAdminUpdateRequest = {
    id?: number
    appName?: string
    cover?: string
    priority?: number
  }

  type AppDeployRequest = {
    appId?: number
  }

  type AppQueryRequest = {
    pageNum?: number
    pageSize?: number
    sortField?: string
    sortOrder?: string
    id?: number
    appName?: string
    cover?: string
    initPrompt?: string
    codeGenType?: string
    deployKey?: string
    priority?: number
    userId?: number
  }

  type AppUpdateRequest = {
    id?: number
    appName?: string
  }

  type AppVO = {
    id?: number
    appName?: string
    cover?: string
    initPrompt?: string
    codeGenType?: string
    sourceVersioned?: boolean
    deployKey?: string
    deployedTime?: string
    priority?: number
    userId?: number
    createTime?: string
    updateTime?: string
    user?: UserVO
  }

  type BaseResponseAppVO = {
    code?: number
    data?: AppVO
    message?: string
  }

  type BaseResponseBoolean = {
    code?: number
    data?: boolean
    message?: string
  }

  type BaseResponseLoginUserVO = {
    code?: number
    data?: LoginUserVO
    message?: string
  }

  type BaseResponseLong = {
    code?: number
    data?: number
    message?: string
  }

  type BaseResponsePageAppVO = {
    code?: number
    data?: PageAppVO
    message?: string
  }

  type BaseResponsePageChatHistory = {
    code?: number
    data?: PageChatHistory
    message?: string
  }

  type BaseResponsePageUserVO = {
    code?: number
    data?: PageUserVO
    message?: string
  }

  type BaseResponseString = {
    code?: number
    data?: string
    message?: string
  }

  type BaseResponseUser = {
    code?: number
    data?: User
    message?: string
  }

  type BaseResponseUserVO = {
    code?: number
    data?: UserVO
    message?: string
  }

  type ChatHistory = {
    id?: string
    message?: string
    messageType?: string
    appId?: string
    userId?: string
    taskId?: string
    createTime?: string
    updateTime?: string
    isDelete?: number
    processRecord?: AgentProcessRecord | null
    attachments?: ChatImageAttachment[] | null
  }

  type ChatHistoryQueryRequest = {
    pageNum?: number
    pageSize?: number
    sortField?: string
    sortOrder?: string
    id?: number
    message?: string
    messageType?: string
    appId?: number
    userId?: number
    lastCreateTime?: string
  }

  type chatToGenCodeParams = {
    appId: number
    message: string
  }

  type DeleteRequest = {
    id?: number
  }

  type downloadAppCodeParams = {
    appId: number
  }

  type getAppVOByIdByAdminParams = {
    id: number
  }

  type getAppVOByIdParams = {
    id: number
  }

  type getUserByIdParams = {
    id: number
  }

  type getUserVOByIdParams = {
    id: number
  }

  type listAppChatHistoryParams = {
    appId: string | number
    pageSize?: number
    lastCreateTime?: string
    lastId?: string
  }

  type LoginUserVO = {
    id?: number
    userAccount?: string
    userName?: string
    userAvatar?: string
    userProfile?: string
    userRole?: string
    createTime?: string
  }

  type PageAppVO = {
    records?: AppVO[]
    pageNumber?: number
    pageSize?: number
    totalPage?: number
    totalRow?: number
    optimizeCountQuery?: boolean
  }

  type PageChatHistory = {
    records?: ChatHistory[]
    pageNumber?: number
    pageSize?: number
    totalPage?: number
    totalRow?: number
    optimizeCountQuery?: boolean
  }

  type PageUserVO = {
    records?: UserVO[]
    pageNumber?: number
    pageSize?: number
    totalPage?: number
    totalRow?: number
    optimizeCountQuery?: boolean
  }

  type ServerSentEventString = true

  type serveStaticResourceParams = {
    deployKey: string
  }

  type User = {
    id?: number
    userAccount?: string
    userPassword?: string
    userName?: string
    userAvatar?: string
    userProfile?: string
    userRole?: string
    editTime?: string
    createTime?: string
    updateTime?: string
    isDelete?: number
  }

  type UserLoginRequest = {
    userAccount?: string
    userPassword?: string
  }

  type UserQueryRequest = {
    pageNum?: number
    pageSize?: number
    sortField?: string
    sortOrder?: string
    id?: number
    userName?: string
    userAccount?: string
    userProfile?: string
    userRole?: string
  }

  type UserRegisterRequest = {
    userAccount?: string
    userPassword?: string
    checkPassword?: string
  }

  type UserUpdateRequest = {
    id?: number
    userName?: string
    userAvatar?: string
    userProfile?: string
    userRole?: string
  }

  type UserVO = {
    id?: number
    userAccount?: string
    userName?: string
    userAvatar?: string
    userProfile?: string
    userRole?: string
  }
}
