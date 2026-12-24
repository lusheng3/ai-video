<script setup>
import { computed } from 'vue'
import { running } from '../useTaskFeed'
const props = defineProps({
  tasks: Array,
  demo: Boolean,
  working: Boolean,
  loading: Boolean,
  mockEnabled: Boolean
})
const emit = defineEmits(['open', 'upload', 'refresh'])
const search = defineModel('search', { default: '' })
const filter = defineModel('filter', { default: 0 })
const states = ['待分析', '排队中', '分析中', '已完成', '分析失败', '合并中']
const filters = [
  { label: '全部视频', match: () => true },
  { label: '待分析', match: (t) => t.status === 0 },
  { label: '处理中', match: running },
  { label: '已完成', match: (t) => t.status === 3 },
  { label: '失败', match: (t) => t.status === 4 }
]
const shown = computed(() =>
  props.tasks.filter(
    (t) =>
      filters[filter.value].match(t) &&
      (t.fileName || '').toLowerCase().includes(search.value.trim().toLowerCase())
  )
)
function resetList() {
  filter.value = 0
  search.value = ''
}
const clock = (t) =>
  Math.floor(t / 60)
    .toString()
    .padStart(2, '0') +
  ':' +
  String(Math.floor(t % 60)).padStart(2, '0')
const size = (n) =>
  n < 1048576
    ? (n / 1024).toFixed(1) + ' KB'
    : n >= 1073741824
      ? (n / 1073741824).toFixed(2) + ' GB'
      : (n / 1048576).toFixed(1) + ' MB'
const title = (t) => (t.fileName || '视频').replace(/\.[a-zA-Z0-9]{1,5}$/, '')
</script>
<template>
  <div class="library-top">
    <h1>我的视频</h1>
    <button class="btn primary" @click="emit('upload')"><Icon name="upload" />上传视频</button>
  </div>
  <div class="toolbar">
    <nav class="filters">
      <button
        v-for="(label, i) in filters"
        :class="{ active: filter === i }"
        :aria-pressed="filter === i"
        :key="label"
        @click="filter = i"
      >
        {{ label.label }}<span v-if="!i">{{ tasks.length }}</span>
      </button>
    </nav>
    <div class="box query">
      <Icon name="search" :size="17" /><input
        type="search"
        placeholder="搜索视频名称"
        aria-label="搜索视频名称"
        v-model="search"
      />
    </div>
    <button
      class="icon"
      v-if="!demo"
      @click="emit('refresh')"
      :disabled="loading || working"
      aria-label="刷新列表"
    >
      <Icon name="refresh" />
    </button>
  </div>
  <div class="gallery" v-if="shown.length">
    <button
      class="film"
      v-for="t in shown"
      :key="t.id"
      @click="emit('open', t)"
      :disabled="working"
      :title="t.fileName"
    >
      <div class="cover">
        <img :src="t.poster" v-if="t.poster" alt="" />
        <video v-else-if="t.src" :src="t.src" preload="metadata" muted playsinline></video>
        <span class="file-cover" v-else :class="'tint-' + (t.id % 3)">
          <Icon name="play" :size="34" />
          <small>{{ /\.([a-z0-9]{1,6})$/i.exec(t.fileName)?.[1]?.toUpperCase() || 'VIDEO' }}</small>
        </span>
        <small v-if="t.duration" class="stamp">{{ clock(t.duration) }}</small>
        <span v-if="t.sample" class="sample">示例</span>
        <strong v-if="running(t)"
          >{{ t.stageLabel || states[t.status] }} {{ t.progress == null ? '' : t.progress + '%' }}</strong
        >
      </div>
      <div class="film-info">
        <h3>{{ title(t) }}</h3>
        <div class="metadata">
          <span :class="'status s' + t.status">{{ states[t.status] }}</span
          ><i>·</i>{{ size(t.totalSize) }} <span class="spacer"></span
          ><span class="enter"
            >{{
              t.status === 3 ? '查看笔记' : running(t) ? '查看进度' : t.status === 4 ? '重试' : '开始分析'
            }}<Icon name="chevron" :size="15"
          /></span>
        </div>
        <div v-if="running(t)" class="track"><i :style="{ width: (t.progress || 0) + '%' }"></i></div>
      </div>
    </button>
  </div>
  <section class="empty" v-else-if="loading">正在读取视频库…</section>
  <section class="empty" v-else>
    <Icon :name="tasks.length ? 'search' : 'video'" :size="36" />
    <h3>{{ tasks.length ? '没有符合条件的视频' : '上传第一个视频' }}</h3>
    <button class="link" @click="tasks.length ? resetList() : emit('upload')">
      {{ tasks.length ? '清除筛选' : '选择视频文件' }}
    </button>
  </section>
  <p class="disclaimer" v-if="demo">
    <Icon
      name="shield"
      :size="16"
    />体验模式下，视频只在本机读取，解析结果使用示例内容。刷新页面会清空本次更改。
  </p>
  <p class="disclaimer" v-else-if="mockEnabled">
    <Icon name="shield" :size="16" />当前使用模拟转写与摘要，上传的文件会保存在服务器。
  </p>
</template>
