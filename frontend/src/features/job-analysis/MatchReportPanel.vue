<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import type { ResumeBlock } from '../intake/intake-api'
import type { AdviceDocument, FactFollowUp } from './advice-api'
import ProfessionalAdvice from './ProfessionalAdvice.vue'
import { isFactEvidence } from './confirmed-facts-api'
import {
  createMatchApi,
  isCurrentRun,
  summarizeMatch,
  type AnalysisStage,
  type MatchEvent,
  type MatchInput,
  type MatchRequirement,
  type MatchRun,
} from './match-api'

const props = defineProps<{
  input: MatchInput
  blocks: ResumeBlock[]
  wordEnabled: boolean
  disabled: boolean
  modelConfigured?: boolean
  startRequest?: number
}>()
const emit = defineEmits<{
  stage: [stage: AnalysisStage]
  'locate-job': [requirement: MatchRequirement]
  'open-follow-up': [target: FactFollowUp]
  'advice-updated': [
    runId: string | undefined,
    document: AdviceDocument | undefined,
  ]
}>()

const api = createMatchApi()
const lifecycle = new AbortController()
const run = ref<MatchRun>()
const autoAdviceRun = ref('')
const advice = ref<AdviceDocument>()
const advicePanel = ref<InstanceType<typeof ProfessionalAdvice>>()
const events = ref<MatchEvent[]>([])
const error = ref('')
const busy = ref(false)
const starting = ref(false)
const loadFailed = ref(false)
const adviceStage = ref<AnalysisStage>('advice-pending')
const adviceStorageKey = `resume-agent:pending-advice:${props.input.caseId}`
const controlsDisabled = computed(
  () => busy.value || props.disabled || run.value?.status === 'RUNNING',
)
const report = computed(() => {
  const current = run.value
  return current?.status === 'COMPLETED' && isCurrentRun(current, props.input)
    ? current.report
    : null
})
const externalReport = computed(() => run.value?.mode === 'EXTERNAL')
watch(
  (): AnalysisStage => {
    if (loadFailed.value || run.value?.status === 'FAILED' || error.value)
      return 'match-error'
    if (starting.value || run.value?.status === 'RUNNING') return 'matching'
    if (busy.value) return 'loading'
    if (report.value) return externalReport.value ? adviceStage.value : 'ready'
    return 'idle'
  },
  (stage) => emit('stage', stage),
  { immediate: true },
)
const decisions = computed(
  () =>
    new Map(
      advice.value?.report.actions
        .filter((action) => action.resolution)
        .map((action) => [action.requirementId, action.resolution]),
    ),
)
const visibleReport = computed(() => {
  if (!report.value) return null
  return {
    items: report.value.items.map((item) => {
      const resolution = decisions.value.get(item.requirement.id)
      return resolution
        ? {
            ...item,
            status: resolution.status,
            explanation: resolution.assessment,
          }
        : item
    }),
  }
})
const summary = computed(() =>
  visibleReport.value ? summarizeMatch(visibleReport.value) : null,
)
const locations = computed(
  () => new Map(props.blocks.map((block) => [block.id, block.location])),
)
const progress = computed(
  () => events.value.at(-1)?.message || '正在读取当前材料的分析状态…',
)

const kindLabels = { HARD: '硬性要求', CORE: '核心要求', BONUS: '加分项' }
const statusLabels = {
  DIRECT: '直接匹配',
  TRANSFERABLE: '经验可迁移',
  UNKNOWN: '待确认',
  GAP: '存在缺口',
}

async function perform(
  operation: () => Promise<void>,
  fallback: string,
  loading = false,
) {
  if (busy.value || lifecycle.signal.aborted) return
  busy.value = true
  error.value = ''
  loadFailed.value = false
  try {
    await operation()
  } catch (cause) {
    if (lifecycle.signal.aborted) return
    loadFailed.value = loading && !run.value
    error.value = cause instanceof Error ? cause.message : fallback
  } finally {
    busy.value = false
  }
}

async function follow(current: MatchRun) {
  const signal = lifecycle.signal
  try {
    await api.stream(
      current,
      (event) => events.value.push(event),
      signal,
      events.value.at(-1)?.id,
    )
  } catch (cause) {
    if (signal.aborted) throw cause
    const persisted = await api.get(current.caseId, current.runId, signal)
    if (persisted.status === 'RUNNING') throw cause
    run.value = persisted
    return
  }
  run.value = await api.get(current.caseId, current.runId, signal)
}

function load() {
  return perform(
    async () => {
      const latest = await api.latest(props.input.caseId, lifecycle.signal)
      if (!latest || !isCurrentRun(latest, props.input)) return
      if (latest.status === 'RUNNING' || pendingAdvice() === latest.runId) {
        rememberAdvice(latest.runId)
      }
      run.value = latest
      if (latest.status === 'RUNNING') await follow(latest)
    },
    '无法读取岗位匹配报告，请重试。',
    true,
  )
}

async function start() {
  if (controlsDisabled.value || !props.modelConfigured) return
  starting.value = true
  await perform(async () => {
    events.value = []
    const started = await api.start(props.input, lifecycle.signal)
    if (!isCurrentRun(started, props.input)) {
      throw new Error('材料版本已变化，请刷新工作台。')
    }
    rememberAdvice(started.runId)
    run.value = started
    if (started.status === 'RUNNING') await follow(started)
  }, '无法启动岗位匹配，请重试。')
  starting.value = false
}

function pendingAdvice() {
  try {
    return sessionStorage.getItem(adviceStorageKey)
  } catch {
    return null
  }
}

function rememberAdvice(runId: string) {
  autoAdviceRun.value = runId
  try {
    sessionStorage.setItem(adviceStorageKey, runId)
  } catch {
    /* Live analysis is still available. */
  }
}

function updateAdviceStage(stage: AnalysisStage) {
  adviceStage.value = stage
  if (
    (stage === 'ready' || stage === 'advice-error') &&
    pendingAdvice() === run.value?.runId
  ) {
    try {
      sessionStorage.removeItem(adviceStorageKey)
    } catch {
      /* No stored resume hint to clear. */
    }
  }
}

function reconnect() {
  const current = run.value
  if (!current) return
  return perform(async () => {
    const persisted = await api.get(
      current.caseId,
      current.runId,
      lifecycle.signal,
    )
    run.value = persisted
    if (persisted.status === 'RUNNING') await follow(persisted)
  }, '无法重新连接分析，请重试。')
}

function updateAdvice(document: AdviceDocument) {
  advice.value = document
  emit('advice-updated', run.value?.runId, document)
}

async function confirmFollowUp(target: FactFollowUp, fact: string) {
  const current = run.value
  if (
    !current ||
    current.runId !== target.runId ||
    !report.value ||
    !advicePanel.value
  ) {
    throw new Error('匹配报告已变化，请重新选择要补充的事项。')
  }
  await advicePanel.value.confirmFact(
    target.requirementId,
    fact,
    target.revision,
  )
}

defineExpose({ confirmFollowUp })
onMounted(() => (props.startRequest ? start() : load()))
watch(
  () => props.startRequest,
  (request) => {
    if (request) void start()
  },
)
onBeforeUnmount(() => lifecycle.abort())
watch(
  () => run.value?.runId,
  () => {
    advice.value = undefined
    adviceStage.value = 'advice-pending'
    emit('advice-updated', run.value?.runId, undefined)
  },
  { flush: 'sync' },
)
</script>

<template>
  <section class="match-sheet" aria-labelledby="match-title">
    <header class="match-heading">
      <div>
        <h2 id="match-title">岗位匹配报告</h2>
        <p class="intake-muted">使用已保存的简历和岗位原文</p>
      </div>
      <button
        v-if="loadFailed"
        class="secondary-action"
        type="button"
        :disabled="busy || disabled"
        @click="load"
      >
        重新读取报告
      </button>
      <button
        v-else-if="run?.status === 'RUNNING' && error"
        class="secondary-action"
        type="button"
        :disabled="busy || disabled"
        @click="reconnect"
      >
        重新连接分析
      </button>
    </header>

    <p v-if="busy" class="intake-muted" role="status">{{ progress }}</p>
    <p v-if="error" class="intake-error" role="alert">{{ error }}</p>
    <p v-else-if="run?.status === 'FAILED'" class="intake-error" role="alert">
      {{ run.message || '本次分析失败，请重试。' }}
    </p>
    <details v-if="events.length" class="match-progress">
      <summary>查看分析进度</summary>
      <ol>
        <li v-for="event in events" :key="event.id">
          {{ event.message || event.type }}
          <code v-if="event.toolName">{{ event.toolName }}</code>
        </li>
      </ol>
    </details>

    <template v-if="visibleReport && summary">
      <ProfessionalAdvice
        v-if="externalReport && run"
        :key="run.runId"
        ref="advicePanel"
        :run="run"
        :locations="locations"
        :auto-generate="autoAdviceRun === run.runId"
        :can-generate="!!modelConfigured && !disabled"
        :can-review="!disabled && !busy"
        :word-enabled="wordEnabled"
        @locate-job="emit('locate-job', $event)"
        @open-follow-up="emit('open-follow-up', $event)"
        @updated="updateAdvice"
        @stage="updateAdviceStage"
      />
      <details class="match-basis">
        <summary>查看逐条匹配依据</summary>
        <dl class="match-summary" aria-label="匹配概览">
          <div>
            <dt>核心要求直接覆盖</dt>
            <dd>
              {{
                summary.core
                  ? `${summary.directCore} / ${summary.core}`
                  : '无核心条目'
              }}
            </dd>
          </div>
          <div>
            <dt>待确认</dt>
            <dd>{{ summary.unknown }}</dd>
          </div>
          <div>
            <dt>硬性要求待确认</dt>
            <dd>{{ summary.unknownHard }}</dd>
          </div>
          <div v-if="externalReport">
            <dt>存在缺口</dt>
            <dd>{{ summary.gap }}</dd>
          </div>
        </dl>
        <p v-if="!visibleReport.items.length" class="intake-muted">
          岗位原文中未识别出可核对的要求。
        </p>
        <ol v-else class="match-rows" aria-label="岗位要求和简历证据">
          <li
            v-for="item in visibleReport.items"
            :key="item.requirement.id"
            class="match-row"
          >
            <div class="match-requirement">
              <span class="match-kind">{{
                kindLabels[item.requirement.kind]
              }}</span>
              <button
                class="match-source"
                type="button"
                title="定位到已保存的岗位原文"
                @click="emit('locate-job', item.requirement)"
              >
                {{ item.requirement.text }}
              </button>
            </div>
            <div class="match-judgment">
              <strong class="match-status" :data-status="item.status">{{
                statusLabels[item.status]
              }}</strong>
              <p>{{ item.explanation }}</p>
              <a
                v-if="decisions.get(item.requirement.id)"
                :href="`#confirmed-${item.requirement.id}`"
              >
                查看补充事实
              </a>
              <div
                v-if="item.evidenceIds.length"
                class="match-evidence"
                aria-label="匹配依据"
              >
                <a
                  v-for="(id, index) in item.evidenceIds"
                  :key="id"
                  :href="`#evidence-${id}`"
                >
                  {{
                    isFactEvidence(id)
                      ? '长期事实'
                      : locations.get(id) || `简历证据 ${index + 1}`
                  }}
                </a>
              </div>
            </div>
          </li>
        </ol>
      </details>
    </template>
  </section>
</template>

<style scoped>
.match-basis > summary {
  color: var(--accent);
  cursor: pointer;
  font-weight: 700;
  margin-block: 1rem 0.6rem;
}

.match-sheet {
  margin-top: 22px;
  padding: clamp(16px, 3vw, 30px);
  border: 1px solid var(--line);
  border-top: 3px solid var(--accent);
  background: var(--paper);
}

.match-heading {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
}

.match-heading h2 {
  margin: 0;
  font-size: 1.25rem;
}

.match-heading p {
  margin: 4px 0 0;
}

.match-summary {
  display: flex;
  flex-wrap: wrap;
  gap: 16px clamp(20px, 5vw, 56px);
  margin: 8px 0 0;
  padding: 14px 16px;
  background: var(--accent-light);
}

.match-summary dt,
.match-kind {
  color: var(--muted);
  font-size: 0.8125rem;
}

.match-summary dd {
  margin: 3px 0 0;
  color: var(--accent);
  font-size: 1.125rem;
  font-weight: 700;
  font-variant-numeric: tabular-nums;
}

.match-rows {
  margin: 0;
  padding: 0;
  list-style: none;
}

.match-row {
  display: grid;
  grid-template-columns: minmax(0, 4fr) minmax(0, 6fr);
  gap: 12px clamp(16px, 3vw, 30px);
  padding-block: 16px;
  border-bottom: 1px solid var(--line);
  overflow-wrap: anywhere;
  line-height: 1.6;
}

.match-row:last-child {
  border-bottom: 0;
  padding-bottom: 0;
}

.match-kind {
  display: block;
  margin-bottom: 4px;
}

.match-source {
  padding: 0;
  border: 0;
  background: transparent;
  text-align: left;
  cursor: pointer;
}

.match-source,
.match-evidence a {
  color: var(--accent);
  text-decoration: underline;
  text-underline-offset: 3px;
}

.match-status {
  color: var(--accent);
  font-size: 0.875rem;
}

.match-status[data-status='DIRECT'] {
  color: var(--success);
}

.match-status[data-status='UNKNOWN'] {
  color: var(--muted);
}

.match-status[data-status='GAP'] {
  color: var(--danger);
}

.match-judgment p {
  margin: 4px 0 0;
}

.match-evidence {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 12px;
  margin-top: 6px;
  font-size: 0.875rem;
}

.match-progress {
  margin-top: 12px;
  color: var(--muted);
  font-size: 0.875rem;
}

.match-progress summary {
  width: fit-content;
  color: var(--accent);
  cursor: pointer;
}

.match-progress li {
  margin-top: 4px;
  overflow-wrap: anywhere;
}

.match-progress code {
  font-family: var(--mono);
}

@media (max-width: 680px) {
  .match-row {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
