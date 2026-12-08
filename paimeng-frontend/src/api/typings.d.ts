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
    hasDetail?: boolean
    detail?: ProcessStepDetail | null
    detailDeferred?: boolean
  }

  type AgentProcessOutcome = 'success' | 'failed' | 'cancelled'
  type AgentProcessStepStatus = 'running' | 'completed' | 'failed' | 'cancelled'

  type ProcessStepDetail =
    | {
        kind: 'tool'
        toolName: string
        arguments: string
        output: string | null
        outputFormat?: 'code' | 'json' | 'text' | null
        filePath?: string | null
        truncated?: boolean
      }
    | {
        kind: 'build'
        stage: 'install' | 'build' | 'workspace' | 'container' | null
        log: string | null
        truncated?: boolean
      }

  type ProcessStepDetailResponse = {
    messageId: string
    stepId: string
    kind: 'tool' | 'build'
    status: AgentProcessStepStatus
    detail: ProcessStepDetail
  }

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
        hasDetail?: boolean
        detail?: Extract<ProcessStepDetail, { kind: 'tool' }> | null
      }
    | {
        id: string
        kind: 'build'
        attempt?: number
        label?: string
        status: AgentProcessStepStatus
        summary?: string
        hasDetail?: boolean
        detail?: Extract<ProcessStepDetail, { kind: 'build' }> | null
      }

  type AgentProcessRecord = {
    version: 1
    startedAt: string
    finishedAt: string
    durationMs: number
    outcome: AgentProcessOutcome
    items: AgentProcessItem[]
    truncated?: boolean
  }

  type ChatTaskTerminalEvent = {
    taskId: string
    eventId?: string
    status: AgentProcessOutcome
    code?: string
    message?: string
    content?: string | null
    processRecord?: AgentProcessRecord | null
    buildResult?: Record<string, unknown> | null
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

  type WorkspaceStatus = {
    repositoryState: 'uninitialized' | 'ready' | 'unknown'
    headCommit: { shortHash: string; message: string } | null
    hasUncommitted: boolean | null
    stashCount: number | null
    hasActiveTask: boolean
    writerPending: boolean
    deployable: boolean
    reasonCode: string | null
  }

  type WorkspaceConflict = {
    reasonCode?: string
    data?: { reasonCode?: string } | null
    message?: string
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
