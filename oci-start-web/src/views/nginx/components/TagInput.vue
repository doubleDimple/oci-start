<script setup lang="ts">
import { ref } from 'vue'

/** el-input-tag with per-entry validation; pasted lists split on spaces/commas. */
const props = withDefaults(defineProps<{
  modelValue: string[]
  validate?: (value: string) => boolean
  invalidText?: string
  placeholder?: string
  disabled?: boolean
  lowercase?: boolean
  inputId?: string
  ariaLabel?: string
}>(), { validate: undefined, invalidText: '', placeholder: '', disabled: false, lowercase: false, inputId: undefined, ariaLabel: undefined })
const emit = defineEmits<{ 'update:modelValue': [value: string[]] }>()
const rejected = ref<string[]>([])

function update(value: string[] | undefined) {
  const next: string[] = []
  const bad: string[] = []
  for (const raw of value ?? []) {
    for (const part of raw.split(/[\s,，;；]+/)) {
      const entry = props.lowercase ? part.trim().toLowerCase() : part.trim()
      if (!entry || next.includes(entry)) continue
      if (props.validate && !props.validate(entry)) bad.push(entry)
      else next.push(entry)
    }
  }
  rejected.value = bad
  emit('update:modelValue', next)
}
</script>

<template>
  <div class="nginx-tag-input">
    <el-input-tag :id="inputId" :model-value="modelValue" :placeholder="placeholder" :disabled="disabled" :aria-label="ariaLabel" clearable trigger="Enter" draggable @update:model-value="update" />
    <small v-if="rejected.length" class="nginx-field-error" role="alert">{{ invalidText }} {{ rejected.join(', ') }}</small>
  </div>
</template>
