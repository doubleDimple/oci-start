<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import { useI18n } from 'vue-i18n'

const props = withDefaults(
  defineProps<{
    value: string
    truncate?: boolean
    compact?: boolean
    plain?: boolean
    headChars?: number
    tailChars?: number
    showCopyLabel?: boolean
    hoverOnly?: boolean
    ariaLabel?: string
  }>(),
  {
    truncate: false,
    compact: false,
    plain: false,
    headChars: 12,
    tailChars: 6,
    showCopyLabel: false,
    hoverOnly: false,
    ariaLabel: '',
  },
)

const { t } = useI18n()
const revealed = ref(false)
const copyState = ref<'idle' | 'copied' | 'failed'>('idle')
const liveMessage = ref('')
let timer: ReturnType<typeof setTimeout> | undefined
let lastAnnounced = ''

const displayText = computed(() => {
  const val = props.value || ''
  if (!val) return '—'
  if (props.compact) {
    const threshold = props.headChars + props.tailChars + 3
    if (val.length <= threshold) return val
    return `${val.slice(0, props.headChars)}...${val.slice(-props.tailChars)}`
  }
  if (!props.truncate || revealed.value || val.length <= 28) return val
  return `${val.slice(0, 18)}...${val.slice(-8)}`
})

function toggleReveal() {
  revealed.value = !revealed.value
}

function legacyCopy(text: string): boolean {
  const previousFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null
  const field = document.createElement('textarea')
  field.value = text
  field.setAttribute('readonly', '')
  field.style.cssText = 'position:fixed;inset-block-start:0;opacity:0'
  document.body.append(field)
  field.select()
  try {
    return document.execCommand('copy')
  } finally {
    field.remove()
    previousFocus?.focus({ preventScroll: true })
  }
}

function announce(ok: boolean) {
  if (timer) clearTimeout(timer)
  copyState.value = ok ? 'copied' : 'failed'
  let msg = t(ok ? 'redwood.copied' : 'redwood.copyFailed')
  if (msg === lastAnnounced) msg += '\u00A0'
  lastAnnounced = msg
  liveMessage.value = msg
  timer = setTimeout(() => {
    copyState.value = 'idle'
    liveMessage.value = ''
  }, 1800)
}

async function copyValue() {
  const text = (props.value || '').trim()
  if (!text) return
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(text)
      announce(true)
      return
    }
    announce(legacyCopy(text))
  } catch {
    announce(legacyCopy(text))
  }
}

onBeforeUnmount(() => {
  if (timer) clearTimeout(timer)
})
</script>

<template>
  <span class="rw-copyable" :class="{ 'is-hover-only': props.hoverOnly, 'is-compact': props.compact }">
    <span
      v-if="props.plain"
      class="rw-copyable-plain"
      :title="props.value || undefined"
    >{{ displayText }}</span>
    <code
      v-else
      class="rw-copyable-text"
      :class="{ 'is-ocid': props.truncate || props.compact, 'is-single-line': props.compact || (props.truncate && !revealed) }"
      :title="props.value || undefined"
    >{{ displayText }}</code>

    <button
      v-if="!props.compact && props.truncate && props.value && props.value.length > 28"
      type="button"
      class="rw-copy-btn"
      :aria-pressed="revealed"
      @click="toggleReveal"
    >
      <i :class="revealed ? 'i-mdi-eye-off-outline' : 'i-mdi-eye-outline'" aria-hidden="true" />
      <span>{{ t(revealed ? 'redwood.hide' : 'redwood.show') }}</span>
    </button>

    <span v-if="props.value" class="rw-copy-anchor">
      <button
        type="button"
        class="rw-copy-btn"
        :data-copied="copyState === 'copied' ? '' : undefined"
        :data-failed="copyState === 'failed' ? '' : undefined"
        :aria-label="props.showCopyLabel ? undefined : (props.ariaLabel || t('redwood.copy'))"
        :title="props.ariaLabel || t('redwood.copy')"
        @click="copyValue"
      >
        <i :class="copyState === 'copied' ? 'i-mdi-check' : 'i-mdi-content-copy'" aria-hidden="true" />
        <span v-if="props.showCopyLabel">{{ t('redwood.copy') }}</span>
      </button>
      <span class="rw-copy-bubble" :class="{ visible: copyState !== 'idle' }" role="status">{{ liveMessage }}</span>
    </span>
  </span>
</template>

<style scoped>
.rw-copyable {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  max-width: 100%;
}
.rw-copyable.is-compact {
  flex-wrap: nowrap;
  gap: 5px;
}
.rw-copyable-plain {
  font-size: 13px;
  font-weight: 600;
  color: var(--rw-text);
  white-space: nowrap;
}
.rw-copyable-text {
  font-family: var(--mono);
  font-size: 12.5px;
  color: var(--rw-text);
  word-break: break-all;
}
.rw-copyable-text.is-single-line {
  white-space: nowrap;
  word-break: normal;
}
.rw-copyable-text.is-ocid {
  padding: 2px 6px;
  border-radius: 3px;
  background: var(--rw-surface-subtle);
  color: var(--rw-text-2);
  font-size: 12px;
}
.rw-copy-anchor {
  position: relative;
  display: inline-flex;
  align-items: center;
}
.rw-copy-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 4px;
  min-inline-size: 24px;
  min-block-size: 24px;
  padding: 2px 6px;
  border: 1px solid var(--rw-border);
  border-radius: 4px;
  background: var(--rw-surface);
  color: var(--rw-text-2);
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}
.rw-copy-btn:hover {
  border-color: var(--rw-pine);
  color: var(--rw-pine);
  background: var(--rw-pine-bg);
}
.rw-copy-btn:focus-visible {
  outline: 2px solid var(--rw-pine);
  outline-offset: 2px;
}
.rw-copy-btn[data-copied] {
  border-color: var(--rw-ok);
  color: var(--rw-ok);
  background: var(--rw-ok-bg);
}
.rw-copy-btn[data-failed] {
  border-color: var(--rw-danger);
  color: var(--rw-danger);
  background: var(--rw-danger-bg);
}
.rw-copy-bubble {
  position: absolute;
  inset-block-end: calc(100% + 5px);
  inset-inline-start: 50%;
  transform: translateX(-50%);
  padding: 2px 7px;
  border-radius: 3px;
  background: #312d2a;
  color: #f7f5f2;
  font-size: 11px;
  font-weight: 600;
  white-space: nowrap;
  pointer-events: none;
  opacity: 0;
  z-index: 40;
  transition: opacity 130ms ease;
}
.rw-copy-bubble.visible {
  opacity: 1;
}

@media (hover: hover) {
  .rw-copyable.is-hover-only .rw-copy-btn {
    opacity: 0;
    transition: opacity 130ms ease;
  }
  .rw-copyable.is-hover-only:hover .rw-copy-btn,
  .rw-copyable.is-hover-only:focus-within .rw-copy-btn,
  .rw-copyable.is-hover-only .rw-copy-btn:focus-visible,
  .rw-copyable.is-hover-only .rw-copy-btn[data-copied],
  .rw-copyable.is-hover-only .rw-copy-btn[data-failed] {
    opacity: 1;
  }
}
</style>
