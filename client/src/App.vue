<script setup>
import { computed, ref, nextTick, onBeforeUnmount, onMounted } from 'vue'
import LoginPanel from './components/LoginPanel.vue'
import Brand from './components/Brand.vue'
import UploadPanel from './components/UploadPanel.vue'
import ResultPanel from './components/ResultPanel.vue'
import { api, clearSession, getStoredUser, getToken } from './api'
import { useTaskFeed, running } from './useTaskFeed'
import TaskList from './components/TaskList.vue'
import { createSamples } from './samples'
import './workspace.css'

const startInDemo = new URLSearchParams(location.search).has('demo')
const user = ref(startInDemo ? null : getToken() && getStoredUser())
const detail = ref(null),
  demo = ref(false),
  mockEnabled = ref(false)
const { tasks, loading, clear, refresh, submitted } = useTaskFeed({ onError: error, notify: toast })
const filter = ref(0),
  search = ref(''),
  menu = ref(false),
  notify = ref(''),
  failure = ref(''),
  working = ref(false)
const modal = ref(''),
  dialog = ref(null),
  goal = ref(''),
  target = ref(null),
  formError = ref('')
const headings = { upload: '上传视频', goal: '设置分析目标', help: '使用帮助' }
const jobs = new Map(),
  urls = new Set()
let timer,
  epoch = 0
const samples = () =>
  createSamples().map((v, i) => ({
    ...v,
    poster: ['/sunset.webp', '/city.svg', '/sea.svg'][i],
    sample: true
  }))
const displayName = computed(() => user.value?.nickname || user.value?.username || '访客')
const title = (t) => (t.fileName || '视频').replace(/\.[a-zA-Z0-9]{1,5}$/, '')
function toast(text) {
  notify.value = text
  clearTimeout(timer)
  timer = setTimeout(() => (notify.value = ''), 3200)
}
function launchDemo(origin) {
  demo.value = true
  user.value = { username: '体验账号' }
  tasks.value = samples()
  if (origin === 'film') open(tasks.value[0])
}
function loadAccount() {
  const stamp = epoch
  api
    .health()
    .then(({ data }) => {
      if (stamp === epoch) mockEnabled.value = data?.mockEnabled === true
    })
    .catch(() => {})
  refresh()
}
function login(data) {
  user.value = data
  demo.value = false
  history.replaceState(null, '', location.pathname)
  loadAccount()
}
function cleanup() {
  epoch++
  clear()
  for (const job of jobs.values()) clearInterval(job)
  for (const url of urls) URL.revokeObjectURL(url)
  urls.clear()
  jobs.clear()
  clearTimeout(timer)
}
function leave(expired = false) {
  const wasDemo = demo.value
  if (!wasDemo) {
    if (!expired) api.logout().catch(() => {})
    clearSession()
  }
  cleanup()
  closeModal()
  user.value = null
  menu.value = false
  demo.value = false
  mockEnabled.value = false
  detail.value = null
  search.value = ''
  filter.value = 0
  working.value = false
  notify.value = failure.value = ''
  history.replaceState(null, '', location.pathname)
  if (expired) toast('登录已过期，请重新登录')
  if (wasDemo && getToken() && getStoredUser()) login(getStoredUser())
}
function error(e) {
  if (e.status === 401) return leave(true)
  failure.value = e.message || '请求失败，请稍后重试'
}
async function showModal(name, t) {
  menu.value = false
  modal.value = name
  formError.value = ''
  if (name === 'goal') {
    target.value = t
    goal.value = t.userGoal || '提炼视频要点，按时间整理章节和可操作的建议。'
  }
  await nextTick()
  if (dialog.value && !dialog.value.open) dialog.value.showModal()
}
function closeModal() {
  if (dialog.value?.open) dialog.value.close()
  modal.value = ''
  target.value = null
}
function resetList() {
  detail.value = null
  search.value = ''
  filter.value = 0
}
function reloadLibrary() {
  failure.value = ''
  return refresh()
}
async function open(t) {
  if (working.value) return
  if (t.status === 0 || t.status === 4) return showModal('goal', t)
  if (running(t)) return toast(t.message || '正在处理视频，完成后可查看结果')
  const stamp = epoch
  if (demo.value) {
    detail.value = t
  } else {
    try {
      working.value = true
      const { data } = await api.analysisStatus(t.id)
      if (stamp !== epoch) return
      if (data.status !== 3) {
        await refresh()
        return
      }
      const media = await api.playUrl(t.id).catch((err) => {
        if (err.status === 401) throw err
        return null
      })
      if (stamp !== epoch) return
      detail.value = { ...t, ...data, src: media?.data?.playUrl }
    } catch (e) {
      if (stamp === epoch) error(e)
    } finally {
      if (stamp === epoch) working.value = false
    }
  }
  window.scrollTo(0, 0)
}
async function uploaded(data) {
  closeModal()
  resetList()
  if (demo.value) {
    const old = tasks.value.find((t) => t.videoMd5 === data.videoMd5)
    if (old) {
      toast('该文件已经在本次预览中')
      return open(old)
    }
    const url = URL.createObjectURL(data.file)
    urls.add(url)
    tasks.value.unshift({
      id: Date.now(),
      fileName: data.fileName,
      videoMd5: data.videoMd5,
      totalSize: data.totalSize,
      status: 0,
      src: url
    })
    showModal('goal', tasks.value[0])
  } else {
    const rows = await refresh()
    if (!rows) return
    const t = rows.find((v) => v.id === data)
    if (t && t.status === 0) showModal('goal', t)
    else toast('上传完成，已更新视频库')
  }
}
async function run() {
  if (!goal.value.trim()) {
    formError.value = '请填写分析目标'
    return
  }
  const t = target.value,
    owner = tasks.value.find((a) => a.id === t.id)
  const stamp = epoch
  if (working.value) return
  if (!owner) {
    formError.value = '任务不存在，请刷新视频库'
    return
  }
  let reused = false
  working.value = true
  try {
    if (demo.value) {
      owner.userGoal = goal.value.trim()
      owner.progress = 0
      owner.status = 2
      jobs.set(
        owner.id,
        setInterval(() => {
          owner.progress = Math.min(owner.progress + 10, 100)
          if (owner.progress === 100) {
            clearInterval(jobs.get(owner.id))
            jobs.delete(owner.id)
            if (!owner.sample) {
              const result = createSamples()[0]
              owner.summary = result.summary
              owner.transcription = result.transcription
            }
            owner.status = 3
            owner.simulated = true
            toast('演示完成，点击视频查看示例笔记')
          }
        }, 260)
      )
    } else {
      const { data } = await api.submitAnalysis({ taskId: owner.id, userGoal: goal.value.trim() })
      if (stamp !== epoch) return
      owner.userGoal = goal.value.trim()
      submitted(owner, data)
      reused = data.status === 3 || data.reused
      if (reused) toast('已复用已有笔记')
    }
  } catch (e) {
    if (stamp !== epoch) return
    if (e.status === 401) return leave(true)
    const result = e.payload?.data
    if (e.status === 409 && result?.disposition === 'DUPLICATE') {
      submitted(owner, result)
      toast(result.message || '该任务正在处理中，已接收现有进度')
    } else {
      formError.value = e.message
      return
    }
  } finally {
    if (stamp === epoch) working.value = false
  }
  closeModal()
  detail.value = null
  resetList()
  if (reused) await open(owner)
}
function escape(e) {
  if (e.key !== 'Escape' || modal.value) return
  if (menu.value) menu.value = false
  else if (detail.value) detail.value = null
}
onMounted(() => {
  if (startInDemo) launchDemo('desk')
  else if (user.value) loadAccount()
  window.addEventListener('keydown', escape)
})
onBeforeUnmount(() => {
  cleanup()
  window.removeEventListener('keydown', escape)
})
</script>
<template>
  <LoginPanel v-if="!user" @auth="login" @demo="launchDemo" @help="showModal('help')" />
  <div v-else class="studio" @click="menu = false">
    <header class="workspace-header">
      <div class="wrap">
        <button class="home" @click="resetList" aria-label="返回视频库">
          <Brand />
        </button>
        <span class="demo-tag" v-if="demo">本地体验</span>
        <span class="demo-tag" v-else-if="user.accountType === 1">VIP</span>
        <div class="spacer"></div>
        <button class="flat assist" @click="showModal('help')">
          <Icon name="help" /><span>使用帮助</span>
        </button>
        <div class="profile">
          <button class="profile-name" :aria-expanded="menu" @click.stop="menu = !menu">
            <span>{{ displayName.slice(0, 1) }}</span
            ><b>{{ displayName }}</b
            ><Icon name="down" :size="15" />
          </button>
          <button v-if="menu" class="logout btn secondary" @click="leave()">
            <Icon name="exit" />{{ demo ? '退出体验' : '退出登录' }}
          </button>
        </div>
      </div>
    </header>
    <main class="wrap workspace">
      <button class="failure" v-if="failure" @click="failure = ''">
        {{ failure }}<Icon name="close" />
      </button>
      <ResultPanel
        v-if="detail"
        :item="detail"
        :mock-enabled="mockEnabled"
        :title="title(detail)"
        @back="detail = null"
        @analyze="showModal('goal', detail)"
        @toast="toast"
      />
      <TaskList
        v-else
        v-model:filter="filter"
        v-model:search="search"
        :tasks="tasks"
        :demo="demo"
        :loading="loading"
        :working="working"
        :mock-enabled="mockEnabled"
        @upload="showModal('upload')"
        @open="open"
        @refresh="reloadLibrary"
      />
    </main>
  </div>
  <dialog
    ref="dialog"
    @cancel.prevent="!working && closeModal()"
    @click.self="!working && closeModal()"
    aria-labelledby="modal-title"
  >
    <section class="modal-body">
      <header>
        <h2 id="modal-title">{{ headings[modal] }}</h2>
        <button class="icon" :disabled="working" @click="closeModal" aria-label="关闭">
          <Icon name="close" :size="21" />
        </button>
      </header>
      <UploadPanel
        v-if="modal === 'upload'"
        :demo-mode="demo"
        :mock-enabled="mockEnabled"
        @uploaded="uploaded"
        @expired="leave(true)"
      />
      <form v-else-if="modal === 'goal'" @submit.prevent="run" class="goal">
        <p>{{ target.fileName }}</p>
        <p v-if="target.errorMsg" class="error">{{ target.errorMsg }}</p>
        <label for="goal" class="goal-label">希望从这条视频里了解什么？</label>
        <textarea v-model="goal" id="goal" maxlength="500" rows="4"></textarea>
        <div class="presets">
          <button
            type="button"
            v-for="p in ['提炼核心观点', '整理学习笔记', '列出行动清单']"
            :key="p"
            @click="goal = p"
          >
            {{ p }}
          </button>
        </div>
        <p v-if="demo">仅演示处理流程，会展示预设笔记，内容与上传文件无关。</p>
        <p v-else-if="mockEnabled">当前使用模拟分析，返回示例内容。</p>
        <div v-if="formError" class="error" role="alert">{{ formError }}</div>
        <button type="submit" class="btn primary action" :disabled="working">
          <Icon name="spark" />{{ demo ? '模拟分析' : '开始分析' }}
        </button>
      </form>
      <div v-else-if="modal === 'help'" class="guide">
        <h3>怎样快速体验？</h3>
        <p>选择「免登录体验工作台」，打开任意示例，即可查看摘要、对照章节和复制逐字稿。</p>
        <h3>怎样分析自己的视频？</h3>
        <p>在「我的视频」中上传文件，选择分析目标。点击已完成的视频可查看笔记并导出为文本。</p>
        <h3>我的数据会保存吗？</h3>
        <p v-if="demo">体验模式使用本地样例，选择的文件只在本机读取。</p>
        <p v-else>注册后将保存账号信息。上传的视频和解析结果保存在服务端，免登录体验使用本地样本。</p>
        <button class="btn primary action" @click="closeModal">知道了</button>
      </div>
    </section>
  </dialog>
  <div class="toast" role="status" v-if="notify">{{ notify }}</div>
</template>
