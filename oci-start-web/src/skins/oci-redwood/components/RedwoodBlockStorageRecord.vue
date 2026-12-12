<script setup lang="ts">
import { computed } from 'vue'
import type { OciBlockVolumeItem } from '@/api/ociBlockStorage'
import { useI18n } from 'vue-i18n'
import MobileRecordCard from '@/components/MobileRecordCard.vue'
import RedwoodCopyValue from './RedwoodCopyValue.vue'

defineProps<{
  compact: boolean
  record: Pick<OciBlockVolumeItem, 'id' | 'displayName' | 'lifecycleState' | 'sizeInGBs' | 'timeCreated'>
  sizeNote: string
  contextLabel: string
  availabilityDomain?: string
  backupType?: string
}>()

const { t, locale } = useI18n()
const isEn = computed(() => locale.value.startsWith('en'))

function stateTone(state: string): 'ok' | 'warn' | 'neutral' {
  const s = (state || '').toUpperCase()
  if (s === 'AVAILABLE' || s === 'ATTACHED' || s === 'RUNNING') return 'ok'
  if (s === 'PROVISIONING' || s === 'CREATING' || s === 'ATTACHING' || s === 'DETACHING' || s === 'REQUEST_RECEIVED') return 'warn'
  return 'neutral'
}
</script>

<template>
  <MobileRecordCard v-if="compact" class="rw-storage-card">
    <template #identity>
      <h3 class="mobile-record-title">{{ record.displayName || '—' }}</h3>
    </template>
    <template #actions>
      <span class="rw-status-tag" :class="stateTone(record.lifecycleState)"><span class="rw-dot" aria-hidden="true" />{{ record.lifecycleState || '—' }}</span>
    </template>
    <dl class="mobile-record-fields">
      <div>
        <dt>{{ isEn ? 'Capacity' : '容量' }}</dt>
        <dd><strong>{{ record.sizeInGBs }} GB</strong></dd>
      </div>
      <div>
        <dt>{{ contextLabel }}</dt>
        <dd><slot name="context" /></dd>
      </div>
    </dl>
    <details class="rw-storage-details">
      <summary>{{ t('mobileRecords.details') }}</summary>
      <dl class="mobile-record-fields">
        <div>
          <dt>OCID</dt>
          <dd><RedwoodCopyValue :value="record.id" compact /></dd>
        </div>
        <div>
          <dt>{{ backupType ? (isEn ? 'Unique size' : '实占容量') : (isEn ? 'Performance' : '性能') }}</dt>
          <dd>{{ sizeNote || '—' }}</dd>
        </div>
        <div v-if="backupType">
          <dt>{{ isEn ? 'Type' : '类型' }}</dt>
          <dd>{{ backupType }}</dd>
        </div>
        <div v-else>
          <dt>{{ isEn ? 'Availability domain' : '可用性域' }}</dt>
          <dd>{{ availabilityDomain }}</dd>
        </div>
        <div>
          <dt>{{ isEn ? 'Created' : '创建时间' }}</dt>
          <dd>{{ record.timeCreated || '—' }}</dd>
        </div>
      </dl>
    </details>
    <template v-if="$slots.actions" #footer><slot name="actions" /></template>
  </MobileRecordCard>
  <tr v-else>
    <td class="rw-cell-name">{{ record.displayName || '—' }}</td>
    <td><RedwoodCopyValue :value="record.id" compact /></td>
    <td v-if="backupType"><slot name="context" /></td>
    <td class="rw-mono rw-nowrap">
      <strong>{{ record.sizeInGBs }} GB</strong>
      <div class="rw-sub">{{ backupType ? (isEn ? 'Unique ' : '实占 ') : '' }}{{ sizeNote }}</div>
    </td>
    <td v-if="backupType"><span class="rw-pill">{{ backupType }}</span></td>
    <template v-else>
      <td class="rw-mono rw-muted rw-nowrap">{{ availabilityDomain }}</td>
      <td><slot name="context" /></td>
    </template>
    <td><span class="rw-status-tag" :class="stateTone(record.lifecycleState)"><span class="rw-dot" aria-hidden="true" />{{ record.lifecycleState || '—' }}</span></td>
    <td class="rw-mono rw-muted rw-nowrap">{{ record.timeCreated || '—' }}</td>
    <td v-if="$slots.actions" class="rw-col-act"><slot name="actions" /></td>
  </tr>
</template>

<style scoped>
.rw-storage-card {
  background: var(--rw-surface);
}
.rw-storage-card :deep(.mobile-record-actions) {
  min-width: 0;
  max-width: 45%;
}
.rw-storage-card .rw-status-tag {
  max-width: 100%;
  white-space: normal;
  overflow-wrap: anywhere;
}
.rw-storage-details summary {
  display: list-item;
  width: fit-content;
  padding: 10px 4px;
  color: var(--rw-pine);
  cursor: pointer;
  font-size: var(--font-size-secondary);
  font-weight: 600;
}
.rw-storage-details summary:focus-visible {
  outline: 2px solid var(--rw-pine);
  outline-offset: 2px;
}
.rw-storage-card :deep(.rw-copyable.is-compact) {
  flex-wrap: wrap;
  justify-content: flex-end;
}
.rw-storage-card :deep(.rw-copyable-text.is-single-line) {
  white-space: normal;
  overflow-wrap: anywhere;
}
</style>
