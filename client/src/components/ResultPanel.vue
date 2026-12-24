<script setup>
import { computed, ref } from 'vue'
const props = defineProps({ item: Object, title: String, mockEnabled: Boolean })
const emit = defineEmits(['back', 'analyze', 'toast'])
const tab = ref(0),
  current = ref(0),
  video = ref(null),
  broken = ref(false)
const doc = computed(() => props.item.summary || {})
const chapters = computed(() => doc.value.chapters || [])
const transcript = computed(() =>
  (props.item.transcription || '')
    .split(/\n+/)
    .filter(Boolean)
    .map((line) => {
      // The ASR client can emit bare timestamps or bracketed segment ranges.
      const match = line
        .trimStart()
        .match(/^(?:\[(\d+:\d{2}(?::\d{2})?)[^\]]*\]|(\d+:\d{2}(?::\d{2})?)\s+)\s*(.*)$/)
      return match ? { time: match[1] || match[2], text: match[3] } : { text: line }
    })
)
const asSeconds = (t) =>
  /^\d+:\d{2}(:\d{2})?$/.test(t) ? t.split(':').reduce((a, v) => a * 60 + Number(v), 0) : null
const active = computed(() =>
  chapters.value.findLastIndex((c) => {
    const time = asSeconds(c.startTime)
    return time !== null && time <= current.value
  })
)
const simulated = computed(() => props.item.simulated && !props.item.sample)
function jump(t) {
  const seconds = asSeconds(t)
  if (seconds === null) return
  current.value = seconds
  if (video.value && !simulated.value && !broken.value) video.value.currentTime = current.value
}
const sections = computed(() => [
  [doc.value.summary, ...(doc.value.keyPoints || []).map((x) => '• ' + x)].join('\n\n'),
  chapters.value.map((c) => [c.startTime, c.title, c.content].join(' ')).join('\n\n'),
  props.item.transcription || ''
])
async function copy() {
  try {
    await navigator.clipboard.writeText(sections.value[tab.value])
    emit('toast', '内容已复制')
  } catch {
    emit('toast', '浏览器未允许复制，请选中文字手动复制')
  }
}
function save() {
  const text = [props.title, props.item.userGoal, ...sections.value].join('\n\n')
  const url = URL.createObjectURL(new Blob(['\ufeff', text], { type: 'text/plain;charset=utf-8' }))
  const link = document.createElement('a')
  link.href = url
  link.download = props.title + ' · 视频笔记.txt'
  link.click()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}
</script>
<template>
  <div class="reader">
    <button class="flat go-back" @click="emit('back')"><Icon name="back" :size="17" />我的视频</button>
    <div class="reading-title">
      <h1>{{ title }}</h1>
      <button class="btn secondary" @click="save"><Icon name="save" :size="16" />导出笔记</button>
    </div>
    <p class="hint" v-if="simulated">下方为山野摄影示例笔记，未分析上传文件。示例时间与本地视频无关。</p>
    <p class="hint" v-else-if="mockEnabled">服务端当前使用模拟分析，示例文字和时间可能与视频内容无关。</p>
    <div class="columns">
      <div class="media">
        <div class="still" v-if="item.poster">
          <img
            :src="item.poster"
            alt="视频章节示意图"
            :style="{ objectPosition: 'center ' + [39, 45, 52][active] + '%' }"
          />
          <div>
            <small>示例章节 {{ String(active + 1).padStart(2, '0') }}</small>
            <h3>{{ chapters[active]?.title }}</h3>
          </div>
        </div>
        <video
          v-else-if="item.src && !broken"
          ref="video"
          controls
          preload="metadata"
          :src="item.src"
          @timeupdate="!simulated && (current = video.currentTime)"
          @error="broken = true"
        ></video>
        <div class="no-film" v-else>播放暂不可用，请返回视频库重新打开笔记。</div>
        <div class="time-line" v-if="item.poster">
          <button
            v-for="(c, i) in chapters"
            :key="i"
            :class="{ current: active === i }"
            @click="jump(c.startTime)"
            :title="c.title"
          >
            {{ c.startTime }}
          </button>
        </div>
        <div class="objective">
          <div>
            <h4>分析目标</h4>
            <button class="link" @click="emit('analyze')"><Icon name="edit" :size="15" />重新分析</button>
          </div>
          <p>{{ item.userGoal || '提炼视频内容' }}</p>
        </div>
      </div>
      <section class="notebook">
        <div class="tabs">
          <button
            v-for="(text, i) in ['智能摘要', '章节', '逐字稿']"
            :key="text"
            :class="{ active: tab === i }"
            :aria-pressed="tab === i"
            @click="tab = i"
          >
            <Icon :name="['spark', 'list', 'book'][i]" :size="16" />{{ text }}
          </button>
          <button class="icon" @click="copy" aria-label="复制当前内容" title="复制当前内容">
            <Icon name="copy" :size="17" />
          </button>
        </div>
        <div v-if="tab === 0" class="notes">
          <p>{{ doc.summary || '暂无摘要' }}</p>
          <h3>关键要点</h3>
          <div class="point" v-for="(text, i) in doc.keyPoints" :key="i">
            <span>{{ i + 1 }}</span
            >{{ text }}
          </div>
          <small v-if="doc.tokenCost" class="note-meta">本次总结使用 {{ doc.tokenCost }} tokens</small>
        </div>
        <div v-if="tab === 1" class="notes chapters">
          <button
            v-for="(c, i) in chapters"
            :key="i"
            :class="{ chosen: i === active }"
            :disabled="asSeconds(c.startTime) === null"
            @click="jump(c.startTime)"
          >
            <time>{{ asSeconds(c.startTime) === null ? '第 ' + (i + 1) + ' 章' : c.startTime }}</time>
            <div>
              <h4>{{ c.title }}</h4>
              <p>{{ c.content }}</p>
              <small v-if="c.endTime" class="note-meta">至 {{ c.endTime }}</small>
            </div>
          </button>
          <p v-if="!chapters.length">暂无章节</p>
        </div>
        <div v-if="tab === 2" class="notes transcript">
          <p v-for="(l, i) in transcript" :key="i">
            <button v-if="l.time" @click="jump(l.time)">
              <time>{{ l.time }}</time></button
            >{{ l.text }}
          </p>
          <p v-if="!transcript.length">暂无逐字稿</p>
        </div>
      </section>
    </div>
  </div>
</template>
