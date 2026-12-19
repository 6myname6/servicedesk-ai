<script setup>
import { computed } from 'vue'

/**
 * 写操作待确认卡片（接口文档 7.4.3 / 7.5）。
 *
 * <p>展示将要执行的写工具、人类可读影响说明与入参摘要；确认与取消按钮在请求执行期间
 * 同时进入加载态并禁用，避免重复点击。凭证过期时只展示「重新发起」入口。</p>
 */
const props = defineProps({
  /** 待确认动作：toolName、summary、arguments，均来自接口 7.4 响应 */
  action: {
    type: Object,
    required: true
  },
  /** 确认凭证是否已失效（本地超过 5 分钟或服务端返回 409/404） */
  expired: {
    type: Boolean,
    default: false
  },
  /** 当前确认动作加载态：'' 无 / 'confirm' 确认中 / 'cancel' 取消中 */
  loading: {
    type: String,
    default: ''
  },
  /** 卡片内的可读提示，例如服务端拒绝原因 */
  message: {
    type: String,
    default: ''
  }
})

/** 触发确认、取消或重新发起；由工作页签发起真实请求。 */
const emit = defineEmits(['confirm', 'cancel', 'reinitiate'])

/** 写工具中文名，未收录时回退为工具名本身。 */
const TOOL_LABELS = {
  create_ticket: '建单',
  assign_ticket: '派单',
  escalate_ticket: '升级'
}

/** 常见入参字段中文名，其余字段原样展示键名。 */
const ARG_LABELS = {
  customerId: '客户 ID',
  deviceId: '设备 ID',
  ticketId: '工单 ID',
  assigneeId: '工程师 ID',
  title: '标题',
  description: '描述',
  category: '分类',
  urgency: '紧急度',
  reason: '升级原因'
}

/** 写工具中文名。 */
const toolLabel = computed(() => TOOL_LABELS[props.action?.toolName] || props.action?.toolName || '写操作')

/** 入参摘要条目：值统一转成可读文本，空值不展示。 */
const argEntries = computed(() => {
  const args = props.action?.arguments || {}
  return Object.entries(args)
    .filter(([, value]) => value !== null && value !== undefined && value !== '')
    .map(([key, value]) => ({
      key,
      label: ARG_LABELS[key] || key,
      value: typeof value === 'object' ? JSON.stringify(value) : String(value)
    }))
})

/** 是否处于任一按钮加载中，加载期间两个按钮都禁用。 */
const busy = computed(() => Boolean(props.loading))
</script>

<template>
  <section class="pending" :aria-busy="busy">
    <header class="pending__head">
      <span class="pending__tag">待确认写操作</span>
      <strong class="pending__tool">
        {{ toolLabel }}
        <em class="mono">{{ action.toolName }}</em>
      </strong>
    </header>

    <p v-if="action.summary" class="pending__summary">{{ action.summary }}</p>

    <dl v-if="argEntries.length" class="pending__args">
      <template v-for="item in argEntries" :key="item.key">
        <dt>{{ item.label }}</dt>
        <dd>{{ item.value }}</dd>
      </template>
    </dl>

    <p v-if="message" class="pending__message">{{ message }}</p>

    <div v-if="expired" class="pending__expired">
      <span>确认凭证已失效，本次操作未执行。请重新发起并再次确认。</span>
      <el-button type="primary" size="small" @click="emit('reinitiate')">重新发起</el-button>
    </div>
    <div v-else class="pending__actions">
      <el-button size="small" :disabled="busy" :loading="loading === 'cancel'" @click="emit('cancel')">
        取消
      </el-button>
      <el-button type="primary" size="small" :disabled="busy" :loading="loading === 'confirm'" @click="emit('confirm')">
        确认执行
      </el-button>
    </div>
  </section>
</template>

<style scoped>
.pending {
  display: flex;
  flex-direction: column;
  gap: 9px;
  padding: 12px;
  border-radius: 11px;
  border: 1px solid #ffe3ba;
  background: #fffaf1;
}

.pending__head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.pending__tag {
  padding: 2px 7px;
  border-radius: 5px;
  background: #fff0d6;
  color: #b45309;
  font-size: 10px;
  font-weight: 600;
}

.pending__tool {
  font-size: 12.5px;
  color: var(--sd-text);
  display: inline-flex;
  align-items: baseline;
  gap: 6px;
}

.pending__tool em {
  font-style: normal;
  font-size: 10px;
  font-weight: 400;
  color: var(--sd-text-muted);
}

.pending__summary {
  margin: 0;
  font-size: 12px;
  line-height: 1.75;
  color: var(--sd-text);
}

.pending__args {
  display: grid;
  grid-template-columns: auto 1fr;
  gap: 4px 10px;
  margin: 0;
  padding: 8px 10px;
  border-radius: 8px;
  background: #fff;
  border: 1px solid #f3e5cd;
  font-size: 11px;
  line-height: 1.6;
}

.pending__args dt {
  color: var(--sd-text-muted);
  white-space: nowrap;
}

.pending__args dd {
  margin: 0;
  color: var(--sd-text-secondary);
  word-break: break-word;
}

.pending__message {
  margin: 0;
  font-size: 11px;
  line-height: 1.6;
  color: #d03050;
}

.pending__expired {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding-top: 2px;
  font-size: 11px;
  line-height: 1.6;
  color: #b45309;
}

.pending__actions {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
  padding-top: 2px;
}
</style>
