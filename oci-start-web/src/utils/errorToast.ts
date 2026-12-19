import { Fragment, isVNode, Text, type FunctionDirective } from 'vue'
import { ElMessage } from 'element-plus'

// The popover mounts lazily. Read the slot's text without mounting its retry controls.
export function errorText(node: unknown): string {
  if (Array.isArray(node)) return node.map(errorText).filter(Boolean).join(' ')
  if (typeof node === 'string') return node.trim()
  if (!isVNode(node)) return ''
  if (node.type === Text || node.type === Fragment ||
    (typeof node.type === 'string' && node.type !== 'button' && node.type !== 'i')) {
    return errorText(node.children)
  }
  return ''
}

export const vErrorToast: FunctionDirective<HTMLElement, string> = (el, { value, oldValue }) => {
  if (!value || value === oldValue) return
  // A native modal or fullscreen element sits above notifications appended to the body.
  const modal = el.closest<HTMLDialogElement>('dialog[open]')
  const fullscreen = document.fullscreenElement
  ElMessage.error({
    message: value,
    grouping: true,
    duration: 5000,
    appendTo: modal ?? (fullscreen instanceof HTMLElement && fullscreen.contains(el) ? fullscreen : document.body),
  })
}
