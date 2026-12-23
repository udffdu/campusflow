<script setup lang="ts">
import { computed } from 'vue'
import { stateName } from '../maintenance'
import { can, session } from '../session'

type Stage = 'PENDING_DISPATCH' | 'ASSIGNED' | 'IN_PROGRESS' | 'PENDING_ACCEPTANCE'
export interface Escalation {
  state: 'OVERDUE' | 'ON_TIME' | 'UNCONFIGURED' | 'INVALID_HISTORY' | 'CLOSED'
  startedAt?: string
  dueAt?: string
  records?: { stage: Stage; occurredAt: string; dueAt: string; current: boolean }[]
  retry?: { attempts: number; retryAt: string }
}

const props = defineProps<{ status: string; data?: Escalation; compact?: boolean }>()
const visible = computed(() => session.user?.active && can('maintenance.read.scope') && can('maintenance.dispatch'))
const stages = ['PENDING_DISPATCH', 'ASSIGNED', 'IN_PROGRESS', 'PENDING_ACCEPTANCE']
const formatter = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false
})
function time(value?: string) {
  return value && Number.isFinite(Date.parse(value)) ? formatter.format(new Date(value)) : ''
}
const timing = computed(() => {
  if (props.status === 'COMPLETED') return 'CLOSED'
  const data = props.data
  if (!data || !stages.includes(props.status)) return 'UNKNOWN'
  if (data.state === 'INVALID_HISTORY' || data.state === 'UNCONFIGURED') return data.state
  if ((data.state === 'OVERDUE' || data.state === 'ON_TIME') && time(data.startedAt) && time(data.dueAt)
      && Date.parse(data.dueAt!) >= Date.parse(data.startedAt!)) return data.state
  return 'UNKNOWN'
})
const labels = {
  OVERDUE: '已超时', ON_TIME: '时限内', CLOSED: '已结束', UNCONFIGURED: '时限未配置',
  INVALID_HISTORY: '阶段记录异常', UNKNOWN: '时限信息暂不可用'
}
const records = computed(() => {
  const rows = props.data?.records
  if (!Array.isArray(rows) || !rows.every(r => r && stages.includes(r.stage)
      && time(r.occurredAt) && time(r.dueAt) && typeof r.current === 'boolean')) return undefined
  return rows
})
const current = computed(() => timing.value !== 'CLOSED' && records.value?.some(
  row => row.current && row.stage === props.status))
const retry = computed(() => {
  const value = props.data?.retry
  if (timing.value === 'OVERDUE' && records.value && !current.value && value
      && Number.isSafeInteger(value.attempts) && value.attempts > 0 && time(value.retryAt)) return value
  return undefined
})
</script>

<template>
  <template v-if="visible">
    <div v-if="compact">
      <span v-if="timing === 'OVERDUE' || timing === 'ON_TIME' || timing === 'INVALID_HISTORY'"
            class="tag" :class="timing">
        {{ labels[timing] }}<template v-if="timing !== 'INVALID_HISTORY'"> · 截止 {{ time(data?.dueAt) }}</template>
      </span>
    </div>
    <section v-else class="escalation" aria-label="处理时限与升级记录">
      <header>
        <h3>处理时限</h3>
        <span class="tag" :class="timing" role="status">{{ labels[timing] }}</span>
      </header>
      <p v-if="timing === 'CLOSED'">工单已完成，停止计时。</p>
      <p v-else-if="timing === 'INVALID_HISTORY'">无法核对本轮起点，请检查工单操作历史。</p>
      <p v-else-if="timing === 'UNKNOWN'">请稍后刷新工单，重新获取时限信息。</p>
      <dl v-else>
        <div><dt>本轮起点</dt><dd>{{ time(data?.startedAt) || '暂不可用' }}</dd></div>
        <div><dt>截止时间</dt><dd>{{ timing === 'UNCONFIGURED' ? '尚未设置' : time(data?.dueAt) }}</dd></div>
      </dl>
      <header class="history">
        <h3>升级记录</h3><small>上海时间</small>
      </header>
      <p v-if="!records">升级记录暂不可用。</p>
      <template v-else>
        <p v-if="retry" class="retry">本轮升级待重试（已尝试 {{ retry.attempts }} 次），下次重试时间为 {{ time(retry.retryAt) }}。</p>
        <p v-else-if="timing === 'OVERDUE' && !current">本轮已超时，尚无升级记录。</p>
        <p v-else-if="!records.length">暂无升级记录。</p>
        <ol v-if="records.length">
          <li v-for="(row, index) in records" :key="index">
            <div><strong>{{ stateName(row.stage) }}</strong>
              <span v-if="current && row.current && row.stage === status" class="tag">本轮</span>
            </div>
            <span>截止 {{ time(row.dueAt) }}</span>
            <span>升级于 {{ time(row.occurredAt) }}</span>
          </li>
        </ol>
        <small v-if="records.length">记录仅表示本地升级已保存，通知送达和审计接收需另行确认。</small>
      </template>
    </section>
  </template>
</template>

<style scoped>
.escalation{display:grid;gap:12px;padding:18px 20px;border:1px solid var(--border);border-radius:12px;background:#fafbf8;min-width:0}
header,li,li div{display:flex;align-items:center;gap:10px;flex-wrap:wrap}
header{justify-content:space-between}
h3,p,dl,dd,ol{margin:0}
h3{font-size:15px;color:var(--dark)}
.tag{display:inline-block;padding:4px 9px;border-radius:8px;font-size:12px;line-height:1.5;background:#e9eee9;color:#465949}
.tag.OVERDUE,.tag.INVALID_HISTORY{background:#fce9df;color:#973810}
.tag.ON_TIME{background:#e3efe6;color:var(--green)}
dl{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(200px,100%),1fr));gap:12px}
dt,small{font-size:12px;color:#53695d}
dd{margin-top:5px;font-weight:600;font-variant-numeric:tabular-nums}
.history{padding-top:14px;border-top:1px solid var(--border)}
p,li{font-size:13px;line-height:1.7}
.retry{color:#8f4514}
ol{display:grid;gap:10px;list-style:none;padding:0}
li{background:white;border-left:3px solid #93b6a0;padding:10px 12px;gap:6px 18px}
li div{min-width:110px}
@media(max-width:560px){.escalation{padding:14px}li{align-items:flex-start;flex-direction:column}}
</style>
