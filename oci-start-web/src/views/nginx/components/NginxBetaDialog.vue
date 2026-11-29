<script setup lang="ts">
import { nextTick, onBeforeUnmount, onMounted, ref, useId } from 'vue'
import PrimaryBtn from '@/components/PrimaryBtn.vue'
import { useNginx, useNginxText } from '../useNginx'

const STORAGE_KEY = 'oci_nginx_beta_notice_silenced_v1'
const SESSION_KEY = 'oci_nginx_beta_notice_seen_v1'

const { n } = useNginxText()
const store = useNginx()
const dialogRef = ref<HTMLDialogElement | null>(null)
const titleId = useId()
const dontShowAgain = ref(readStorage(STORAGE_KEY) === '1')
let overlayCounted = false
let cleanupFallback: (() => void) | null = null

function readStorage(key: string, session = false): string | null {
  try {
    return (session ? window.sessionStorage : window.localStorage).getItem(key)
  } catch {
    return null
  }
}

function writeStorage(key: string, value: string | null, session = false) {
  try {
    const target = session ? window.sessionStorage : window.localStorage
    if (value == null) target.removeItem(key)
    else target.setItem(key, value)
  } catch {
    /* ignore storage quota or private-mode restrictions */
  }
}

function open() {
  const dialog = dialogRef.value
  if (!dialog || dialog.open) return
  dontShowAgain.value = readStorage(STORAGE_KEY) === '1'
  dialog.showModal()
  if (!overlayCounted) {
    overlayCounted = true
    store.extraOverlays.value += 1
  }
}

function onClose() {
  const dialog = dialogRef.value
  if (dialog) {
    // Read and reset returnValue so stale values cannot leak on subsequent Esc dismissals.
    void dialog.returnValue
    dialog.returnValue = ''
  }
  writeStorage(SESSION_KEY, '1', true)
  writeStorage(STORAGE_KEY, dontShowAgain.value ? '1' : null, false)
  if (overlayCounted) {
    overlayCounted = false
    store.extraOverlays.value = Math.max(0, store.extraOverlays.value - 1)
  }
}

onMounted(() => {
  const dialog = dialogRef.value
  if (dialog && !('closedBy' in HTMLDialogElement.prototype)) {
    const outside = (event: PointerEvent) => {
      const rect = dialog.getBoundingClientRect()
      return event.clientX < rect.left
        || event.clientX > rect.right
        || event.clientY < rect.top
        || event.clientY > rect.bottom
    }
    let pressedOutside = false
    const onPointerDown = (event: PointerEvent) => { pressedOutside = outside(event) }
    const onPointerUp = (event: PointerEvent) => {
      if (pressedOutside && outside(event) && dialog.open) dialog.close()
      pressedOutside = false
    }
    dialog.addEventListener('pointerdown', onPointerDown)
    dialog.addEventListener('pointerup', onPointerUp)
    cleanupFallback = () => {
      dialog.removeEventListener('pointerdown', onPointerDown)
      dialog.removeEventListener('pointerup', onPointerUp)
    }
  }

  if (readStorage(STORAGE_KEY) !== '1' && readStorage(SESSION_KEY, true) !== '1') {
    void nextTick(() => open())
  }
})

onBeforeUnmount(() => {
  cleanupFallback?.()
  if (overlayCounted) {
    overlayCounted = false
    store.extraOverlays.value = Math.max(0, store.extraOverlays.value - 1)
  }
})

defineExpose({ open })
</script>

<template>
  <dialog
    ref="dialogRef"
    class="nginx-beta-dialog"
    :aria-labelledby="titleId"
    v-bind="({ closedby: 'any' } as Record<string, string>)"
    @close="onClose"
  >
    <form method="dialog" class="nginx-beta-surface">
      <div class="nginx-beta-head">
        <div class="nginx-beta-emblem" aria-hidden="true">
          <svg viewBox="0 0 40 40" fill="none" xmlns="http://www.w3.org/2000/svg">
            <path
              d="M15.5 7.5H24.5M17 7.5V15.4L9.85 27.65C8.92 29.25 10.07 31.25 11.92 31.25H28.08C29.93 31.25 31.08 29.25 30.15 27.65L23 15.4V7.5"
              stroke="currentColor"
              stroke-width="2.2"
              stroke-linecap="round"
              stroke-linejoin="round"
            />
            <path
              d="M12.3 24.4C15.1 22.8 18.2 25.5 21 24.2C23.5 23.05 25.8 23.15 27.7 24.4L29.15 26.9C29.68 27.82 29.02 28.95 27.96 28.95H12.04C10.98 28.95 10.32 27.82 10.85 26.9L12.3 24.4Z"
              fill="currentColor"
              fill-opacity="0.22"
            />
            <circle cx="18.2" cy="21" r="1.4" fill="currentColor" />
            <circle cx="22.3" cy="18.4" r="1.05" fill="currentColor" />
            <path
              d="M31.5 6.5L32.35 8.65L34.5 9.5L32.35 10.35L31.5 12.5L30.65 10.35L28.5 9.5L30.65 8.65L31.5 6.5Z"
              fill="currentColor"
            />
          </svg>
        </div>
        <div class="nginx-beta-heading">
          <span class="nginx-beta-eyebrow">{{ n('beta.badge') }}</span>
          <h2 :id="titleId">{{ n('beta.title') }}</h2>
        </div>
        <button
          type="submit"
          value="close"
          class="nginx-icon-btn is-ghost nginx-beta-close"
          :title="n('common.close')"
          :aria-label="n('common.close')"
        >
          <i class="i-mdi-close" aria-hidden="true" />
        </button>
      </div>

      <p class="nginx-beta-lead">{{ n('beta.lead') }}</p>

      <ul class="nginx-beta-points">
        <li>
          <span class="nginx-beta-point-icon" aria-hidden="true"><i class="i-mdi-shield-check-outline" /></span>
          <div>
            <strong>{{ n('beta.point1Title') }}</strong>
            <p>{{ n('beta.point1Body') }}</p>
          </div>
        </li>
        <li>
          <span class="nginx-beta-point-icon" aria-hidden="true"><i class="i-mdi-file-check-outline" /></span>
          <div>
            <strong>{{ n('beta.point2Title') }}</strong>
            <p>{{ n('beta.point2Body') }}</p>
          </div>
        </li>
        <li>
          <span class="nginx-beta-point-icon" aria-hidden="true"><i class="i-mdi-history" /></span>
          <div>
            <strong>{{ n('beta.point3Title') }}</strong>
            <p>{{ n('beta.point3Body') }}</p>
          </div>
        </li>
      </ul>

      <footer class="nginx-beta-foot">
        <label class="nginx-beta-check">
          <input v-model="dontShowAgain" type="checkbox">
          <span>{{ n('beta.dontShowAgain') }}</span>
        </label>
        <PrimaryBtn type="submit" value="confirm" autofocus>
          {{ n('beta.confirm') }}
        </PrimaryBtn>
      </footer>
    </form>
  </dialog>
</template>
