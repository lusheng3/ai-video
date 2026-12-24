import { ref } from 'vue'
import { api } from './api'
import { createTaskEventStreams } from './taskEvents'

export const analyzing = (status) => status === 1 || status === 2
export const running = (task) => analyzing(task.status) || task.status === 5

// A list row has an id and status. Progress and stage belong to the per-task stream.
export function useTaskFeed({ onError, notify }) {
  const tasks = ref([])
  const loading = ref(false)
  const streams = createTaskEventStreams()
  const tracked = new Set()
  const pollers = new Map()
  let generation = 0
  let mergeTimer

  function stop(id) {
    tracked.delete(id)
    streams.stop(id)
    clearTimeout(pollers.get(id))
    pollers.delete(id)
  }
  function clear() {
    generation++
    clearTimeout(mergeTimer)
    for (const id of tracked) stop(id)
    loading.value = false
    tasks.value = []
  }
  function update(id, data) {
    const row = tasks.value.find((t) => t.id === id)
    if (!row) return
    for (const key of ['status', 'progress', 'stageLabel', 'message', 'errorMsg', 'userGoal']) {
      if (data[key] != null) row[key] = data[key]
    }
    if (!analyzing(row.status)) {
      stop(id)
      if (row.status === 3 || row.status === 4) {
        notify(row.status === 3 ? '分析完成，可以查看笔记了' : '分析失败，请查看任务详情')
      }
      // Refresh the persisted goal and error, including jobs submitted from another tab.
      refresh()
    }
  }
  function track(row) {
    const id = row.id
    if (!analyzing(row.status) || tracked.has(id)) return
    tracked.add(id)
    function poll() {
      if (!tracked.has(id)) return
      const timer = setTimeout(async () => {
        try {
          const { data } = await api.analysisStatus(id)
          if (pollers.get(id) === timer) update(id, data)
        } catch (err) {
          if (pollers.get(id) !== timer) return
          if ([401, 403, 404].includes(err.status)) {
            stop(id)
            onError(err)
            return
          }
        }
        if (pollers.get(id) === timer) poll()
      }, 3000)
      pollers.set(id, timer)
    }
    streams.start(id, {
      onEvent: (data) => update(id, data),
      onFallback: poll,
      onError: (err, auth) => {
        if (auth && tracked.has(id)) {
          stop(id)
          onError(err)
        }
      }
    })
  }
  async function refresh() {
    const revision = ++generation
    clearTimeout(mergeTimer)
    loading.value = true
    try {
      const { data } = await api.listTasks()
      if (revision !== generation) return
      const prev = new Map(tasks.value.map((t) => [t.id, t]))
      tasks.value = (data || [])
        .map((row) => {
          const old = prev.get(row.id)
          if (old && analyzing(row.status) && analyzing(old.status)) {
            return { ...row, progress: old.progress, stageLabel: old.stageLabel, message: old.message }
          }
          return row
        })
        .sort((a, b) => b.id - a.id)
      const active = new Set(tasks.value.filter((t) => analyzing(t.status)).map((t) => t.id))
      for (const id of tracked) if (!active.has(id)) stop(id)
      for (const row of tasks.value) track(row)
      return tasks.value
    } catch (e) {
      if (revision === generation) onError(e)
    } finally {
      if (revision === generation) {
        loading.value = false
        // Chunk merging completes before analysis. It has no SSE channel.
        if (tasks.value.some((t) => t.status === 5)) mergeTimer = setTimeout(refresh, 3000)
      }
    }
  }
  function submitted(row, result) {
    Object.assign(row, {
      status: result.status,
      progress: result.status === 3 ? 100 : 0,
      message: result.message,
      stageLabel: '',
      errorMsg: null
    })
    track(row)
  }
  return { tasks, loading, clear, refresh, submitted }
}
