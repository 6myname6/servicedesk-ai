import { wsApi } from '@/api/ws'
import { useNotificationsStore } from '@/stores/notifications'

/** 心跳间隔，与开发文档 7.23.6 一致。 */
const PING_INTERVAL = 25000

/** 轮询降级间隔。 */
const POLL_INTERVAL = 20000

/** 重连退避上限。 */
const MAX_RECONNECT_DELAY = 30000

/** 连续失败多少次后启用轮询兜底。 */
const MAX_RECONNECT_ATTEMPTS_BEFORE_POLL = 3

/** 正在使用的连接。 */
let socket = null

/** 心跳定时器。 */
let pingTimer = null

/** 重连定时器。 */
let reconnectTimer = null

/** 轮询定时器。 */
let pollTimer = null

/** 连续重连失败次数。 */
let reconnectAttempts = 0

/** 是否由调用方主动停止，停止后不再自动重连。 */
let manuallyStopped = false

/**
 * 构造 WebSocket 地址。
 *
 * <p>JWT 不拼进 URL，握手只带一次性票据；https 页面使用 wss。</p>
 *
 * @param {string} ticket 一次性票据
 * @returns {string} WebSocket 地址
 */
function buildUrl(ticket) {
  const protocol = window.location.protocol === 'https:' ? 'wss' : 'ws'
  return `${protocol}://${window.location.host}/api/ws/notifications?ticket=${encodeURIComponent(ticket)}`
}

/** 启动心跳。 */
function startPing() {
  stopPing()
  pingTimer = window.setInterval(() => {
    if (socket?.readyState === WebSocket.OPEN) {
      socket.send(JSON.stringify({ type: 'PING' }))
    }
  }, PING_INTERVAL)
}

/** 停止心跳。 */
function stopPing() {
  if (pingTimer) {
    window.clearInterval(pingTimer)
    pingTimer = null
  }
}

/**
 * 启动轮询兜底。
 *
 * @param {ReturnType<typeof useNotificationsStore>} store 未读 store
 */
function startPolling(store) {
  if (pollTimer) {
    return
  }
  pollTimer = window.setInterval(() => {
    store.refreshSummary({ silent: true })
  }, POLL_INTERVAL)
}

/** 停止轮询兜底。 */
function stopPolling() {
  if (pollTimer) {
    window.clearInterval(pollTimer)
    pollTimer = null
  }
}

/**
 * 处理服务端事件。
 *
 * @param {string} raw 原始文本帧
 * @param {ReturnType<typeof useNotificationsStore>} store 未读 store
 */
function handleMessage(raw, store) {
  let event
  try {
    event = JSON.parse(raw)
  } catch {
    return
  }
  if (event.type === 'MESSAGE') {
    const isActive =
      event.conversationId === store.activeConversationId &&
      document.visibilityState === 'visible'
    if (isActive) {
      // 正在查看该会话：交给消息面板立即拉取并标记已读，不点亮红点
      window.dispatchEvent(new CustomEvent('sd:chat-message', { detail: event }))
      return
    }
    store.applyMessage(event)
    window.dispatchEvent(new CustomEvent('sd:chat-message', { detail: event }))
    return
  }
  if (event.type === 'READ') {
    store.applyRead(event)
  }
}

/**
 * 安排一次重连，超过阈值后启用轮询。
 *
 * @param {ReturnType<typeof useNotificationsStore>} store 未读 store
 */
function scheduleReconnect(store) {
  if (manuallyStopped || reconnectTimer) {
    return
  }
  reconnectAttempts += 1
  if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS_BEFORE_POLL) {
    startPolling(store)
  }
  const delay = Math.min(1000 * 2 ** (reconnectAttempts - 1), MAX_RECONNECT_DELAY)
  reconnectTimer = window.setTimeout(() => {
    reconnectTimer = null
    connect(store)
  }, delay)
}

/**
 * 建立连接：先换票据，再握手。
 *
 * @param {ReturnType<typeof useNotificationsStore>} store 未读 store
 * @returns {Promise<void>}
 */
async function connect(store) {
  if (manuallyStopped) {
    return
  }
  try {
    const ticket = await wsApi.createTicket({ silent: true })
    const next = new WebSocket(buildUrl(ticket.ticket))
    socket = next
    next.onopen = () => {
      reconnectAttempts = 0
      stopPolling()
      startPing()
      store.refreshSummary({ silent: true })
    }
    next.onmessage = (event) => handleMessage(event.data, store)
    next.onclose = () => {
      stopPing()
      if (socket === next) {
        socket = null
      }
      scheduleReconnect(store)
    }
    next.onerror = () => {
      // 具体错误统一走 onclose，避免重复安排重连
    }
  } catch {
    scheduleReconnect(store)
  }
}

/**
 * 私信实时连接单例。
 *
 * <p>整个应用只维持一条连接：登录后启动，登出或 401 时停止；
 * 断线指数退避重连，连续失败降级为 20 秒轮询。</p>
 */
export const notificationSocket = {
  /** 启动连接，重复调用不会建立第二条。 */
  start() {
    if (
      socket &&
      (socket.readyState === WebSocket.OPEN || socket.readyState === WebSocket.CONNECTING)
    ) {
      return
    }
    manuallyStopped = false
    reconnectAttempts = 0
    connect(useNotificationsStore())
  },

  /** 停止连接并清理全部定时器。 */
  stop() {
    manuallyStopped = true
    stopPing()
    stopPolling()
    if (reconnectTimer) {
      window.clearTimeout(reconnectTimer)
      reconnectTimer = null
    }
    if (socket) {
      socket.onclose = null
      socket.close()
      socket = null
    }
  }
}
