<script setup>
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { api, clearSession, getStoredUser, getToken } from './api'
import { createTaskEventStreams } from './taskEvents'
import LoginPanel from './components/LoginPanel.vue'
import UploadPanel from './components/UploadPanel.vue'
import TaskList from './components/TaskList.vue'
import ResultPanel from './components/ResultPanel.vue'

const session = ref(getStoredUser())
const demoMode = ref(new URLSearchParams(window.location.search).has('demo'))
const tasks = ref([])
const detail = ref(null)
const playUrl = ref('')
const error = ref('')
const busyTaskId = ref(null)
const toast = ref('')
const pollingTimers = new Map()
const demoDetails = new Map()
const analysisEvents = createTaskEventStreams()
let toastTimer = null

function showToast(message) {
  toast.value = message
  if (toastTimer) {
    clearTimeout(toastTimer)
  }
  toastTimer = setTimeout(() => {
    toast.value = ''
    toastTimer = null
  }, 4000)
}

function handleSessionExpired() {
  stopAllPolling()
  analysisEvents.stopAll()
  clearSession()
  session.value = null
  tasks.value = []
  detail.value = null
  playUrl.value = ''
  error.value = '登录状态已过期，请重新登录'
}

async function loadTasks(manual = false) {
  if (demoMode.value) {
    if (manual) showToast('演示模式：当前展示内置课程样本数据')
    return
  }
  if (!getToken()) return
  try {
    const res = await api.listTasks()
    tasks.value = res.data || []
  } catch (e) {
    if (e.status === 401) {
      handleSessionExpired()
    } else {
      error.value = e.message
    }
  }
}

function handleLoggedIn(auth) {
  demoMode.value = false
  session.value = auth
  error.value = ''
  loadTasks()
}

function logout() {
  const wasDemo = demoMode.value
  stopAllPolling()
  analysisEvents.stopAll()
  if (!wasDemo && getToken()) {
    api.logout().catch(() => {})
  }
  clearSession()
  demoMode.value = false
  session.value = null
  tasks.value = []
  detail.value = null
  playUrl.value = ''
  if (window.location.search.includes('demo')) {
    const url = new URL(window.location.href)
    url.searchParams.delete('demo')
    window.history.replaceState({}, '', url.pathname + url.search)
  }
}

function enterDemoMode() {
  demoMode.value = true
  error.value = ''
  session.value = {
    userId: 1001,
    username: 'demo_vip',
    nickname: '演示账号（内置样本）',
    accountType: 1
  }
  const sample108 = {
    taskId: 108,
    videoMd5: '385a9f0c41e27b890cd612f3a844e921',
    userGoal: '提炼期末核心考点与内存区域职责对比',
    status: 3,
    progress: 100,
    transcription: '[00:00-05:00]\n大家好，今天我们系统梳理 Java 虚拟机（JVM）的整体架构与跨平台字节码执行原理，重点区分线程私有与线程共享的内存区域……\n\n[05:00-10:00]\n接下来进入运行时数据区详解：程序计数器记录当前线程字节码行号指示器，唯一不会发生 OutOfMemoryError 的区域；虚拟机栈描述 Java 方法执行的栈帧内存模型……\n\n[10:00-11:33]\n最后看堆与方法区：Java 堆是垃圾收集器管理的核心区域，配合分代收集与可达性分析算法回收失活对象。',
    summary: {
      summary: '本视频系统讲解了 Java 虚拟机（JVM）的跨平台执行原理、类加载子系统与运行时数据区划分，重点剖析了程序计数器、虚拟机栈、堆与方法区的内存边界及 GC 回收关注点。',
      keyPoints: [
        'JVM 架构由类加载子系统、运行时数据区、执行引擎（解释器 + JIT 即时编译器）构成',
        '线程私有区域包含程序计数器、Java 虚拟机栈与本地方法栈，生命周期与线程绑定',
        '程序计数器是 JVM 规范中唯一不会抛出 OutOfMemoryError 的内存区域',
        'Java 堆是线程共享的最大内存区域，存放对象实例，是 GC 垃圾回收的核心目标',
        '超长课程逐字稿支持按时间窗口 Map-Reduce 分层归纳，完整保留各章节时间轴定位'
      ],
      chapters: [
        { title: 'JVM 跨平台原理与整体架构', startTime: '00:00', endTime: '05:00', content: '解析字节码跨平台机制及类加载器、运行时数据区、执行引擎协同流程' },
        { title: '线程私有运行时数据区详解', startTime: '05:00', endTime: '10:00', content: '对比程序计数器、虚拟机栈栈帧结构与本地方法栈的异常边界（StackOverflowError / OOM）' },
        { title: 'Java 堆内存分配与方法区演进', startTime: '10:00', endTime: '11:33', content: '梳理新生代/老年代对象分配路径、JIT 热点编译缓存及垃圾回收重点目标' }
      ],
      tokenCost: 2121
    }
  }
  demoDetails.clear()
  demoDetails.set(108, sample108)
  tasks.value = [
    {
      id: 108,
      fileName: 'JVM运行时数据区与垃圾回收深度解析_1080p.mp4',
      totalSize: 547356672,
      totalChunks: 105,
      videoMd5: '385a9f0c41e27b890cd612f3a844e921',
      status: 3
    },
    {
      id: 109,
      fileName: '分布式系统一致性与RocketMQ事务消息实战.mp4',
      totalSize: 892338176,
      totalChunks: 171,
      videoMd5: '91bc47e0f2304a119b6d8877c05e12fa',
      status: 2,
      stageMessage: 'SSE 实时推送：命中分段 Checkpoint，正在转写第 9/14 段音频',
      progress: 64
    }
  ]
  detail.value = sample108
}

function stopAllPolling() {
  for (const timer of pollingTimers.values()) clearInterval(timer)
  pollingTimers.clear()
}

function applyStatus(taskId, statusData) {
  const task = tasks.value.find((item) => item.id === taskId)
  if (!task) return
  task.status = statusData.status
  task.errorMsg = statusData.errorMsg
  task.stageMessage = statusData.message
  task.stageLabel = statusData.stageLabel || statusData.stage
  task.progress = statusData.progress ?? task.progress
}

function applyEvent(taskId, event) {
  const task = tasks.value.find((item) => item.id === taskId)
  if (task) {
    if (event.status != null) task.status = event.status
    if (event.message) task.stageMessage = event.message
    if (event.stageLabel) task.stageLabel = event.stageLabel
    if (event.progress != null) task.progress = event.progress
    if (event.errorMsg) task.errorMsg = event.errorMsg
  }
  if (detail.value?.taskId === taskId) {
    if (event.status != null) detail.value.status = event.status
    if (event.message) detail.value.message = event.message
    if (event.progress != null) detail.value.progress = event.progress
    if (event.errorMsg) detail.value.errorMsg = event.errorMsg
  }
}

async function finishTask(taskId) {
  analysisEvents.stop(taskId)
  const timer = pollingTimers.get(taskId)
  if (timer) {
    clearInterval(timer)
    pollingTimers.delete(taskId)
  }
  await loadTasks()
  if (detail.value?.taskId === taskId) {
    const task = tasks.value.find((item) => item.id === taskId)
    if (task) await viewTask(task)
  }
}

function watchTask(taskId) {
  if (demoMode.value) return
  analysisEvents.start(taskId, {
    onEvent(event) {
      applyEvent(taskId, event)
      if (event.status === 3 || event.status === 4) finishTask(taskId)
    },
    onFallback() {
      startPolling(taskId)
    },
    onError(err, authFailed) {
      if (authFailed && err?.status === 401) {
        handleSessionExpired()
      }
    }
  })
}

function startPolling(taskId) {
  if (demoMode.value || pollingTimers.has(taskId)) return
  const timer = setInterval(async () => {
    try {
      const res = await api.analysisStatus(taskId)
      applyStatus(taskId, res.data)
      if (res.data.status === 3 || res.data.status === 4) finishTask(taskId)
    } catch (e) {
      if (e?.status === 401) {
        handleSessionExpired()
      }
    }
  }, 3000)
  pollingTimers.set(taskId, timer)
}

async function analyze(task) {
  const goal = window.prompt('请输入本次分析目标：', '提炼视频核心内容')
  if (!goal || !goal.trim()) return
  const cleanGoal = goal.trim()

  if (demoMode.value) {
    task.status = 3
    task.progress = 100
    const base = demoDetails.get(task.id) || demoDetails.get(108)
    const updatedDetail = {
      ...base,
      taskId: task.id,
      videoMd5: task.videoMd5,
      userGoal: cleanGoal,
      status: 3,
      progress: 100,
      summary: {
        ...base.summary,
        summary: `【目标：${cleanGoal}】已直接复用该视频已有逐字稿（跳过重复 ASR），针对新目标生成独立结构化分析结论。`
      }
    }
    demoDetails.set(task.id, updatedDetail)
    detail.value = updatedDetail
    showToast(`演示模式：复用逐字稿并完成目标「${cleanGoal}」分析`)
    return
  }

  busyTaskId.value = task.id
  error.value = ''
  try {
    const res = await api.submitAnalysis({ taskId: task.id, userGoal: cleanGoal })
    task.status = res.data.status
    task.stageMessage = res.data.message
    showToast(res.data.message)
    if (res.data.status === 3 || res.data.reused) {
      task.progress = 100
      await loadTasks()
      await viewTask(task)
    } else {
      task.progress = 0
      watchTask(task.id)
      await loadTasks()
    }
  } catch (e) {
    if (e.status === 401) {
      handleSessionExpired()
    } else if (e.status === 409) {
      task.status = 1
      task.stageMessage = e.payload?.data?.message || '该任务正在分析中，正在接管进度'
      task.progress = 0
      showToast(task.stageMessage)
      watchTask(task.id)
      await loadTasks()
    } else {
      error.value = e.message
    }
  } finally {
    busyTaskId.value = null
  }
}

async function viewTask(task) {
  error.value = ''
  if (demoMode.value) {
    playUrl.value = ''
    detail.value = demoDetails.get(task.id) || {
      taskId: task.id,
      videoMd5: task.videoMd5,
      userGoal: '提炼视频核心内容',
      status: task.status,
      progress: task.progress ?? 100,
      message: task.stageMessage || '分析完成',
      transcription: demoDetails.get(108)?.transcription || '',
      summary: demoDetails.get(108)?.summary || null
    }
    return
  }
  try {
    const res = await api.analysisStatus(task.id)
    detail.value = res.data
    playUrl.value = ''
    if (res.data.status === 3) {
      try {
        const play = await api.playUrl(task.id)
        playUrl.value = play.data.playUrl
      } catch {
        playUrl.value = ''
      }
    }
  } catch (e) {
    if (e.status === 401) {
      handleSessionExpired()
    } else {
      error.value = e.message
    }
  }
}

function handleUploaded(payload) {
  if (demoMode.value && payload && typeof payload === 'object') {
    const nextId = Math.max(110, ...tasks.value.map(t => t.id || 0)) + 1
    tasks.value.unshift({
      id: nextId,
      fileName: payload.fileName,
      totalSize: payload.totalSize,
      totalChunks: payload.totalChunks,
      videoMd5: payload.videoMd5,
      status: 0
    })
    showToast(`演示模式：已添加本地校验任务 taskId=${nextId}，可点击「开始 AI 分析」体验`)
    return
  }
  showToast(`上传完成，taskId=${payload}`)
  loadTasks()
}

onMounted(async () => {
  if (demoMode.value) {
    enterDemoMode()
    return
  }
  if (!getToken()) return
  await loadTasks()
  for (const task of tasks.value) {
    if (task.status === 1 || task.status === 2) watchTask(task.id)
  }
})

onBeforeUnmount(() => {
  if (toastTimer) {
    clearTimeout(toastTimer)
    toastTimer = null
  }
  stopAllPolling()
  analysisEvents.stopAll()
})
</script>

<template>
  <div class="header">
    <div>
      <h1 style="font-size: 26px">DoVideo AI · 长视频解析工作台</h1>
      <p class="muted" style="margin: 6px 0 0">
        分片断点续传 · Staging 校验归档 · RocketMQ 异步削峰 · SSE 实时流 / 轮询降级 · 阶段级 Checkpoint
      </p>
    </div>
    <div v-if="session" class="row">
      <span v-if="demoMode" class="badge badge-2">Demo 预览</span>
      <span class="muted">{{ session.nickname || session.username }}</span>
      <span class="badge" :class="session.accountType === 1 ? 'badge-3' : 'badge-0'">
        {{ session.accountType === 1 ? 'VIP' : '普通用户' }}
      </span>
      <button class="btn btn-ghost" @click="logout">退出</button>
    </div>
  </div>

  <div v-if="toast" class="card" style="padding: 12px 16px; border-color: #2ecc71">
    {{ toast }}
  </div>

  <div v-if="error" class="card" style="padding: 12px 16px; border-color: #ff5c5c">
    <span class="error">{{ error }}</span>
    <button class="btn btn-ghost" style="margin-left: 12px" @click="error = ''">知道了</button>
  </div>

  <LoginPanel v-if="!session" @logged-in="handleLoggedIn" @enter-demo="enterDemoMode" />

  <template v-else>
    <UploadPanel :demo-mode="demoMode" @uploaded="handleUploaded" />
    <TaskList
      :tasks="tasks"
      :busy-task-id="busyTaskId"
      @analyze="analyze"
      @view="viewTask"
      @refresh="loadTasks(true)"
    />
    <ResultPanel :detail="detail" :play-url="playUrl" @close="detail = null" />
  </template>
</template>
