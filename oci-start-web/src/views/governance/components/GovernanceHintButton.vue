<script setup lang="ts">
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'

const props = withDefaults(defineProps<{
  text: string
  title?: string
  variant?: 'info' | 'warn'
  size?: 'md' | 'sm'
  placement?: 'bottom-end' | 'bottom-start' | 'bottom' | 'top' | 'right' | 'left'
  width?: number
  ariaLabel?: string
}>(), {
  title: '',
  variant: 'info',
  size: 'md',
  placement: 'bottom-end',
  width: 360,
  ariaLabel: '',
})

const { locale } = useI18n()

const defaultAriaLabel = computed(() => {
  if (props.ariaLabel) return props.ariaLabel
  if (props.title) return props.title
  const isEn = String(locale.value || '').startsWith('en')
  if (props.variant === 'warn') return isEn ? 'Important notice' : '查看重要提示'
  return isEn ? 'View description' : '查看功能说明'
})

const iconClass = computed(() =>
  props.variant === 'warn' ? 'i-mdi-alert-circle' : 'i-mdi-information',
)
</script>

<template>
  <el-popover
    trigger="click"
    :placement="placement"
    :width="width"
    popper-class="hg-hint-popover"
  >
    <template #reference>
      <button
        type="button"
        class="hg-hint-trigger"
        :class="[`is-${variant}`, `is-${size}`]"
        :aria-label="defaultAriaLabel"
        :title="defaultAriaLabel"
      >
        <i :class="iconClass" aria-hidden="true" />
      </button>
    </template>

    <div class="hg-hint-pop-body" :class="`is-${variant}`">
      <div v-if="title" class="hg-hint-pop-title">
        <i :class="iconClass" aria-hidden="true" />
        <span>{{ title }}</span>
      </div>
      <div class="hg-hint-pop-text">
        <i v-if="!title" :class="[iconClass, 'hg-hint-inline-ic']" aria-hidden="true" />
        <span>{{ text }}</span>
      </div>
    </div>
  </el-popover>
</template>

<style scoped lang="scss">
.hg-hint-trigger {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: none;
  padding: 0;
  border-radius: var(--r-btn);
  cursor: pointer;
  transition: background-color 0.16s ease, border-color 0.16s ease, transform 0.12s ease;
}

.hg-hint-trigger.is-md {
  width: 36px;
  height: 36px;
  font-size: 20px;
}

.hg-hint-trigger.is-sm {
  width: 24px;
  height: 24px;
  border-radius: 999px;
  font-size: 16px;
}

.hg-hint-trigger.is-info {
  color: var(--status-info);
  background: color-mix(in srgb, var(--status-info) 14%, var(--bg-card));
  border: 1.5px solid color-mix(in srgb, var(--status-info) 55%, transparent);
}

.hg-hint-trigger.is-info:hover {
  background: color-mix(in srgb, var(--status-info) 22%, var(--bg-card));
  border-color: var(--status-info);
}

.hg-hint-trigger.is-warn {
  color: var(--status-warn);
  background: color-mix(in srgb, var(--status-warn) 16%, var(--bg-card));
  border: 1.5px solid color-mix(in srgb, var(--status-warn) 60%, transparent);
}

.hg-hint-trigger.is-warn:hover {
  background: color-mix(in srgb, var(--status-warn) 25%, var(--bg-card));
  border-color: var(--status-warn);
}

.hg-hint-trigger:active {
  transform: scale(0.95);
}

.hg-hint-pop-body {
  display: flex;
  flex-direction: column;
  gap: 6px;
  font-family: var(--sans);
  font-size: var(--font-size-secondary);
  line-height: 1.6;
  color: var(--text-primary);
}

.hg-hint-pop-title {
  display: flex;
  align-items: center;
  gap: 6px;
  font-weight: 600;
  font-size: var(--font-size-body);
}

.hg-hint-pop-body.is-info .hg-hint-pop-title,
.hg-hint-pop-body.is-info .hg-hint-inline-ic {
  color: var(--status-info);
}

.hg-hint-pop-body.is-warn .hg-hint-pop-title,
.hg-hint-pop-body.is-warn .hg-hint-inline-ic {
  color: var(--status-warn);
}

.hg-hint-pop-text {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  white-space: pre-line;
  word-break: break-word;
}

.hg-hint-inline-ic {
  flex: none;
  font-size: 18px;
  margin-top: 2px;
}
</style>
