<script setup>
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import SparkMD5 from 'spark-md5'
import { api } from '../api'

const props = defineProps({ demoMode: Boolean, mockEnabled: Boolean })
const emit = defineEmits(['uploaded', 'expired'])

const CHUNK_SIZE = 5 * 1024 * 1024
const CONCURRENCY = 3
const MAX_ATTEMPTS = 3
const CHUNK_TIMEOUT_MS = 60_000
const MERGE_TIMEOUT_MS = 300_000
const input = ref(null)
const file = shallowRef(null)
const phase = ref('idle')
const error = ref('')
const dragDepth = ref(0)
const hashProgress = ref(0)
const fileMd5 = ref('')
const completed = ref(0)
const totalChunks = computed(() => (file.value ? Math.ceil(file.value.size / CHUNK_SIZE) : 0))
const busy = computed(() => ['hashing', 'checking', 'uploading', 'merging'].includes(phase.value))
const inProgress = computed(() => phase.value !== 'idle' && !!file.value)
const progress = computed(() => {
  if (phase.value === 'done') return 100
  if (!fileMd5.value) return hashProgress.value
  return totalChunks.value ? Math.floor((completed.value / totalChunks.value) * 100) : 0
})
const status = computed(
  () =>
    ({
      hashing: props.demoMode ? '正在读取本地视频' : '正在校验视频',
      checking: '正在核对已上传的分片',
      uploading: '已上传 ' + completed.value + ' / ' + totalChunks.value + ' 个分片',
      merging: '正在合并视频',
      done: props.demoMode ? '已添加到本地' : '上传完成',
      paused: '已暂停',
      error: props.demoMode ? '读取中断' : '上传中断'
    })[phase.value] || ''
)
const primaryLabel = computed(() => {
  if (phase.value === 'error') return '重试'
  if (phase.value === 'paused') return props.demoMode ? '继续读取' : '继续上传'
  return props.demoMode ? '添加到工作台' : '开始上传'
})

let session = null

function formatSize(bytes) {
  if (bytes < 1024) return bytes + ' B'
  if (bytes < 1024 ** 2) return (bytes / 1024).toFixed(1) + ' KB'
  if (bytes < 1024 ** 3) return (bytes / 1024 ** 2).toFixed(1) + ' MB'
  return (bytes / 1024 ** 3).toFixed(2) + ' GB'
}

function pause() {
  session?.abort()
  session = null
  if (busy.value) phase.value = 'paused'
}

function reset() {
  pause()
  phase.value = 'idle'
  file.value = null
  fileMd5.value = ''
  completed.value = 0
  hashProgress.value = 0
  error.value = ''
  dragDepth.value = 0
}

function selectFile(files) {
  if (busy.value || !files?.length) return
  reset()
  if (files.length > 1) {
    error.value = '一次请选择一个视频。'
    return
  }
  const picked = files[0]
  if (!picked.size) {
    error.value = '文件为空，请重新选择视频。'
    return
  }
  if (
    !picked.type.startsWith('video/') &&
    !/\.(mp4|m4v|mov|webm|avi|mkv|flv|wmv|mpeg|mpg|ts|mts|m2ts|3gp|ogv)$/i.test(picked.name)
  ) {
    error.value = '请选择视频文件，例如 MP4、MOV 或 WebM。'
    return
  }
  file.value = picked
}

function pick(event) {
  selectFile(event.target.files)
  event.target.value = ''
}

function drop(event) {
  dragDepth.value = 0
  selectFile(event.dataTransfer?.files)
}

function stopIfAborted(signal) {
  if (signal.aborted) throw new DOMException('Aborted', 'AbortError')
}

function delay(ms, signal) {
  stopIfAborted(signal)
  return new Promise((resolve, reject) => {
    const id = setTimeout(() => {
      signal.removeEventListener('abort', cancel)
      resolve()
    }, ms)
    function cancel() {
      clearTimeout(id)
      reject(new DOMException('Aborted', 'AbortError'))
    }
    signal.addEventListener('abort', cancel, { once: true })
  })
}

// Demo mode uses the selected File only. No worker download or API calls.
async function readLocal(target, signal) {
  const digest = new SparkMD5.ArrayBuffer()
  const step = 1024 * 1024
  for (let offset = 0; offset < target.size; offset += step) {
    stopIfAborted(signal)
    const data = await target.slice(offset, offset + step).arrayBuffer()
    stopIfAborted(signal)
    digest.append(data)
    hashProgress.value = Math.floor(((offset + data.byteLength) * 100) / target.size)
  }
  return digest.end()
}

function computeFileMd5(target, signal) {
  return new Promise((resolve, reject) => {
    const worker = new Worker(new URL('../workers/md5.worker.js', import.meta.url), { type: 'module' })
    const finish = (err, md5) => {
      signal.removeEventListener('abort', cancel)
      worker.terminate()
      if (err) reject(err)
      else resolve(md5)
    }
    const cancel = () => finish(new DOMException('Aborted', 'AbortError'))
    signal.addEventListener('abort', cancel, { once: true })
    worker.onmessage = ({ data }) => {
      if (signal.aborted) return
      if (data.type === 'progress') hashProgress.value = data.progress
      else if (data.type === 'done') finish(null, data.md5)
      else if (data.type === 'error') finish(new Error(data.message))
    }
    worker.onerror = () => finish(new Error('视频校验失败，请重新选择文件。'))
    try {
      worker.postMessage({ file: target })
    } catch (e) {
      finish(e)
    }
  })
}

function retryable(err) {
  const code = err?.status
  return (
    !code ||
    code === 408 ||
    code === 429 ||
    code >= 500 ||
    (code === 400 && /MD5|损坏|corrupt/i.test(err.message || ''))
  )
}

async function requestWithRetry(call, signal, merging = false) {
  for (let attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
    stopIfAborted(signal)
    const controller = new AbortController()
    const cancel = () => controller.abort()
    signal.addEventListener('abort', cancel, { once: true })
    const timer = setTimeout(cancel, merging ? MERGE_TIMEOUT_MS : CHUNK_TIMEOUT_MS)
    try {
      return await call(controller.signal)
    } catch (err) {
      stopIfAborted(signal)
      if (attempt === MAX_ATTEMPTS || !(retryable(err) || (merging && err.status === 409))) throw err
    } finally {
      clearTimeout(timer)
      signal.removeEventListener('abort', cancel)
    }
    const wait = merging ? 1500 * attempt : 1000 * 2 ** (attempt - 1) + Math.random() * 300
    await delay(wait, signal)
  }
}

async function check(meta, signal) {
  phase.value = 'checking'
  const { data } = await api.checkUpload(meta, { signal })
  stopIfAborted(signal)
  const indices = new Set(data.uploadedChunks || [])
  completed.value = indices.size
  return { indices, existing: data.deduplicated ? data.taskId : null }
}

async function uploadMissing(target, meta, indices, signal) {
  phase.value = 'uploading'
  let cursor = 0
  let fatal = null
  async function uploadNext() {
    while (cursor < meta.totalChunks && !fatal) {
      stopIfAborted(signal)
      const index = cursor++
      if (indices.has(index)) continue
      const blob = target.slice(index * CHUNK_SIZE, (index + 1) * CHUNK_SIZE)
      try {
        const buffer = await blob.arrayBuffer()
        stopIfAborted(signal)
        if (fatal) return
        const params = {
          fileMd5: meta.fileMd5,
          chunkIndex: index,
          totalChunks: meta.totalChunks,
          chunkMd5: SparkMD5.ArrayBuffer.hash(buffer)
        }
        await requestWithRetry((s) => api.uploadChunk(params, blob, { signal: s }), signal)
        stopIfAborted(signal)
        completed.value++
      } catch (err) {
        stopIfAborted(signal)
        if ([400, 401, 403].includes(err.status) && !retryable(err)) fatal = err
        // Ask the server which chunks arrived even when a request timed out.
      }
    }
  }
  const count = Math.min(CONCURRENCY, meta.totalChunks - indices.size)
  await Promise.all(Array.from({ length: count }, uploadNext))
  stopIfAborted(signal)
  if (fatal) throw fatal
}

async function upload(target, meta, signal) {
  let state = await check(meta, signal)
  stopIfAborted(signal)
  if (state.existing != null) return state.existing
  if (state.indices.size < meta.totalChunks) {
    await uploadMissing(target, meta, state.indices, signal)
    stopIfAborted(signal)
    state = await check(meta, signal)
    if (state.existing != null) return state.existing
  }
  stopIfAborted(signal)
  if (state.indices.size < meta.totalChunks) {
    throw new Error('还有 ' + (meta.totalChunks - state.indices.size) + ' 个分片未传完，重试将从断点继续。')
  }
  phase.value = 'merging'
  const { data } = await requestWithRetry((s) => api.merge(meta, { signal: s }), signal, true)
  return data.taskId
}

async function start() {
  const target = file.value
  if (!target || busy.value || phase.value === 'done') return
  const demo = props.demoMode
  session = new AbortController()
  const { signal } = session
  error.value = ''
  try {
    if (!fileMd5.value) {
      phase.value = 'hashing'
      hashProgress.value = 0
      const md5 = await (demo ? readLocal(target, signal) : computeFileMd5(target, signal))
      stopIfAborted(signal)
      fileMd5.value = md5
    }
    const meta = {
      fileName: target.name,
      totalSize: target.size,
      totalChunks: totalChunks.value,
      fileMd5: fileMd5.value
    }
    const result = demo
      ? {
          demo: true,
          file: target,
          fileName: meta.fileName,
          totalSize: meta.totalSize,
          totalChunks: meta.totalChunks,
          videoMd5: meta.fileMd5
        }
      : await upload(target, meta, signal)
    stopIfAborted(signal)
    phase.value = 'done'
    emit('uploaded', result)
  } catch (err) {
    if (signal.aborted) return
    phase.value = 'error'
    if (err.status === 401) {
      emit('expired')
      return
    }
    error.value = demo
      ? '无法读取本地视频，请重试或更换文件。'
      : err.name === 'AbortError'
        ? '请求超时，请重试。'
        : err.message || '连接中断，请重试。'
  } finally {
    if (session?.signal === signal) session = null
  }
}

watch(() => props.demoMode, reset)
onBeforeUnmount(pause)
defineExpose({ pause, reset })
</script>

<template>
  <section
    class="uploader"
    :class="{ hovering: dragDepth > 0 && !busy }"
    @dragenter.prevent="dragDepth++"
    @dragleave.prevent="dragDepth = Math.max(0, dragDepth - 1)"
    @dragover.prevent
    @drop.prevent="drop"
  >
    <input
      ref="input"
      hidden
      type="file"
      accept="video/*,.mkv,.avi,.mov,.webm,.m4v,.flv"
      :disabled="busy"
      @change="pick"
    />
    <button v-if="!file" class="drop-zone" type="button" @click="input.click()">
      <span class="symbol">
        <svg viewBox="0 0 24 24" aria-hidden="true">
          <path d="M12 16V3m-5 5 5-5 5 5M4 14v4a3 3 0 0 0 3 3h10a3 3 0 0 0 3-3v-4" />
        </svg>
      </span>
      <strong>{{ dragDepth ? '松开以添加视频' : '拖放视频到这里' }}</strong>
      <span class="formats">支持 MP4、MOV、WebM 等视频格式</span>
      <span class="choose">选择视频文件</span>
    </button>
    <div v-else class="selected">
      <div class="file-line">
        <span class="symbol">
          <svg viewBox="0 0 24 24" aria-hidden="true">
            <rect x="3" y="4" width="18" height="16" rx="3" />
            <path d="m10 9 5 3-5 3Z" />
          </svg>
        </span>
        <div class="file-meta">
          <strong :title="file.name">{{ file.name }}</strong>
          <span>{{ formatSize(file.size) }}</span>
        </div>
        <button v-if="!busy" class="remove" aria-label="移除视频" type="button" @click="reset">
          <svg viewBox="0 0 24 24" aria-hidden="true"><path d="m6 6 12 12m0-12L6 18" /></svg>
        </button>
      </div>
      <div v-if="inProgress" class="transfer">
        <div class="state">
          <span role="status">{{ status }}</span>
          <span>{{ progress }}%</span>
        </div>
        <progress max="100" :value="progress" :aria-label="status" />
      </div>
    </div>
    <p v-if="error" role="alert" class="failure">{{ error }}</p>
    <p class="note">
      <svg viewBox="0 0 24 24" aria-hidden="true">
        <circle cx="12" cy="12" r="9" />
        <path d="M12 11v5m0-9v.3" />
      </svg>
      {{
        demoMode
          ? '演示模式下，视频仅保留在本机，分析结果为示例。'
          : mockEnabled
            ? '文件将保存到服务器，转写与摘要使用模拟数据。请勿上传敏感视频。'
            : '文件将上传至服务器，重新选择同一视频可断点续传。'
      }}
    </p>
    <div v-if="file && phase !== 'done'" class="actions">
      <button v-if="busy" type="button" class="quiet" @click="pause">
        <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M8 5v14M16 5v14" /></svg>
        {{ phase === 'merging' ? '停止等待' : '暂停' }}
      </button>
      <template v-else>
        <button type="button" class="quiet" @click="input.click()">更换视频</button>
        <button type="button" class="go" @click="start">{{ primaryLabel }}</button>
      </template>
    </div>
  </section>
</template>

<style scoped>
.uploader {
  --green: #006c60;
  --line: #dce5e4;
  color: #1c3432;
  font-size: 14px;
  text-align: left;
  margin-top: 18px;
  width: 100%;
}
.uploader * {
  box-sizing: border-box;
}
.uploader button {
  font: inherit;
  color: inherit;
  background: white;
  border: none;
  cursor: pointer;
}
.uploader button:focus-visible {
  outline: 3px solid #239689;
  outline-offset: 3px;
}
.uploader svg {
  display: block;
  flex: none;
  width: 18px;
  height: 18px;
  fill: none;
  stroke: currentColor;
  stroke-width: 1.8;
  stroke-linejoin: round;
  stroke-linecap: round;
}
.uploader .drop-zone,
.selected {
  width: 100%;
  border-radius: 14px;
  border: 1px solid var(--line);
  transition:
    border-color 0.16s,
    background-color 0.16s;
}
.uploader .drop-zone {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 7px;
  padding: 31px 12px 26px;
  border: 1.5px dashed #b4ccc7;
  background-color: #fbfdfc;
  text-align: center;
}
.drop-zone > * {
  pointer-events: none;
}
.uploader .drop-zone:hover,
.hovering .drop-zone,
.hovering .selected {
  border-color: var(--green);
  background: #f1faf7;
}
.symbol {
  display: grid;
  place-items: center;
  background: #e2f3ee;
  color: var(--green);
  width: 44px;
  height: 44px;
  border-radius: 12px;
  flex: none;
}
.drop-zone .symbol {
  width: 50px;
  height: 50px;
  margin-bottom: 5px;
  border-radius: 16px;
}
.symbol svg {
  width: 24px;
  height: 24px;
}
.drop-zone strong {
  font-size: 16px;
  font-weight: 600;
}
.formats,
.file-meta span,
.note,
.state {
  color: #5e726f;
  font-size: 13px;
}
.choose,
.actions button {
  min-height: 40px;
  padding: 9px 18px;
  border-radius: 10px;
  display: inline-flex;
  justify-content: center;
  align-items: center;
  gap: 6px;
  font-weight: 600;
}
.choose {
  margin-top: 12px;
}
.choose,
.actions .go {
  background: var(--green);
  color: white;
}
.drop-zone:hover .choose,
.actions .go:hover {
  background: #00574e;
}
.selected {
  padding: 16px;
}
.file-line,
.state,
.note,
.actions {
  display: flex;
  align-items: center;
  gap: 12px;
}
.file-meta {
  flex: 1;
  min-width: 0;
}
.file-meta strong {
  display: block;
  margin-bottom: 4px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.uploader .remove {
  width: 34px;
  height: 34px;
  display: grid;
  place-items: center;
  color: #647873;
  border-radius: 8px;
  padding: 0;
}
.uploader .remove:hover,
.actions .quiet:hover {
  background: #edf5f2;
}
.transfer {
  margin-top: 18px;
}
.state {
  justify-content: space-between;
  margin-bottom: 8px;
  font-variant-numeric: tabular-nums;
}
.state span:last-child {
  color: var(--green);
}
progress {
  display: block;
  appearance: none;
  width: 100%;
  height: 6px;
  border: 0;
  background: #e5eeeb;
  border-radius: 6px;
  overflow: hidden;
  accent-color: var(--green);
}
progress::-webkit-progress-bar {
  background: #e5eeeb;
}
progress::-webkit-progress-value {
  background: var(--green);
  border-radius: 6px;
}
progress::-moz-progress-bar {
  background: var(--green);
  border-radius: 6px;
}
.note,
.failure {
  margin: 14px 0 0;
  gap: 7px;
  align-items: flex-start;
  line-height: 1.65;
}
.note svg {
  width: 16px;
  height: 16px;
  margin-top: 3px;
}
.failure {
  color: #ad382e;
  overflow-wrap: anywhere;
}
.actions {
  justify-content: flex-end;
  margin-top: 22px;
}
.actions .quiet {
  border: 1px solid var(--line);
}
@media (max-width: 520px) {
  .actions {
    gap: 8px;
  }
  .actions button {
    flex: 1;
    padding: 10px 6px;
    min-height: 44px;
  }
  .selected {
    padding: 12px;
  }
  .file-line {
    gap: 8px;
  }
  .formats {
    font-size: 12px;
  }
}
</style>
