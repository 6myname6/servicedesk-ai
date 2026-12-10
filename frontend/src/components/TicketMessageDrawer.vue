<script setup>
import { computed } from 'vue'

import ConversationThread from '@/components/ConversationThread.vue'
import { useAuthStore } from '@/stores/auth'
import { TERMINAL_STATUSES } from '@/utils/dict'

/**
 * 工单详情页的私信抽屉。
 *
 * <p>入口只对本单报修人与当前接单工程师可见（开发文档 6.2 P-04）；对话对象固定为
 * 另一方，工单终态后转为只读历史。打开时才挂载消息面板，关闭即销毁并停止轮询。</p>
 */
const props = defineProps({
  /** 抽屉是否打开，配合 v-model 使用。 */
  modelValue: { type: Boolean, default: false },
  /** 工单详情，取自接口 2.3。 */
  ticket: { type: Object, default: null }
})

const emit = defineEmits(['update:modelValue'])

const auth = useAuthStore()

/** 抽屉显隐代理。 */
const visible = computed({
  get: () => props.modelValue,
  set: (value) => emit('update:modelValue', value)
})

/** 当前用户 ID。 */
const selfId = computed(() => auth.user?.id)

/** 当前用户是本单报修人。 */
const isReporter = computed(() => Boolean(props.ticket) && selfId.value === props.ticket.reporter?.id)

/** 当前用户是本单当前接单工程师。 */
const isAssignee = computed(() => Boolean(props.ticket) && selfId.value === props.ticket.assignee?.id)

/** 私信对象：报修人对接单工程师，工程师对报修人。 */
const peer = computed(() => {
  if (!props.ticket) {
    return null
  }
  return isReporter.value ? props.ticket.assignee : props.ticket.reporter
})

/** 工单是否已结束。 */
const isTerminal = computed(() => TERMINAL_STATUSES.includes(props.ticket?.status))

/** 是否只读：未派单没有会话，终态后冻结历史。 */
const readonly = computed(() => !props.ticket?.assignee || isTerminal.value)

/** 只读原因。 */
const readonlyText = computed(() =>
  props.ticket?.assignee
    ? '工单已结束，私信仅可查看历史消息'
    : '工单尚未派单，暂不能发送私信'
)

/** 对方姓名首字。 */
const peerInitial = computed(() => (peer.value?.displayName || '私').slice(0, 1))
</script>

<template>
  <el-drawer v-model="visible" size="480px" class="message-drawer" :destroy-on-close="true">
    <template #header>
      <div class="drawer-head">
        <span class="drawer-head__avatar">{{ peerInitial }}</span>
        <span class="drawer-head__text">
          <strong>与 {{ peer?.displayName || '对方' }} 的私信</strong>
          <em>
            工单 {{ ticket?.ticketNo || '—' }}
            <template v-if="ticket?.status"> · {{ isTerminal ? '已结束' : '处理中' }}</template>
          </em>
        </span>
      </div>
    </template>

    <div v-if="visible && ticket?.id" class="drawer-thread">
      <ConversationThread
        :key="ticket.id"
        :ticket-id="ticket.id"
        :readonly="readonly"
        :readonly-text="readonlyText"
      />
    </div>
  </el-drawer>
</template>

<style scoped>
.drawer-head {
  display: flex;
  align-items: center;
  gap: 10px;
}

.drawer-head__avatar {
  width: 36px;
  height: 36px;
  flex-shrink: 0;
  border-radius: 50%;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  background: linear-gradient(135deg, #19c6b4, #0f8f86);
  color: #fff;
  font-size: 14px;
  font-weight: 600;
}

.drawer-head__text {
  display: flex;
  flex-direction: column;
  line-height: 1.35;
}

.drawer-head__text strong {
  font-size: 14px;
  color: var(--sd-text);
}

.drawer-head__text em {
  font-style: normal;
  font-size: 11px;
  color: var(--sd-text-muted);
}

.drawer-thread {
  flex: 1;
  min-height: 0;
  display: flex;
}
</style>

<style>
/* 抽屉内容区交给消息面板铺满，避免默认内边距把输入框挤出视口 */
.message-drawer .el-drawer__body {
  padding: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
</style>
