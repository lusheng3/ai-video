<script setup>
import { computed, ref } from 'vue'
import Brand from './Brand.vue'
import { api, saveSession } from '../api'
const emit = defineEmits(['auth', 'demo', 'help'])
const reg = ref(new URLSearchParams(location.search).has('register'))
const user = ref(''),
  pw = ref(''),
  repeat = ref(''),
  nick = ref('')
const eyes = ref([false, false]),
  dirty = ref(false),
  tried = ref(false),
  message = ref(''),
  loading = ref(false)
const same = computed(() => repeat.value !== '' && repeat.value === pw.value)
const errors = computed(() => ({
  name: tried.value && !/^\S{3,32}$/u.test(user.value.trim()) ? '用户名应为 3–32 个字符，不含空格' : '',
  pw:
    tried.value && (pw.value.length < 6 || pw.value.length > 64 || !pw.value.trim())
      ? '请输入 6–64 位密码，不能全为空格'
      : '',
  again:
    reg.value && (tried.value || dirty.value) && !same.value
      ? repeat.value
        ? '两次输入的密码不一致'
        : '请再次输入密码'
      : ''
}))
function toggle() {
  reg.value = !reg.value
  tried.value = dirty.value = false
  eyes.value = [false, false]
  pw.value = repeat.value = nick.value = message.value = ''
  const url = new URL(location.href)
  if (reg.value) url.searchParams.set('register', '1')
  else url.searchParams.delete('register')
  history.replaceState(null, '', url)
}
async function submit() {
  if (loading.value) return
  tried.value = true
  message.value = ''
  if (Object.values(errors.value).some(Boolean)) {
    document.getElementById(errors.value.name ? 'user' : errors.value.pw ? 'pw0' : 'pw1')?.focus()
    return
  }
  loading.value = true
  try {
    const body = { username: user.value.trim(), password: pw.value }
    if (reg.value) body.nickname = nick.value.trim() || body.username
    const { data } = await (reg.value ? api.register(body) : api.login(body))
    saveSession(data)
    emit('auth', data)
  } catch (e) {
    message.value = e.status || e.code ? e.message : '暂时无法连接服务，请检查网络或稍后重试'
  } finally {
    loading.value = false
  }
}
const wave = Array.from({ length: 114 }, (_, i) =>
  Math.round(4 + Math.abs(Math.sin(i * 0.43) * Math.sin(i * 0.105 + 1) + 0.38 * Math.sin(i * 2.12)) * 22)
)
</script>

<template>
  <div class="entry">
    <section class="poster">
      <Brand />
      <div class="caption">
        <h1>让长视频，一目了然<span>。</span></h1>
        <p>提炼关键内容，按章节回看，随时查阅逐字稿。</p>
        <button
          type="button"
          class="wave"
          :disabled="loading"
          @click="emit('demo', 'film')"
          aria-label="查看山野日落解析样例"
          title="查看山野日落解析样例"
        >
          <span class="play"><Icon name="play" :size="19" /></span>
          <span class="bars"
            ><i
              v-for="(n, i) in wave"
              :key="i"
              :class="{ passed: i < 42 }"
              :style="{ height: n + 'px' }"
            ></i
          ></span>
          <span class="time">04:42 <em>/</em> 12:48</span>
        </button>
      </div>
    </section>
    <main class="form-wrap">
      <div class="form-top">
        <Brand /><button type="button" class="flat" @click="emit('help')">
          <Icon name="help" :size="17" />使用帮助
        </button>
      </div>
      <form class="account" :class="{ reg }" method="post" @submit.prevent="submit" novalidate>
        <h2>{{ reg ? '创建账号' : '欢迎回来' }}</h2>
        <div class="switch">
          {{ reg ? '已有账号？' : '还没有账号？'
          }}<button type="button" class="link" @click="toggle" :disabled="loading">
            {{ reg ? '立即登录' : '免费注册' }}
          </button>
        </div>
        <div class="field">
          <label for="user">用户名</label>
          <div class="box" :class="{ invalid: errors.name }">
            <Icon name="user" />
            <input
              id="user"
              name="username"
              v-model="user"
              maxlength="32"
              :placeholder="reg ? '3–32 个字符，不含空格' : '请输入用户名'"
              autocomplete="username"
              :aria-invalid="!!errors.name"
              required
            />
          </div>
          <p class="error" role="alert" v-if="errors.name">{{ errors.name }}</p>
        </div>
        <div v-if="reg" class="field">
          <label for="nick">昵称 <small>（选填）</small></label>
          <div class="box">
            <Icon name="edit" /><input
              id="nick"
              name="nickname"
              v-model="nick"
              placeholder="留空时使用用户名"
              maxlength="64"
              autocomplete="off"
            />
          </div>
        </div>
        <div v-for="(label, i) in reg ? ['设置密码', '确认密码'] : ['密码']" :key="i" class="field">
          <label :for="'pw' + i">{{ label }}</label>
          <div class="box" :class="{ invalid: i ? errors.again : errors.pw, matched: i && same }">
            <Icon name="lock" />
            <input
              :id="'pw' + i"
              :name="i ? 'confirmPassword' : 'password'"
              :type="eyes[i] ? 'text' : 'password'"
              :value="i ? repeat : pw"
              @input="i ? (repeat = $event.target.value) : (pw = $event.target.value)"
              @blur="i && (dirty = true)"
              :autocomplete="reg ? 'new-password' : 'current-password'"
              maxlength="64"
              :aria-invalid="!!(i ? errors.again : errors.pw)"
              :placeholder="i ? '再次输入密码' : reg ? '请输入 6–64 位密码' : '请输入密码'"
              required
            />
            <Icon name="check" v-if="i && same" class="ok" />
            <button
              type="button"
              class="icon"
              :aria-label="(eyes[i] ? '隐藏' : '显示') + label"
              :aria-pressed="eyes[i]"
              @click="eyes[i] = !eyes[i]"
            >
              <Icon :name="eyes[i] ? 'hide' : 'eye'" :size="19" />
            </button>
          </div>
          <p class="error" role="alert" v-if="i ? errors.again : errors.pw">
            {{ i ? errors.again : errors.pw }}
          </p>
        </div>
        <p class="error" role="alert" v-if="message">{{ message }}</p>
        <button type="submit" class="btn primary action" :disabled="loading">
          {{ loading ? '处理中…' : reg ? '注册并登录' : '登录' }}<Icon name="arrow" :size="19" />
        </button>
        <div class="or"><span>或</span></div>
        <button
          type="button"
          class="btn secondary action"
          @click="emit('demo', 'desk')"
          :disabled="loading"
        >
          <span class="mini-play"><Icon name="play" :size="12" /></span>免登录体验工作台
        </button>
      </form>
      <div class="foot">DoVideo AI<span>·</span>长视频解析工作台</div>
    </main>
  </div>
</template>
