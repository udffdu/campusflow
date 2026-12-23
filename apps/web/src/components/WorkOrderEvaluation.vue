<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue'
import { ApiError } from '../api'
import { maintenance, maintenanceEnabled, type Evaluation, type EvaluationInput, type EvaluationResponse } from '../maintenance'
import { can, session } from '../session'

type Order = {
  id: string
  version: number
  status: string
  assigneeId: string | null
  reporterId?: string
  evaluation?: Evaluation
}
const props = defineProps<{ order: Order; mode: 'reporter' | 'manager' | 'repair' }>()
const emit = defineEmits<{ refresh: [] }>()
const labels = ['很不满意', '不满意', '一般', '满意', '非常满意']
const userId = computed(() => session.user?.id)
const isWorker = computed(() => props.order.assigneeId === userId.value)
const isOwner = computed(() => props.mode === 'reporter' && can('maintenance.read.own')
  && props.order.reporterId === userId.value && !isWorker.value)
const visible = computed(() => {
  if (!session.user?.active || props.order.status !== 'COMPLETED') return false
  if (props.mode === 'manager') return can('maintenance.read.scope') && can('maintenance.dispatch')
  if (props.mode === 'repair') return can('maintenance.repair') && isWorker.value
  return isOwner.value
})
const open = computed(() => maintenanceEnabled() && import.meta.env.VITE_M3_EVALUATION_ENABLED === 'true')
const allowed = computed(() => visible.value && isOwner.value && open.value && can('maintenance.evaluate')
  && !!props.order.assigneeId && !props.order.evaluation
  && Number.isSafeInteger(props.order.version) && props.order.version > 0)
const rating = ref(0)
const comment = ref('')
const length = computed(() => [...comment.value.trim()].length)
const busy = ref(false)
const error = ref('')
const blocked = ref(false)
const attempt = ref<{key:string; body:EvaluationInput} | null>(null)
const confirmed = ref<Evaluation>()
const result = computed(() => props.order.evaluation ?? confirmed.value)
const time = computed(() => {
  const date = result.value?.createdAt
  if (!date || !Number.isFinite(Date.parse(date))) return ''
  return new Date(date).toLocaleString('zh-CN', { timeZone:'Asia/Shanghai', hour12:false })
})
let revision = 0
let pending: AbortController | undefined
watch([userId, () => props.order.id, () => props.order.version, () => props.mode, allowed, visible], () => {
  revision++
  pending?.abort()
  rating.value = 0
  comment.value = error.value = ''
  busy.value = blocked.value = false
  attempt.value = null
  confirmed.value = undefined
})
onUnmounted(() => { revision++; pending?.abort() })
watch([rating, comment], () => {
  if (!attempt.value) error.value = ''
})

function handleFailure(e: unknown) {
  const status = e instanceof ApiError ? e.status : 0
  const code = e instanceof ApiError ? e.code : ''
  const errors: Record<number,string> = {
    401: '登录已失效，请重新登录。',
    403: '当前账号无权评价此工单。',
    404: '工单不存在或不属于当前账号。',
    409: code === 'ALREADY_EVALUATED' ? '该工单已有评价，请刷新查看。' : '工单或请求内容已变化，请刷新核对。'
  }
  if (status === 400) {
    attempt.value = null
    error.value = '请核对评分和评价内容后重新提交。'
  } else if (code === 'CSRF_INVALID') {
    error.value = '安全令牌已失效，请重试以获取新令牌。'
  } else if (code === 'EVALUATION_STORAGE_NOT_READY') {
    blocked.value = true
    error.value = '评价服务暂未开放，本次评价未保存。'
  } else if (errors[status]) {
    blocked.value = true
    error.value = errors[status]
  } else {
    error.value = '无法确认评价是否已保存。请重试原评价，或刷新工单核对。'
  }
  if (e instanceof ApiError && e.requestId) error.value += '（请求编号：' + e.requestId + '）'
}

async function submit() {
  if (!allowed.value || busy.value || blocked.value || result.value) return
  if (!attempt.value) {
    if (!Number.isInteger(rating.value) || rating.value < 1 || rating.value > 5) {
      error.value = '请选择 1 至 5 星。'
      return
    }
    if (length.value > 500) { error.value = '评价内容不能超过 500 个字符。'; return }
    attempt.value = {
      key: crypto.randomUUID(),
      body: { expectedVersion: props.order.version, rating: rating.value, comment: comment.value.trim() }
    }
  }
  const {key, body} = attempt.value
  const ticket = revision
  pending = new AbortController()
  busy.value = true
  error.value = ''
  try {
    const saved = await maintenance<EvaluationResponse>(
      '/work-orders/' + encodeURIComponent(props.order.id) + '/evaluation', body, key, pending.signal)
    if (ticket !== revision || !allowed.value) return
    if (saved?.id !== props.order.id || saved.status !== 'COMPLETED'
        || saved.version !== body.expectedVersion + 1 || saved.evaluation?.rating !== body.rating) {
      handleFailure(null)
      return
    }
    confirmed.value = saved.evaluation
    attempt.value = null
    emit('refresh')
  } catch (e) {
    if (ticket === revision) handleFailure(e)
  } finally {
    if (ticket === revision) { pending = undefined; busy.value = false }
  }
}
</script>

<template>
  <section v-if="visible && (result || isOwner)" class="evaluation" aria-label="维修服务评价"
           :data-live-busy="!!(busy || attempt || rating || comment)">
    <header>
      <h3>维修服务评价</h3>
      <span v-if="result" role="status" class="badge">已评价</span>
    </header>
    <template v-if="result">
      <div class="score">
        <span class="stars" aria-hidden="true"><span v-for="n in 5" :key="n" :class="{filled:n <= result.rating}">★</span></span>
        <strong>{{ result.rating }} 分</strong>
      </div>
      <template v-if="!isWorker">
        <p v-if="result.comment" class="preserve-lines">{{ result.comment }}</p>
        <time v-if="time" :datetime="result.createdAt">{{ time }}（上海时间）</time>
      </template>
    </template>
    <p v-else-if="!open" class="hint">评价功能暂未开放。</p>
    <p v-else-if="!allowed" class="hint">当前账号无法评价此工单。</p>
    <form v-else @submit.prevent="submit" :aria-busy="busy">
      <fieldset :disabled="busy || !!attempt">
        <legend>本次维修服务怎么样？</legend>
        <div class="score">
          <div class="stars">
            <label v-for="n in 5" :key="n" :title="labels[n-1]">
              <input type="radio" name="rating" v-model="rating" :value="n" :aria-label="n + ' 星，' + labels[n-1]">
              <span aria-hidden="true" :class="{filled:n <= rating}">★</span>
            </label>
          </div>
          <strong aria-live="polite">{{ rating ? labels[rating-1] : '请选择星级' }}</strong>
        </div>
        <label class="comment">
          <span>评价内容（选填）</span>
          <textarea v-model="comment" rows="3" placeholder="可以写下维修体验或改进建议，请勿填写个人联系方式。"
                    :aria-invalid="length > 500" aria-describedby="evaluation-length" />
        </label>
        <div class="counter" id="evaluation-length" :class="{over:length > 500}" aria-live="polite">
          <span v-if="length > 500">请删减 {{ length - 500 }} 个字符。</span>{{ length }} / 500
        </div>
      </fieldset>
      <p v-if="error" class="form-error" role="alert">{{ error }}</p>
      <footer>
        <span class="hint">每张工单只能评价一次，提交后无法修改或删除。</span>
        <button v-if="!blocked" class="button" type="submit" :disabled="busy || length > 500">
          {{ busy ? '正在提交…' : attempt ? '重试原评价' : '提交评价' }}
        </button>
        <button v-if="attempt && !busy" class="button secondary" type="button" @click="emit('refresh')">刷新工单</button>
      </footer>
    </form>
  </section>
</template>

<style scoped>
.evaluation{display:grid;gap:12px;padding:20px;border-radius:12px;border:1px solid #dce6dc;background:#f8faf6;min-width:0}
header,footer,.score,.stars{display:flex;align-items:center}
header,footer,.score{gap:12px;flex-wrap:wrap}
header{justify-content:space-between}
.badge{background:#e3efe6;color:var(--green);padding:4px 10px;border-radius:20px;font-size:12px}
fieldset{border:0;padding:0;margin:0;min-width:0}
legend{padding:0;font-size:13px}
fieldset .score{margin:6px 0 14px}
.stars{font-size:28px;line-height:1;color:#a4afa9}
.stars label{position:relative;cursor:pointer}
.stars label span{display:grid;place-items:center;width:38px;height:40px;border-radius:6px}
.stars input{position:absolute;width:1px;height:1px;padding:0;margin:0;opacity:0}
.stars input:focus-visible+span{outline:2px solid var(--green)}
.stars label:hover input:enabled+span{background:#fff0cb}
.stars input:disabled+span{cursor:default}
.filled{color:#c27b0b}
strong{color:var(--green);font-size:14px}
.comment{display:grid;gap:8px;font-size:13px}
textarea{resize:vertical;line-height:1.6}
.counter,.hint,time{font-size:12px;color:#53695d;line-height:1.7}
.counter{text-align:right}
.over{color:#a42d22}
footer{margin-top:14px}
.hint{margin-right:auto}
.preserve-lines{overflow-wrap:anywhere;white-space:pre-wrap}
@media(max-width:480px){.evaluation{padding:14px}.stars label span{width:34px}footer button{width:100%}}
</style>
