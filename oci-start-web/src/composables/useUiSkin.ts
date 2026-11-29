import { computed, ref } from 'vue'

const STORAGE_KEY = 'oci_ui_skin'

export type UiSkinId = 'default' | 'oci-redwood'

export const uiSkin = ref<UiSkinId>('oci-redwood')
export const isRedwoodSkin = computed(() => uiSkin.value === 'oci-redwood')

export function normalizeUiSkin(value: unknown): UiSkinId {
  return value === 'default' ? 'default' : 'oci-redwood'
}

function readStoredSkin(): UiSkinId {
  try {
    return normalizeUiSkin(localStorage.getItem(STORAGE_KEY))
  } catch {
    return 'oci-redwood'
  }
}

function applySkinToDocument(skin: UiSkinId) {
  if (typeof document === 'undefined') return
  const root = document.documentElement
  if (skin === 'oci-redwood') {
    root.setAttribute('data-ui-skin', 'oci-redwood')
  } else {
    root.removeAttribute('data-ui-skin')
  }
}

export function applyStoredUiSkin() {
  const skin = readStoredSkin()
  uiSkin.value = skin
  applySkinToDocument(skin)
}

export function setUiSkin(skin: UiSkinId) {
  const next = normalizeUiSkin(skin)
  uiSkin.value = next
  applySkinToDocument(next)
  try {
    localStorage.setItem(STORAGE_KEY, next)
  } catch {
    /* ignore storage quota or private mode */
  }
}
