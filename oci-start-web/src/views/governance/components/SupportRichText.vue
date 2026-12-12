<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'

const props = defineProps<{
  content?: string | null
  emptyFallback?: string
}>()

const containerRef = ref<HTMLElement | null>(null)

const ALLOWED_ELEMENTS = [
  'p',
  'br',
  'b',
  'i',
  'strong',
  'em',
  'u',
  'ul',
  'ol',
  'li',
  'a',
  'code',
  'pre',
  'blockquote',
  'span',
  'div',
  'hr',
]

const ALLOWED_ATTRS = ['href']

let domPurifyPromise: Promise<typeof import('dompurify')['default']> | null = null

function loadDOMPurify() {
  domPurifyPromise ??= import('dompurify').then(mod => mod.default ?? mod)
  return domPurifyPromise
}

function escapeHtml(text: string): string {
  return text
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
}

function normalizeSupportInput(raw: string): string {
  const trimmed = raw.trim()
  if (!trimmed) return ''

  const looksLikeHtml = /<\/?(?:p|br|div|span|a|ul|ol|li|strong|b|em|i|blockquote|pre|code|table|tr|td|hr)\b/i.test(trimmed)
    || /&(?:nbsp|amp|lt|gt|quot|#\d+|#x[0-9a-f]+);/i.test(trimmed)

  if (!looksLikeHtml) {
    // Plain text: preserve newlines and safely linkify bare https?:// URLs
    const escaped = escapeHtml(trimmed)
    const withLinks = escaped.replace(
      /(https?:\/\/[^\s<>"']+)/gi,
      '<a href="$1">$1</a>',
    )
    return withLinks
      .split(/\r?\n\s*\r?\n/)
      .map(block => `<p>${block.replace(/\r?\n/g, '<br>')}</p>`)
      .join('')
  }

  // Oracle Support HTML replies often end with redundant <br>&nbsp; or empty <p>&nbsp;</p>
  return trimmed
    .replace(/(?:<br\s*\/?>\s*(?:&nbsp;|\u00a0|\s)*)+(?=<\/p>|$)/gi, '')
    .replace(/<p>\s*(?:&nbsp;|\u00a0|<br\s*\/?>)*\s*<\/p>/gi, '')
}

function hardenLinks(root: HTMLElement) {
  const anchors = root.querySelectorAll('a')
  anchors.forEach((a) => {
    const rawHref = (a.getAttribute('href') || '').trim()
    if (!rawHref) {
      a.removeAttribute('href')
      return
    }
    try {
      const parsed = new URL(rawHref, window.location.origin)
      if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:' && parsed.protocol !== 'mailto:') {
        a.removeAttribute('href')
        return
      }
      a.setAttribute('href', parsed.href)
      a.setAttribute('target', '_blank')
      a.setAttribute('rel', 'noopener noreferrer')
    } catch {
      a.removeAttribute('href')
    }
  })
}

let renderSeq = 0

async function renderContent() {
  const el = containerRef.value
  if (!el) return
  const current = ++renderSeq

  const raw = props.content || ''
  if (!raw.trim()) {
    el.textContent = props.emptyFallback ?? '—'
    return
  }

  const normalizedHtml = normalizeSupportInput(raw)
  const elWithSanitizer = el as HTMLElement & {
    setHTML?: (input: string, opts?: { sanitizer?: { elements: string[]; attributes: string[] } }) => void
  }

  if ('setHTML' in Element.prototype && typeof elWithSanitizer.setHTML === 'function') {
    elWithSanitizer.setHTML(normalizedHtml, {
      sanitizer: {
        elements: ALLOWED_ELEMENTS,
        attributes: ALLOWED_ATTRS,
      },
    })
  } else {
    const DOMPurify = await loadDOMPurify()
    if (current !== renderSeq || !containerRef.value) return
    el.innerHTML = DOMPurify.sanitize(normalizedHtml, {
      ALLOWED_TAGS: [...ALLOWED_ELEMENTS, '#text'],
      ALLOWED_ATTR: ALLOWED_ATTRS,
      ALLOW_ARIA_ATTR: false,
      ALLOW_DATA_ATTR: false,
      KEEP_CONTENT: false,
    })
  }

  hardenLinks(el)
}

onMounted(() => {
  void renderContent()
})

watch(() => props.content, () => {
  void renderContent()
})
</script>

<template>
  <div ref="containerRef" class="support-rich-text" />
</template>

<style scoped lang="scss">
.support-rich-text {
  font-size: var(--font-size-body);
  line-height: 1.65;
  color: var(--text-primary);
  word-break: break-word;
  overflow-wrap: anywhere;
}

.support-rich-text :deep(p) {
  margin: 0 0 8px;
}

.support-rich-text :deep(p:last-child) {
  margin-bottom: 0;
}

.support-rich-text :deep(ul),
.support-rich-text :deep(ol) {
  margin: 4px 0 8px;
  padding-left: 20px;
}

.support-rich-text :deep(li) {
  margin: 2px 0;
}

.support-rich-text :deep(a) {
  color: var(--status-info);
  text-decoration: underline;
  text-underline-offset: 2px;
  word-break: break-all;
}

.support-rich-text :deep(a:hover) {
  opacity: 0.85;
}

.support-rich-text :deep(code) {
  font-family: var(--mono);
  font-size: var(--font-size-secondary);
  padding: 1px 5px;
  border-radius: 4px;
  background: var(--bg-hover);
}

.support-rich-text :deep(pre) {
  margin: 8px 0;
  padding: 10px 12px;
  border-radius: var(--r-sm);
  border: 1px solid var(--border);
  background: var(--bg-card);
  overflow-x: auto;
  font-family: var(--mono);
  font-size: var(--font-size-secondary);
}

.support-rich-text :deep(blockquote) {
  margin: 6px 0;
  padding: 6px 12px;
  border-left: 3px solid var(--border-strong);
  color: var(--text-secondary);
  background: var(--bg-card);
}
</style>
