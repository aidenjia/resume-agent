<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import {
  createAdviceApi,
  factFollowUp,
  factStatusLabels,
  rewriteDraft,
  type AdviceAction,
  type AdviceDocument,
  type AdviceReview,
  type FactFollowUp,
  type ReviewChange,
} from './advice-api'
import { IntakeError } from '../intake/intake-api'
import { isFactEvidence } from './confirmed-facts-api'
import type { AnalysisStage, MatchRequirement, MatchRun } from './match-api'
import DraftReview from './DraftReview.vue'
import WordVersionPanel from './WordVersionPanel.vue'

const props = defineProps<{
  run: MatchRun
  locations: Map<string, string>
  autoGenerate: boolean
  canGenerate: boolean
  canReview: boolean
  wordEnabled: boolean
}>()
const emit = defineEmits<{
  'locate-job': [requirement: MatchRequirement]
  'open-follow-up': [target: FactFollowUp]
  updated: [document: AdviceDocument]
  stage: [stage: AnalysisStage]
}>()
const api = createAdviceApi()
const lifecycle = new AbortController()
const document = ref<AdviceDocument>()
const pending = ref('')
const error = ref('')
const adviceLoaded = ref(false)
const reviews = ref<AdviceReview[] | null>(null)
const reviewError = ref('')
const reviewSaving = ref(false)
const answers = ref<Record<string, string>>({})
watch(
  (): AnalysisStage => {
    if (pending.value === 'generate') return 'advising'
    if (error.value && !document.value) return 'advice-error'
    if (document.value) return 'ready'
    if (pending.value === 'load') return 'advising'
    return 'advice-pending'
  },
  (stage) => emit('stage', stage),
  { immediate: true },
)

watch(
  () => adviceLoaded.value && props.autoGenerate && props.canGenerate,
  (shouldGenerate) => {
    if (
      shouldGenerate &&
      !document.value &&
      !error.value &&
      !lifecycle.signal.aborted
    ) {
      void generate()
    }
  },
)
const wordChoices = computed(() => {
  const current = document.value
  if (!current || !reviews.value) return []
  return current.report.actions.flatMap((action) => {
    const review = reviewFor(action)
    if (
      !action.source?.quote ||
      isFactEvidence(action.source.blockId) ||
      review?.decision !== 'ACCEPTED'
    )
      return []
    return [
      {
        title: action.title,
        selection: {
          runId: props.run.runId,
          requirementId: action.requirementId,
          kind: action.kind,
          adviceRevision: current.revision,
          reviewVersion: review.version,
        },
      },
    ]
  })
})
const requirements = computed(
  () =>
    new Map(
      props.run.report?.items.map(({ requirement }) => [
        requirement.id,
        requirement,
      ]),
    ),
)
const actionTitles = {
  REWRITE: '直接改写',
  CONFIRM: '补充证据',
  GAP: '明确差距',
}
const requirementKinds = { HARD: '硬性要求', CORE: '核心职责', BONUS: '加分项' }
function locate(id: string) {
  const requirement = requirements.value.get(id)
  if (requirement) emit('locate-job', requirement)
}

async function update(value: AdviceDocument) {
  document.value = value
  emit('updated', value)
  if (value.report.actions.some(rewriteDraft)) await loadReviews()
}

async function generate() {
  if (pending.value || !props.canGenerate) return
  pending.value = 'generate'
  error.value = ''
  try {
    await update(await api.generate(props.run, lifecycle.signal))
  } catch (cause) {
    if (!lifecycle.signal.aborted)
      error.value =
        cause instanceof Error ? cause.message : '建议生成失败，请重试。'
  } finally {
    pending.value = ''
  }
}

async function load() {
  pending.value = 'load'
  error.value = ''
  try {
    const saved = await api.get(props.run, lifecycle.signal)
    if (saved) await update(saved)
  } catch (cause) {
    if (!lifecycle.signal.aborted)
      error.value =
        cause instanceof Error ? cause.message : '无法读取投递建议。'
  } finally {
    pending.value = ''
  }
  adviceLoaded.value = true
}

function openFollowUp(id: string) {
  if (
    pending.value ||
    reviewSaving.value ||
    !document.value ||
    !props.canGenerate
  )
    return
  const target = factFollowUp(props.run.runId, document.value, id)
  if (target) emit('open-follow-up', target)
}

async function confirmFact(id: string, fact: string, revision: number) {
  if (
    pending.value ||
    reviewSaving.value ||
    !document.value ||
    lifecycle.signal.aborted
  ) {
    throw new Error('投递建议暂时不可更新，请稍后重试。')
  }
  pending.value = id
  error.value = ''
  try {
    await update(
      await api.confirm(props.run, id, fact, revision, lifecycle.signal),
    )
    delete answers.value[id]
  } catch (cause) {
    if (
      cause instanceof IntakeError &&
      cause.status === 409 &&
      !lifecycle.signal.aborted
    ) {
      // Refresh the report without discarding the user's draft or confirming against a new revision.
      const latest = await api
        .get(props.run, lifecycle.signal)
        .catch(() => undefined)
      if (latest) await update(latest)
    }
    throw cause
  } finally {
    pending.value = ''
  }
}

async function confirm(action: AdviceAction) {
  const id = action.requirementId
  const fact = answers.value[id]?.trim()
  if (pending.value || !fact || !document.value) return
  try {
    await confirmFact(id, fact, document.value.revision)
  } catch (cause) {
    if (!lifecycle.signal.aborted)
      error.value =
        cause instanceof Error ? cause.message : '更新建议失败，请重试。'
  }
}

function reviewFor(action: AdviceAction) {
  return reviews.value?.find(
    (review) =>
      review.requirementId === action.requirementId &&
      review.kind === action.kind,
  )
}

async function loadReviews() {
  reviews.value = null
  reviewError.value = ''
  try {
    reviews.value = await api.reviews(props.run, lifecycle.signal)
  } catch (cause) {
    if (!lifecycle.signal.aborted) {
      reviewError.value =
        cause instanceof Error ? cause.message : '无法读取审阅结果。'
    }
  }
}

async function saveReview(action: AdviceAction, change: ReviewChange) {
  if (
    !props.canReview ||
    pending.value ||
    reviewSaving.value ||
    !reviews.value
  ) {
    throw new Error('审阅暂不可保存，请稍后重试。')
  }
  reviewSaving.value = true
  try {
    const saved = await api.saveReview(
      props.run,
      action,
      change,
      lifecycle.signal,
    )
    reviews.value = [
      ...reviews.value.filter(
        (review) =>
          review.requirementId !== saved.requirementId ||
          review.kind !== saved.kind,
      ),
      saved,
    ]
  } catch (cause) {
    if (
      cause instanceof IntakeError &&
      cause.status === 409 &&
      !lifecycle.signal.aborted
    ) {
      const latest = await api
        .get(props.run, lifecycle.signal)
        .catch(() => undefined)
      if (latest) {
        await update(latest)
        throw new Error('建议或审阅结果已更新，请核对最新内容后再保存。')
      }
    }
    throw cause
  } finally {
    reviewSaving.value = false
  }
}

defineExpose({ confirmFact })
onMounted(load)
onBeforeUnmount(() => lifecycle.abort())
</script>

<template>
  <section class="professional-advice" aria-labelledby="advice-title">
    <h3 id="advice-title">投递建议</h3>
    <p
      v-if="pending === 'load' || pending === 'generate'"
      class="intake-muted"
      role="status"
    >
      {{
        pending === 'load'
          ? '正在读取投递建议…'
          : '正在根据岗位和简历证据生成投递建议…'
      }}
    </p>
    <p v-if="error" class="intake-error" role="alert">{{ error }}</p>
    <button
      v-if="!document && !pending && canGenerate"
      class="secondary-action"
      type="button"
      @click="generate"
    >
      {{ error ? '重试生成建议' : '生成投递建议' }}
    </button>
    <template v-if="document">
      <p class="recommendation">
        <strong
          v-if="document.report.actions.some((action) => action.resolution)"
        >
          初次评估
        </strong>
        {{ document.report.summary }}
      </p>
      <p
        v-if="!document.report.actions.some(rewriteDraft)"
        class="intake-muted"
      >
        本轮暂无可直接采用的改写。可查看已生成的建议，并回答需要确认的问题。
      </p>
      <div v-if="document.report.actions.length" class="advice-actions">
        <h4>优先修改</h4>
        <div v-if="reviewError" class="intake-feedback">
          <p class="intake-error" role="alert">{{ reviewError }}</p>
          <button type="button" class="secondary-action" @click="loadReviews">
            重新读取审阅结果
          </button>
        </div>
        <ol class="action-list">
          <li
            v-for="action in document.report.actions"
            :key="`${action.requirementId}-${action.kind}`"
          >
            <header class="action-heading">
              <span class="action-kind" :data-kind="action.kind">{{
                action.kind === 'REWRITE' && !action.draft
                  ? '调整表达'
                  : actionTitles[action.kind]
              }}</span>
              <h5>{{ action.title }}</h5>
            </header>
            <p class="target">{{ action.target }}</p>
            <p>{{ action.reason }}</p>
            <div class="advice-links">
              <button type="button" @click="locate(action.requirementId)">
                查看岗位依据
              </button>
              <a
                v-if="action.source"
                :href="`#evidence-${action.source.blockId}`"
                :data-evidence-quote="action.source.quote"
              >
                {{
                  isFactEvidence(action.source.blockId)
                    ? '长期事实'
                    : locations.get(action.source.blockId) || '简历依据'
                }}
              </a>
            </div>
            <blockquote
              v-if="action.source && !rewriteDraft(action)"
              class="source-quote"
            >
              {{ action.source.quote }}
            </blockquote>
            <div
              v-if="action.resolution"
              :id="`confirmed-${action.requirementId}`"
              class="confirmed-fact"
            >
              <strong
                >补充事实 ·
                {{ factStatusLabels[action.resolution.status] }}</strong
              >
              <p>{{ action.resolution.fact }}</p>
              <p>{{ action.resolution.assessment }}</p>
            </div>
            <form
              v-else-if="action.question"
              class="follow-up"
              @submit.prevent="confirm(action)"
            >
              <label :for="`fact-${action.requirementId}`">{{
                action.question
              }}</label>
              <textarea
                :id="`fact-${action.requirementId}`"
                v-model="answers[action.requirementId]"
                rows="2"
                maxlength="1500"
                required
                placeholder="填写你能确认的真实经历"
              ></textarea>
              <small class="intake-muted"
                >确认后的事实经基础脱敏，用于更新这条建议。</small
              >
              <button
                type="button"
                class="secondary-action"
                :disabled="!canGenerate || Boolean(pending) || reviewSaving"
                @click="openFollowUp(action.requirementId)"
              >
                在对话中回答
              </button>
              <button
                type="submit"
                class="secondary-action"
                :disabled="
                  !canGenerate ||
                  !!pending ||
                  reviewSaving ||
                  !answers[action.requirementId]?.trim()
                "
              >
                {{
                  pending === action.requirementId
                    ? '正在更新…'
                    : '确认事实并更新'
                }}
              </button>
            </form>
            <DraftReview
              v-if="rewriteDraft(action)"
              :key="JSON.stringify(action)"
              :action="action"
              :revision="document.revision"
              :review="reviewFor(action)"
              :can-review="
                canReview && Boolean(reviews) && !pending && !reviewSaving
              "
              :save="(change) => saveReview(action, change)"
            />
          </li>
        </ol>
      </div>
      <WordVersionPanel
        v-if="wordEnabled"
        :run="run"
        :choices="wordChoices"
        :disabled="!canReview || Boolean(pending) || reviewSaving"
      />
      <div class="advice-overview">
        <section aria-label="岗位画像">
          <h4>岗位画像</h4>
          <ul>
            <li
              v-for="entry in document.report.focus"
              :key="entry.requirementId"
            >
              <button
                v-if="requirements.get(entry.requirementId)"
                class="focus-link"
                type="button"
                @click="locate(entry.requirementId)"
              >
                {{
                  requirementKinds[requirements.get(entry.requirementId)!.kind]
                }}
                · 查看原文
              </button>
              <p>{{ entry.insight }}</p>
            </li>
          </ul>
        </section>
        <section aria-label="匹配优势">
          <h4>匹配优势</h4>
          <p v-if="!document.report.strengths.length" class="intake-muted">
            当前材料还缺少可核对的优势证据。
          </p>
          <ul v-else>
            <li
              v-for="strength in document.report.strengths"
              :key="strength.requirementId"
            >
              <h5>{{ strength.title }}</h5>
              <p>{{ strength.detail }}</p>
              <p class="target">{{ strength.placement }}</p>
              <div class="advice-links">
                <button type="button" @click="locate(strength.requirementId)">
                  查看岗位依据
                </button>
                <a
                  :href="`#evidence-${strength.source.blockId}`"
                  :data-evidence-quote="strength.source.quote"
                >
                  {{
                    isFactEvidence(strength.source.blockId)
                      ? '长期事实'
                      : locations.get(strength.source.blockId) || '简历依据'
                  }}
                </a>
              </div>
            </li>
          </ul>
        </section>
      </div>
    </template>
  </section>
</template>

<style scoped>
.professional-advice {
  margin-block: 1.4rem;
  border-top: 1px solid var(--line);
  padding-top: 1.2rem;
  color: var(--ink);
  overflow-wrap: anywhere;
}
.professional-advice h3,
.professional-advice h4,
.professional-advice h5 {
  margin: 0;
}
.professional-advice h3 {
  font-size: 1.35rem;
}
.professional-advice h5 {
  font-size: 1rem;
}
.professional-advice .recommendation {
  margin: 0.75rem 0 1.25rem;
  padding: 0.75rem 1rem;
  border-left: 3px solid var(--accent);
  background: var(--accent-light);
  line-height: 1.65;
}
.recommendation strong {
  display: block;
  font-size: 0.78rem;
  color: var(--accent);
}
.action-list,
.advice-overview ul {
  display: grid;
  margin: 0;
  padding: 0;
  list-style: none;
}
.action-list > li,
.advice-overview li {
  padding: 0.8rem 0;
  border-bottom: 1px solid var(--line);
  min-width: 0;
}
.professional-advice p {
  margin-block: 0.35rem;
}
.action-heading,
.advice-links {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 0.55rem;
}
.action-kind {
  font-size: 0.78rem;
  font-weight: 700;
  color: var(--accent);
}
.action-kind[data-kind='GAP'] {
  color: var(--danger);
}
.action-kind[data-kind='CONFIRM'] {
  color: #765100;
}
.target,
.source-quote {
  font-size: 0.88rem;
  color: var(--muted);
}
.advice-links button,
.focus-link,
.advice-links a {
  color: var(--accent);
  font: inherit;
  font-size: 0.86rem;
  text-decoration: underline;
}
.advice-links button,
.focus-link {
  padding: 0;
  border: 0;
  background: transparent;
  cursor: pointer;
}
.source-quote {
  margin: 0.4rem 0;
  padding-left: 0.65rem;
  border-left: 2px solid var(--line);
}
.confirmed-fact,
.follow-up {
  margin-top: 0.7rem;
  padding: 0.65rem 0.8rem;
  background: var(--canvas);
}
.confirmed-fact p {
  white-space: pre-wrap;
}
.follow-up {
  display: grid;
  gap: 0.45rem;
  justify-items: start;
}
.follow-up textarea {
  width: 100%;
}
.advice-overview {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 1.1rem 1.5rem;
  margin-top: 1.25rem;
}
@media (max-width: 650px) {
  .advice-overview {
    grid-template-columns: 1fr;
  }
}
</style>
