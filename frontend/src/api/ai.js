import http, { TIMEOUT_CODE, TOKEN_KEY } from './http'

/**
 * AI 请求超时上限。
 *
 * <p>后端模型调用与各场景统一为 60 秒，前端必须比它长，否则后端还没来得及返回 503，
 * 前端就先按超时断开，用户只看到「网络异常」；这里留 10 秒网络余量。</p>
 */
const AI_TIMEOUT = 70000

/**
 * 建单分类 / 定级 / 摘要（接口文档 7.1）。
 *
 * <p>AI 失败不阻塞建单，因此标记 silent：错误提示由调用方决定是否展示。</p>
 *
 * @param {{title: string, description: string, imageUrls?: string[], deviceId?: number}} payload 分类入参
 * @returns {Promise<object>} 分类结果，见接口文档附录 A.15
 */
export function classifyTicket(payload) {
  return http.post('/ai/tickets/classify', payload, { silent: true, timeout: AI_TIMEOUT })
}

/**
 * 工单知识推荐（接口文档 7.2）。
 *
 * <p>为数据范围内用户，越权与不存在统一 404；不传 topK 时后端按默认 5 条处理。</p>
 *
 * @param {number|string} ticketId 工单 ID
 * @param {number} [topK] 引用条数，取值 1-10
 * @returns {Promise<{answer: string, citations: object[], noAnswer: boolean}>} 建议正文、引用与无命中标记
 */
export function suggestForTicket(ticketId, topK) {
  const body = topK ? { topK } : {}
  return http.post(`/ai/tickets/${ticketId}/suggest`, body, { silent: true, timeout: AI_TIMEOUT })
}

/**
 * 知识库多轮问答（接口文档 7.3）。
 *
 * <p>会话 ID 由服务端生成，前端必须原样回传；不存在、已过期或不属于本人统一返回 404。</p>
 *
 * @param {{question: string, conversationId?: string, topK?: number}} payload 问答入参
 * @returns {Promise<{conversationId: string, answer: string, citations: object[], noAnswer: boolean}>} 答案与会话 ID
 */
export function ragChat(payload) {
  return http.post('/ai/rag/chat', payload, { silent: true, timeout: AI_TIMEOUT })
}

/** 流式问答请求地址，带 context-path 前缀。 */
const RAG_STREAM_URL = '/api/ai/rag/chat/stream'

/**
 * 流式问答等待上限（毫秒），与后端 SSE 超时、接口文档附录 C 对齐。
 *
 * <p>超过该时间未收到 done 事件即中止请求，由调用方保留已收内容并提示重试。</p>
 */
const RAG_STREAM_TIMEOUT = 70000

/** HTTP 状态码兜底文案，与 `http.js` 的口径保持一致。 */
const HTTP_ERROR_MESSAGES = {
  400: '请求参数不正确',
  401: '登录已失效，请重新登录',
  403: '没有访问权限',
  404: '资源不存在或无权访问',
  409: '数据已变化，请刷新后重试',
  429: '操作过于频繁，请稍后再试',
  500: '服务端错误，请稍后再试',
  503: '依赖服务不可用，请稍后再试'
}

/**
 * 构造带业务状态码的流式请求错误。
 *
 * @param {number} code 业务/HTTP 状态码；-1 网络或中断异常，-2 请求超时
 * @param {string} message 可直接展示的中文提示
 * @returns {Error} 附带 code 字段的错误对象
 */
function buildStreamError(code, message) {
  const error = new Error(message)
  error.code = code
  return error
}

/**
 * 解析一帧 SSE 文本并分发给对应回调。
 *
 * <p>帧格式遵循 SSE 规范：`event:` 声明事件名，可多行 `data:` 以换行拼接；
 * 后端四类事件为 `citations` / `delta` / `done` / `error`。</p>
 *
 * @param {string} frame 单帧文本（不含帧分隔空行）
 * @param {{onCitations?: Function, onDelta?: Function, onDone?: Function, onError?: Function}} handlers 事件回调
 * @returns {{conversationId: string, noAnswer: boolean}|null} 收到 done 时返回汇总结果，否则返回 null
 */
function dispatchSseFrame(frame, handlers) {
  let eventName = 'message'
  const dataLines = []
  for (const line of frame.split('\n')) {
    if (!line || line.startsWith(':')) {
      continue
    }
    if (line.startsWith('event:')) {
      eventName = line.slice(6).trim()
    } else if (line.startsWith('data:')) {
      const value = line.slice(5)
      dataLines.push(value.startsWith(' ') ? value.slice(1) : value)
    }
  }
  if (!dataLines.length) {
    return null
  }
  let data
  try {
    data = JSON.parse(dataLines.join('\n'))
  } catch {
    throw buildStreamError(-1, '响应解析失败，请点击重试')
  }
  if (eventName === 'citations') {
    handlers.onCitations?.(data)
  } else if (eventName === 'delta') {
    handlers.onDelta?.(data?.text || '')
  } else if (eventName === 'done') {
    handlers.onDone?.(data)
    return { conversationId: data?.conversationId || '', noAnswer: Boolean(data?.noAnswer) }
  } else if (eventName === 'error') {
    const error = buildStreamError(
      typeof data?.code === 'number' ? data.code : 500,
      data?.message || 'AI 服务暂时不可用，请稍后重试'
    )
    handlers.onError?.(error)
    throw error
  }
  return null
}

/**
 * 对话模式流式知识问答（接口文档 7.7）。
 *
 * <p>浏览器 `EventSource` 不能携带 `Authorization` 头，因此使用 `fetch` + `ReadableStream`
 * 手工解析 SSE。事件顺序为 `citations` → `delta*` → `done`；`error` 事件与首帧前的普通 JSON
 * 错误响应统一转为带 `code` 的 Error 抛出，由调用方保留已收内容并决定是否重试。</p>
 *
 * @param {{question: string, conversationId?: string, topK?: number}} payload 问答入参
 * @param {object} [handlers] 事件回调与中止信号
 * @param {(data: {citations: object[], noAnswer: boolean}) => void} [handlers.onCitations] 收到引用事件
 * @param {(text: string) => void} [handlers.onDelta] 收到正文增量
 * @param {(data: {conversationId: string, noAnswer: boolean}) => void} [handlers.onDone] 收到结束事件
 * @param {(error: Error) => void} [handlers.onError] 收到 error 事件
 * @param {AbortSignal} [handlers.signal] 外部中止信号，可用于主动取消
 * @returns {Promise<{conversationId: string, noAnswer: boolean}>} 流正常结束后的会话 ID 与无命中标记
 */
export async function ragChatStream(payload, handlers = {}) {
  const controller = new AbortController()
  let timedOut = false
  let externalAborted = false
  const timer = setTimeout(() => {
    timedOut = true
    controller.abort()
  }, RAG_STREAM_TIMEOUT)
  const handleExternalAbort = () => {
    externalAborted = true
    controller.abort()
  }
  if (handlers.signal) {
    if (handlers.signal.aborted) {
      externalAborted = true
      controller.abort()
    } else {
      handlers.signal.addEventListener('abort', handleExternalAbort)
    }
  }

  const token = localStorage.getItem(TOKEN_KEY)
  const headers = {
    'Content-Type': 'application/json',
    // 同时声明 JSON：首帧前的 400/401/404/503 仍以普通 JSON 响应返回
    Accept: 'text/event-stream, application/json'
  }
  if (token) {
    headers.Authorization = `Bearer ${token}`
  }

  try {
    let response
    try {
      response = await fetch(RAG_STREAM_URL, {
        method: 'POST',
        headers,
        body: JSON.stringify(payload || {}),
        signal: controller.signal
      })
    } catch (error) {
      if (timedOut) {
        throw buildStreamError(TIMEOUT_CODE, '请求超时，请重试')
      }
      if (externalAborted) {
        throw buildStreamError(-1, '请求已取消')
      }
      throw buildStreamError(-1, '网络异常，请检查服务是否可用')
    }

    if (!response.ok) {
      let body = null
      try {
        body = await response.json()
      } catch {
        body = null
      }
      const code = typeof body?.code === 'number' ? body.code : response.status
      const message = body?.message || HTTP_ERROR_MESSAGES[response.status] || '请求失败，请稍后重试'
      if (response.status === 401) {
        window.dispatchEvent(new CustomEvent('sd:unauthorized'))
      }
      throw buildStreamError(code, message)
    }
    if (!response.body) {
      throw buildStreamError(-1, '当前浏览器不支持流式响应，请升级浏览器后重试')
    }

    const reader = response.body.getReader()
    const decoder = new TextDecoder('utf-8')
    let buffer = ''
    let result = null
    try {
      while (true) {
        const { done, value } = await reader.read()
        if (done) {
          break
        }
        buffer = (buffer + decoder.decode(value, { stream: true })).replace(/\r\n/g, '\n')
        let boundary = buffer.indexOf('\n\n')
        while (boundary >= 0) {
          const frame = buffer.slice(0, boundary)
          buffer = buffer.slice(boundary + 2)
          const doneResult = dispatchSseFrame(frame, handlers)
          if (doneResult) {
            result = doneResult
          }
          boundary = buffer.indexOf('\n\n')
        }
      }
      buffer += decoder.decode().replace(/\r\n/g, '\n')
      if (buffer.trim()) {
        const doneResult = dispatchSseFrame(buffer, handlers)
        if (doneResult) {
          result = doneResult
        }
      }
    } catch (error) {
      if (timedOut) {
        throw buildStreamError(TIMEOUT_CODE, '请求超时，请重试')
      }
      if (externalAborted) {
        throw buildStreamError(-1, '请求已取消')
      }
      if (error?.code !== undefined) {
        throw error
      }
      throw buildStreamError(-1, '连接中断，回答未完成，请点击重试')
    }
    if (!result) {
      // 连接正常关闭但没有收到 done：按断流处理，调用方保留已收内容并可重试
      throw buildStreamError(-1, '连接中断，回答未完成，请点击重试')
    }
    return result
  } finally {
    clearTimeout(timer)
    if (handlers.signal) {
      handlers.signal.removeEventListener('abort', handleExternalAbort)
    }
  }
}

/**
 * 查询当前用户的历史会话列表（接口文档 7.8）。
 *
 * <p>按最后活跃时间倒序，仅返回本人会话；不存在、越权等由后端统一 404 口径处理。</p>
 *
 * @param {{page?: number, size?: number}} [params] 分页参数，page 默认 1，size 默认 10、上限 100
 * @returns {Promise<{records: object[], total: number, curPage: number, pageSize: number, pages: number}>} 会话分页
 */
export function listRagSessions(params = {}) {
  return http.get('/ai/rag/sessions', { params, silent: true })
}

/**
 * 查询某次会话的全部消息（接口文档 7.9）。
 *
 * <p>会话不存在、已过期或不属于本人统一返回 404。</p>
 *
 * @param {string} conversationId 会话 ID
 * @returns {Promise<object[]>} 消息列表，按时间正序，见接口文档附录 A.30
 */
export function listRagMessages(conversationId) {
  return http.get(`/ai/rag/sessions/${encodeURIComponent(conversationId)}/messages`, { silent: true })
}

/**
 * 清空当前用户的长期记忆（接口文档 7.10）。
 *
 * <p>仅影响后续记忆召回，不影响知识库检索与历史会话、消息记录。</p>
 *
 * @returns {Promise<null>} 无返回数据
 */
export function clearRagMemory() {
  return http.delete('/ai/rag/memory', { silent: true })
}

/**
 * 提交自然语言目标并发起一次 Agent 工作模式运行（接口文档 7.4）。
 *
 * <p>非流式结构化返回；服务端整次运行墙钟上限 60 秒，前端等待上限取 70 秒与之对齐。
 * 标记 silent：失败原因由工作页签自行展示并给出重试入口。</p>
 *
 * @param {{message: string, conversationId?: string}} payload 工作模式入参，message 必填 ≤2000 字
 * @returns {Promise<{runId: number, status: string, answer: string, citations: object[], pendingAction?: object, confirmToken?: string}>}
 *          运行结果：状态、最终回答/可读原因、知识引用；待确认时附带待确认动作与一次性确认令牌
 */
export function agentChat(payload) {
  return http.post('/ai/agent/chat', payload, { silent: true, timeout: AI_TIMEOUT })
}

/**
 * 确认或取消待执行的写操作（接口文档 7.5）。
 *
 * <p>确认凭证一次性、5 分钟过期、绑定发起人；重复确认、过期、他人使用由后端返回可读错误码。
 * 前端等待上限与服务端写工具执行时长对齐，取 70 秒。</p>
 *
 * @param {{runId: number, confirmToken: string, approved: boolean}} payload 确认入参，approved=true 执行 / false 取消
 * @returns {Promise<{runId: number, status: string, answer: string}>} 运行终态与执行结果说明
 */
export function agentConfirm(payload) {
  return http.post('/ai/agent/confirm', payload, { silent: true, timeout: AI_TIMEOUT })
}

/**
 * 查询一次 Agent 运行的轨迹详情（接口文档 7.6）。
 *
 * <p>仅运行发起人与管理员可查看，其他用户与不存在的运行统一返回 404。</p>
 *
 * @param {number|string} runId 运行 ID
 * @returns {Promise<{runId: number, goal: string, status: string, stepCount: number, totalTokens: number, latencyMs: number, answer: string, citations: object[], steps: object[]}>}
 *          运行详情与按步序号正序排列的步骤明细，字段见接口文档附录 A.16
 */
export function getAgentRun(runId) {
  return http.get(`/ai/runs/${encodeURIComponent(runId)}`, { silent: true })
}
