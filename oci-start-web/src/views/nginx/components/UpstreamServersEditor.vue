<script setup lang="ts">
import type { UpstreamServer } from '@/api/nginx'
import { isValidUpstreamAddress } from '@/api/nginx'
import { useNginxText } from '../useNginx'

/** Shared upstream editor for site load balancing and stream rules. */
const props = withDefaults(defineProps<{ modelValue: UpstreamServer[]; showValidation?: boolean }>(), { showValidation: false })
const emit = defineEmits<{ 'update:modelValue': [value: UpstreamServer[]] }>()
const { n } = useNginxText()

const blank = (): UpstreamServer => ({ address: '', weight: 1, maxFails: 1, failTimeout: 10, backup: false, down: false })

function patch(index: number, change: Partial<UpstreamServer>) {
  emit('update:modelValue', props.modelValue.map((server, i) => i === index ? { ...server, ...change } : server))
}
function add() { emit('update:modelValue', [...props.modelValue, blank()]) }
function removeAt(index: number) { emit('update:modelValue', props.modelValue.filter((_, i) => i !== index)) }
function move(index: number, delta: number) {
  const next = [...props.modelValue]
  const target = index + delta
  if (target < 0 || target >= next.length) return
  ;[next[index], next[target]] = [next[target]!, next[index]!]
  emit('update:modelValue', next)
}
const invalid = (server: UpstreamServer) => props.showValidation && !isValidUpstreamAddress(server.address)
</script>

<template>
  <div class="nginx-upstreams">
    <div v-if="modelValue.length" class="nginx-upstream-head" aria-hidden="true">
      <span>{{ n('upstream.address') }}</span><span>{{ n('upstream.weight') }}</span><span>{{ n('upstream.maxFails') }}</span><span>{{ n('upstream.failTimeout') }}</span><span>{{ n('upstream.flags') }}</span><span />
    </div>
    <div class="nginx-upstream-list">
      <div v-for="(server, index) in modelValue" :key="index" class="nginx-upstream-row" :class="{ 'is-down': server.down }">
        <label class="nginx-upstream-cell is-address">
          <span class="nginx-upstream-label">{{ n('upstream.address') }}</span>
          <el-input :model-value="server.address" :placeholder="n('upstream.addressPlaceholder')" :class="{ 'is-invalid': invalid(server) }" class="nginx-mono-input" :aria-label="`${n('upstream.address')} ${index + 1}`" @update:model-value="value => patch(index, { address: value.trim() })" />
        </label>
        <label class="nginx-upstream-cell">
          <span class="nginx-upstream-label">{{ n('upstream.weight') }}</span>
          <el-input-number :model-value="server.weight" :min="1" :max="100" controls-position="right" :aria-label="n('upstream.weight')" @update:model-value="value => patch(index, { weight: value ?? 1 })" />
        </label>
        <label class="nginx-upstream-cell">
          <span class="nginx-upstream-label">{{ n('upstream.maxFails') }}</span>
          <el-input-number :model-value="server.maxFails" :min="0" :max="100" controls-position="right" :aria-label="n('upstream.maxFails')" @update:model-value="value => patch(index, { maxFails: value ?? 1 })" />
        </label>
        <label class="nginx-upstream-cell">
          <span class="nginx-upstream-label">{{ n('upstream.failTimeout') }}</span>
          <el-input-number :model-value="server.failTimeout" :min="1" :max="3600" controls-position="right" :aria-label="n('upstream.failTimeout')" @update:model-value="value => patch(index, { failTimeout: value ?? 10 })" />
        </label>
        <div class="nginx-upstream-cell is-flags">
          <el-checkbox :model-value="server.backup" @update:model-value="value => patch(index, { backup: !!value })">{{ n('upstream.backup') }}</el-checkbox>
          <el-checkbox :model-value="server.down" @update:model-value="value => patch(index, { down: !!value })">{{ n('upstream.down') }}</el-checkbox>
        </div>
        <div class="nginx-upstream-cell is-actions">
          <button type="button" class="nginx-icon-btn" :disabled="index === 0" :title="n('upstream.moveUp')" :aria-label="n('upstream.moveUp')" @click="move(index, -1)"><i class="i-mdi-arrow-up" aria-hidden="true" /></button>
          <button type="button" class="nginx-icon-btn" :disabled="index === modelValue.length - 1" :title="n('upstream.moveDown')" :aria-label="n('upstream.moveDown')" @click="move(index, 1)"><i class="i-mdi-arrow-down" aria-hidden="true" /></button>
          <button type="button" class="nginx-icon-btn is-danger" :title="n('common.delete')" :aria-label="n('common.delete')" @click="removeAt(index)"><i class="i-mdi-trash-can-outline" aria-hidden="true" /></button>
        </div>
      </div>
    </div>
    <button type="button" class="nginx-add-row" @click="add"><i class="i-mdi-plus" aria-hidden="true" />{{ n('upstream.add') }}</button>
  </div>
</template>
