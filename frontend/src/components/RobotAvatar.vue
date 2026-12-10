<script setup>
/**
 * AI 坐席机器人头像。
 *
 * <p>用内联 SVG 而不是 Element Plus 图标：图标库没有机器人图形；
 * 颜色跟随 {@code currentColor}，可直接复用在浮动按钮、抽屉标题与消息头像上。</p>
 */
defineProps({
  /** 图形边长，单位 px */
  size: { type: [Number, String], default: 22 }
})
</script>

<template>
  <svg
    class="robot-avatar"
    :width="size"
    :height="size"
    viewBox="0 0 24 24"
    fill="none"
    stroke="currentColor"
    stroke-width="1.7"
    stroke-linecap="round"
    stroke-linejoin="round"
    aria-hidden="true"
  >
    <circle cx="12" cy="2.6" r="1.1" fill="currentColor" stroke="none" />
    <path d="M12 3.7v1.5" />
    <rect x="3.6" y="5.2" width="16.8" height="13.2" rx="4.2" />
    <circle cx="9.1" cy="10.6" r="1.3" fill="currentColor" stroke="none" />
    <circle cx="14.9" cy="10.6" r="1.3" fill="currentColor" stroke="none" />
    <path d="M9.2 14.6h5.6" />
    <path d="M3.6 9.4H2.2v4.4h1.4M20.4 9.4h1.4v4.4h-1.4" />
  </svg>
</template>

<style scoped>
.robot-avatar {
  display: block;
  flex-shrink: 0;
}
</style>
