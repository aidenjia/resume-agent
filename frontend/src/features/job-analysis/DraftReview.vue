<script setup lang="ts">
import { computed, nextTick, ref } from 'vue'
import {
  rewriteDraft,
  type AdviceAction,
  type AdviceReview,
  type ReviewChange,
  type ReviewDecision,
} from './advice-api'
import { isFactEvidence } from './confirmed-facts-api'

const props = defineProps<{
  action: AdviceAction
  revision: number
  review?: AdviceReview
  canReview: boolean
  save: (change: ReviewChange) => Promise<void>
}>()
const suggestion = computed(() => rewriteDraft(props.action))
const evidence = computed(
  () => props.action.source?.quote || props.action.resolution?.fact,
)
const finalText = computed(() =>
  props.review?.decision === 'ACCEPTED' ? props.review.text : null,
)
const edit = ref('')
const editing = ref(false)
const editBasis = ref<{ adviceRevision: number; reviewVersion: number }>()
const currentBasis = computed(() => ({
  adviceRevision: props.revision,
  reviewVersion: props.review?.version ?? 0,
}))
const basisChanged = computed(
  () =>
    editing.value &&
    (editBasis.value?.adviceRevision !== currentBasis.value.adviceRevision ||
      editBasis.value?.reviewVersion !== currentBasis.value.reviewVersion),
)
const pending = ref(false)
const feedback = ref('')
const error = ref('')
const input = ref<HTMLTextAreaElement>()
const heading = ref<HTMLElement>()
const inputId = computed(
  () => 'review-' + props.action.requirementId + '-' + props.action.kind,
)

async function startEditing() {
  error.value = ''
  feedback.value = ''
  edit.value = finalText.value ?? suggestion.value
  editBasis.value = currentBasis.value
  editing.value = true
  await nextTick()
  input.value?.focus()
}

async function cancelEditing() {
  editing.value = false
  error.value = ''
  await nextTick()
  heading.value?.focus()
}

function reviewLatest() {
  editBasis.value = currentBasis.value
  error.value = ''
  input.value?.focus()
}

async function decide(decision: ReviewDecision, value: string | null) {
  if (!props.canReview || pending.value || basisChanged.value) return
  const text = value?.trim() || null
  if (decision === 'ACCEPTED' && (!text || text.length > 3000)) {
    error.value = '请输入 1 至 3000 字的最终稿。'
    return
  }
  pending.value = true
  error.value = ''
  feedback.value = ''
  try {
    await props.save({
      decision,
      text,
      ...(editing.value
        ? (editBasis.value ?? currentBasis.value)
        : currentBasis.value),
    })
    editing.value = false
    feedback.value =
      decision === 'ACCEPTED' ? '已保存最终稿。' : '已跳过这条建议。'
    await nextTick()
    heading.value?.focus()
  } catch (cause) {
    error.value =
      cause instanceof Error ? cause.message : '保存审阅失败，请重试。'
  } finally {
    pending.value = false
  }
}

async function copyFinal() {
  if (!finalText.value) return
  error.value = ''
  feedback.value = ''
  try {
    await navigator.clipboard.writeText(finalText.value)
    feedback.value = '已复制最终稿。'
  } catch {
    error.value = '复制失败，可选中最终稿手动复制。'
  }
}
</script>

<template>
  <section class="draft-review" :aria-labelledby="inputId + '-title'">
    <h6 :id="inputId + '-title'" ref="heading" tabindex="-1">审阅改写</h6>
    <div
      class="draft-review__compare"
      :class="{ 'draft-review__compare--with-source': evidence }"
    >
      <div v-if="evidence" class="draft-review__source">
        <strong>{{
          isFactEvidence(action.source?.blockId)
            ? '长期事实'
            : action.source?.quote
              ? '简历原句'
              : '已确认事实'
        }}</strong>
        <p>{{ evidence }}</p>
      </div>
      <div>
        <strong>建议稿</strong>
        <p>{{ suggestion }}</p>
      </div>
    </div>

    <div v-if="finalText" class="draft-review__final">
      <strong>已采纳 · 最终稿</strong>
      <p>{{ finalText }}</p>
    </div>
    <p v-else-if="review?.decision === 'SKIPPED'" class="draft-review__state">
      已跳过
    </p>
    <form
      v-if="editing"
      class="draft-review__edit"
      @submit.prevent="decide('ACCEPTED', edit)"
    >
      <label :for="inputId">编辑最终稿</label>
      <textarea
        :id="inputId"
        ref="input"
        v-model="edit"
        rows="3"
        maxlength="3000"
        :readonly="pending"
        required
      ></textarea>
      <div class="draft-review__actions">
        <button
          v-if="basisChanged"
          class="secondary-action"
          type="button"
          :disabled="!canReview || pending"
          @click="reviewLatest"
        >
          基于最新结果继续编辑
        </button>
        <button
          class="primary-action"
          type="submit"
          :disabled="!canReview || pending || basisChanged || !edit.trim()"
        >
          保存并采纳
        </button>
        <button
          class="secondary-action"
          type="button"
          :disabled="pending"
          @click="cancelEditing"
        >
          取消编辑
        </button>
      </div>
    </form>
    <template v-else>
      <div class="draft-review__actions">
        <button
          v-if="finalText"
          class="primary-action"
          type="button"
          :disabled="pending"
          @click="copyFinal"
        >
          复制改写
        </button>
        <button
          v-else
          class="primary-action"
          type="button"
          :disabled="!canReview || pending"
          @click="decide('ACCEPTED', suggestion)"
        >
          采纳建议
        </button>
        <button
          class="secondary-action"
          type="button"
          :disabled="!canReview || pending"
          @click="startEditing"
        >
          {{ finalText ? '编辑最终稿' : '编辑后采纳' }}
        </button>
        <button
          v-if="review?.decision !== 'SKIPPED'"
          class="secondary-action"
          type="button"
          :disabled="!canReview || pending"
          @click="decide('SKIPPED', null)"
        >
          跳过
        </button>
      </div>
    </template>
    <p v-if="error" class="intake-error draft-review__feedback" role="alert">
      {{ error }}
    </p>
    <p
      v-else-if="pending || feedback"
      class="intake-muted draft-review__feedback"
      role="status"
    >
      {{ pending ? '正在保存审阅结果…' : feedback }}
    </p>
  </section>
</template>

<style scoped>
.draft-review {
  margin-top: 12px;
  padding: 12px;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: var(--paper);
}

.draft-review h6 {
  width: fit-content;
  margin: 0 0 9px;
  font-size: 0.95rem;
}

.draft-review__compare {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  overflow: hidden;
  margin-bottom: 10px;
  border: 1px solid var(--line);
  border-radius: 6px;
}

.draft-review__compare--with-source {
  grid-template-columns: repeat(2, minmax(0, 1fr));
}

.draft-review__compare > div,
.draft-review__final {
  padding: 9px 11px;
  overflow-wrap: anywhere;
}

.draft-review__source {
  border-right: 1px solid var(--line);
  background: var(--canvas);
}

.draft-review__compare p,
.draft-review__final p {
  margin: 4px 0 0;
  white-space: pre-wrap;
  line-height: 1.55;
}

.draft-review__final {
  margin-bottom: 10px;
  border-left: 3px solid var(--accent);
  background: var(--accent-light);
}

.draft-review__state {
  margin: 0 0 8px;
  color: var(--muted);
}

.draft-review__edit {
  display: grid;
  gap: 7px;
}

.draft-review__edit textarea {
  width: 100%;
  resize: vertical;
  padding: 7px 9px;
  border: 1px solid var(--line);
  border-radius: 6px;
}

.draft-review__actions {
  display: flex;
  flex-wrap: wrap;
  gap: 7px;
}

.draft-review__actions button {
  margin: 0;
}

.draft-review__feedback {
  margin: 8px 0 0;
}

@media (max-width: 560px) {
  .draft-review__compare--with-source {
    grid-template-columns: minmax(0, 1fr);
  }

  .draft-review__source {
    border-right: 0;
    border-bottom: 1px solid var(--line);
  }
}
</style>
