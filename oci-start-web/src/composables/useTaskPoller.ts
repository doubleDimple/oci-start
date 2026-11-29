import { getCurrentInstance, onBeforeUnmount, onDeactivated, ref, shallowRef } from 'vue'
import { fetchTask, isAbort, nginxErrorMessage, type Task } from '@/api/nginx'

const INTERVAL = 1000
const MAX_FAILURES = 6

/**
 * Polls GET /ssl/tasks/{id} every second until the task leaves RUNNING.
 * Stops on unmount / deactivation, pauses while the document is hidden and
 * tolerates transient request failures (a few in a row) before giving up.
 */
export function useTaskPoller(onFinished?: (task: Task) => void) {
  const task = shallowRef<Task | null>(null)
  const error = ref('')
  const polling = ref(false)
  let taskId = ''
  let timer: ReturnType<typeof setTimeout> | undefined
  let controller: AbortController | undefined
  let failures = 0
  let generation = 0

  function clear() {
    if (timer) clearTimeout(timer)
    timer = undefined
    controller?.abort()
    controller = undefined
  }
  function schedule(delay = INTERVAL) {
    if (timer) clearTimeout(timer)
    timer = setTimeout(tick, delay)
  }
  async function tick() {
    timer = undefined
    if (!polling.value || !taskId) return
    if (document.visibilityState === 'hidden') return // resumed by visibilitychange
    const current = generation
    controller = new AbortController()
    try {
      const next = await fetchTask(taskId, { signal: controller.signal })
      if (current !== generation) return
      failures = 0
      error.value = ''
      task.value = next
      if (next.status !== 'RUNNING') {
        polling.value = false
        onFinished?.(next)
        return
      }
    } catch (cause) {
      if (current !== generation || isAbort(cause)) return
      failures += 1
      const message = nginxErrorMessage(cause, '')
      // An expired task never comes back; anything else may be a transient blip.
      if (failures >= MAX_FAILURES || /不存在|过期|not found|expired/i.test(message)) {
        error.value = message || 'error'
        polling.value = false
        return
      }
    } finally {
      if (current === generation) controller = undefined
    }
    if (polling.value && current === generation) schedule(Math.min(INTERVAL * (failures + 1), 5000))
  }
  function start(id: string, initial?: Task | null) {
    stop()
    generation += 1
    taskId = id
    task.value = initial ?? null
    error.value = ''
    failures = 0
    polling.value = true
    void tick()
  }
  function stop() {
    generation += 1
    polling.value = false
    clear()
  }
  function onVisibility() {
    if (document.visibilityState === 'visible' && polling.value && !timer && !controller) void tick()
  }
  document.addEventListener('visibilitychange', onVisibility)
  if (getCurrentInstance()) {
    onBeforeUnmount(() => { stop(); document.removeEventListener('visibilitychange', onVisibility) })
    onDeactivated(stop)
  }

  return { task, error, polling, start, stop }
}
