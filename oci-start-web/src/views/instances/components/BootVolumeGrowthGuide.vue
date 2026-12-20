<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { bootVolumeGrowth } from '@/utils/bootVolumeGrowth'
import { copyCredentialText } from '@/utils/initialCredentials'

const props = defineProps<{ expanded: boolean; targetGb?: number }>()
const { t } = useI18n({
  useScope: 'local',
  messages: {
    zh: {
      title: '在服务器上扩展可用空间', system: '实例操作系统', target: '目标容量 {size} GB',
      intro: '请先备份数据。等云端扩容完成后，在对应实例的 SSH 终端粘贴并执行一次。',
      action: '复制一键扩容命令', copied: '已复制', failed: '复制失败，请手动选择下方命令复制。',
      stages: '自动识别根磁盘 → 按需重扫 → 扩展分区和文件系统 → 显示容量',
      note: '适用于 Ubuntu / Debian 的普通 ext4、XFS 根分区和带有 oci-growfs 的 Oracle Linux。需要 root 或 sudo 权限，可能自动安装缺少的扩容工具。',
      verify: '执行后查看 df 中 / 的 Size。若磁盘容量与目标不符，命令会停止，请核对实例及云端状态。',
      view: '查看完整命令', unavailable: '请先同步实例，确认引导卷容量后再复制命令。',
      windows: '以管理员身份打开磁盘管理，选择「操作 → 重新扫描磁盘」。核对系统盘和相邻的未分配空间后，右键系统卷并选择「扩展卷」。',
      diskManager: '复制磁盘管理命令', docs: '查看 OCI 扩容说明',
    },
    en: {
      title: 'Extend storage inside the instance', system: 'Instance operating system', target: 'Target size {size} GB',
      intro: 'Back up your data first. Once OCI completes the resize, paste and run this command once in the SSH terminal of the matching instance.',
      action: 'Copy resize command', copied: 'Copied', failed: 'Copy failed. Select and copy the command below.',
      stages: 'Detect root disk → Rescan if needed → Grow partition and file system → Show capacity',
      note: 'For plain ext4 or XFS root partitions on Ubuntu / Debian and Oracle Linux with oci-growfs. Requires root or sudo and may install missing utilities.',
      verify: 'Check Size for / in df. If the disk size differs from the target, the command stops. Check the instance and OCI volume.',
      view: 'View full command', unavailable: 'Sync the instance to confirm the boot volume size before copying.',
      windows: 'Open Disk Management as administrator and select Action → Rescan Disks. Verify the system disk and adjacent unallocated space, then right-click the system volume and select Extend Volume.',
      diskManager: 'Copy Disk Management command', docs: 'OCI disk resize guide',
    },
  },
})

const system = ref('Linux')
const linux = computed(() => system.value === 'Linux')
const command = computed(() => linux.value ? bootVolumeGrowth(props.targetGb) : 'diskmgmt.msc')
const copied = ref('')
const failed = ref('')
let timer: ReturnType<typeof setTimeout> | undefined

async function copy() {
  const value = command.value
  if (!value) return
  if (!await copyCredentialText(value)) {
    failed.value = value
    return
  }
  failed.value = ''
  copied.value = value
  clearTimeout(timer)
  timer = setTimeout(() => { copied.value = '' }, 2000)
}
onBeforeUnmount(() => clearTimeout(timer))
</script>

<template>
  <details class="growth-guide" :open="expanded">
    <summary><i class="i-mdi-console" aria-hidden="true" />{{ t('title') }}<i class="i-mdi-chevron-down" aria-hidden="true" /></summary>
    <div class="growth-content">
      <div class="growth-systems" role="group" :aria-label="t('system')">
        <button v-for="os in ['Linux', 'Windows']" :key="os" type="button" :aria-pressed="system === os" @click="system = os">{{ os }}</button>
      </div>
      <template v-if="command">
        <strong v-if="linux" class="growth-target">{{ t('target', { size: targetGb }) }}</strong>
        <p>{{ t(linux ? 'intro' : 'windows') }}</p>
        <p v-if="linux" class="growth-stages">{{ t('stages') }}</p>
        <button type="button" class="growth-copy" @click="copy">
          <i :class="copied === command ? 'i-mdi-check' : 'i-mdi-content-copy'" aria-hidden="true" />
          <span aria-live="polite">{{ t(copied === command ? 'copied' : linux ? 'action' : 'diskManager') }}</span>
        </button>
        <p v-if="linux">{{ t('note') }}</p>
        <p v-if="linux">{{ t('verify') }}</p>
        <p v-if="failed === command" role="alert">{{ t('failed') }}</p>
        <details :key="system" class="growth-command" :open="failed === command">
          <summary>{{ t('view') }}</summary>
          <pre tabindex="0"><code>{{ command }}</code></pre>
        </details>
      </template>
      <p v-else role="status">{{ t('unavailable') }}</p>
      <a href="https://docs.oracle.com/en-us/iaas/Content/Block/Tasks/rescanningdisk.htm" target="_blank" rel="noopener noreferrer">
        {{ t('docs') }} <i class="i-mdi-open-in-new" aria-hidden="true" />
      </a>
    </div>
  </details>
</template>

<style scoped>
.growth-guide { min-width: 0; border: 1px solid var(--border); border-radius: var(--r-card); color: var(--text-primary); background: var(--bg-card); font-size: var(--font-size-secondary); line-height: 1.55; }
.growth-guide summary, .growth-guide button { cursor: pointer; }
.growth-guide > summary { display: flex; align-items: center; gap: 8px; padding: 13px 16px; font-size: var(--font-size-body); font-weight: 600; list-style: none; }
.growth-guide > summary::-webkit-details-marker { display: none; }
.growth-guide > summary i { color: var(--brand); font-size: 18px; }
.growth-guide > summary i:last-child { margin-left: auto; }
.growth-guide[open] > summary i:last-child { transform: rotate(180deg); }
.growth-content { display: grid; gap: 10px; padding: 0 16px 16px; grid-template-columns: minmax(0, 1fr); }
.growth-content p { color: var(--text-secondary); margin: 0; }
.growth-content .growth-stages { color: var(--text-primary); }
.growth-target { font-size: var(--font-size-body); }
.growth-systems { display: flex; gap: 4px; border-bottom: 1px solid var(--border); }
.growth-systems button { padding: 6px 12px; color: var(--text-secondary); border: 0; background: transparent; font: inherit; border-bottom: 2px solid transparent; }
.growth-systems button[aria-pressed=true] { color: var(--brand); border-color: currentColor; font-weight: 600; }
.growth-copy { display: inline-flex; align-items: center; justify-content: center; gap: 8px; background: var(--brand); color: white; border-radius: var(--r-sm); border: 0; padding: 10px; font-size: var(--font-size-body); font-weight: 600; }
.growth-copy:hover { filter: brightness(1.08); }
.growth-command summary, .growth-content a { color: var(--brand); font-weight: 500; }
.growth-command pre { border: 1px solid var(--border); background: var(--bg-card-subtle); border-radius: var(--r-sm); padding: 10px; max-height: 14rem; overflow: auto; white-space: pre-wrap; overflow-wrap: anywhere; margin: 8px 0 0; font-size: inherit; user-select: all; }
.growth-content a { justify-self: start; display: inline-flex; align-items: center; gap: 4px; }
</style>
