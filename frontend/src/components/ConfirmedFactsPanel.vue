<script setup lang="ts">
import { computed, nextTick, onMounted, ref } from 'vue'
import {
  createConfirmedFactsApi,
  type ConfirmedFact,
  type FactSource,
} from '../features/job-analysis/confirmed-facts-api'

const api = createConfirmedFactsApi()
const dialog = ref<HTMLDialogElement>()
const facts = ref<ConfirmedFact[]>([])
const selected = ref('')
const citedVersion = ref('')
const editing = ref<ConfirmedFact>()
const revoking = ref<ConfirmedFact>()
const draft = ref('')
const input = ref<HTMLTextAreaElement>()
const pending = ref(false)
const loading = ref(false)
const error = ref('')
const status = ref('')
let revision = 0
const visible = computed(() =>
  selected.value
    ? facts.value.filter((fact) => fact.id === selected.value)
    : facts.value,
)

function saved(source: FactSource) {
  return facts.value.find(
    (fact) =>
      fact.source.caseId === source.caseId &&
      fact.source.runId === source.runId &&
      fact.source.requirementId === source.requirementId,
  )
}

function accept(fact: ConfirmedFact) {
  ++revision
  facts.value = [fact, ...facts.value.filter((entry) => entry.id !== fact.id)]
  return fact
}

function feedback(cause: unknown) {
  return cause instanceof Error
    ? cause.message
    : '暂时无法读取长期事实，请重试。'
}

async function refresh() {
  const token = ++revision
  loading.value = true
  try {
    const loaded = await api.list()
    if (revision === token) facts.value = loaded
  } catch (cause) {
    if (revision === token) error.value = feedback(cause)
  } finally {
    loading.value = false
  }
}

function open(evidence?: string) {
  const [, id, version] = evidence?.split(':') ?? []
  selected.value = id || ''
  citedVersion.value = version || ''
  editing.value = undefined
  revoking.value = undefined
  error.value = ''
  status.value = ''
  if (!dialog.value?.open) dialog.value?.showModal()
  void refresh()
}

async function edit(fact: ConfirmedFact) {
  revoking.value = undefined
  error.value = ''
  status.value = ''
  editing.value = fact
  draft.value = fact.text
  await nextTick()
  input.value?.focus()
}

async function change(fact: ConfirmedFact, revoke = false) {
  if (pending.value) return
  pending.value = true
  error.value = ''
  status.value = ''
  try {
    accept(
      revoke
        ? await api.revoke(fact)
        : await api.revise(fact, draft.value.trim()),
    )
    editing.value = undefined
    revoking.value = undefined
    status.value = revoke
      ? '已撤回。后续分析不再使用这条事实。'
      : '已修订。后续分析只检索新版本。'
  } catch (cause) {
    error.value = feedback(cause)
  } finally {
    pending.value = false
  }
}

defineExpose({
  open,
  saved,
  save: async (source: FactSource) => accept(await api.save(source)),
})
onMounted(refresh)
</script>

<template>
  <dialog ref="dialog" class="facts-dialog" aria-labelledby="facts-title">
    <div class="facts-header">
      <div>
        <h2 id="facts-title">{{ selected ? '长期事实来源' : '长期事实' }}</h2>
        <p>只有你明确保存的事实，才会用于后续相关岗位的分析。</p>
      </div>
      <button type="button" autofocus @click="dialog?.close()">关闭</button>
    </div>
    <div class="facts-feedback" aria-live="polite">
      <p v-if="status">{{ status }}</p>
      <p v-if="loading">正在读取事实…</p>
      <p v-if="error" class="facts-error">
        {{ error }}
        <button
          type="button"
          @click="
            open(selected ? `fact:${selected}:${citedVersion}` : undefined)
          "
        >
          重新读取
        </button>
      </p>
    </div>
    <p v-if="!visible.length && !loading && !error">
      {{
        selected
          ? '找不到这条事实。'
          : '暂无长期事实。在岗位补证中确认事实后，可以选择保存到这里。'
      }}
    </p>
    <article v-for="fact in visible" :key="fact.id" class="fact-entry">
      <div class="fact-meta">
        <span
          >{{ fact.revoked ? '已撤回' : '有效' }} · 版本
          {{ fact.version }}</span
        >
        <a :href="`?case=${encodeURIComponent(fact.source.caseId)}`"
          >打开来源对话</a
        >
      </div>
      <p
        v-if="citedVersion && citedVersion !== String(fact.version)"
        class="fact-context"
      >
        此报告引用版本
        {{ citedVersion }}。下方显示的是当前记录，旧版本不会用于新分析。
      </p>
      <p class="fact-text">{{ fact.text }}</p>
      <p class="fact-context">
        确认时对应的岗位要求 · {{ fact.requirementText }}
      </p>
      <details v-if="fact.text !== fact.sourceText">
        <summary>查看首次确认原文</summary>
        <p class="fact-text">{{ fact.sourceText }}</p>
      </details>
      <form
        v-if="editing?.id === fact.id"
        class="fact-editor"
        @submit.prevent="change(editing)"
      >
        <label :for="`edit-fact-${fact.id}`">修订已确认的事实</label>
        <textarea
          :id="`edit-fact-${fact.id}`"
          :ref="
            (element) => {
              input = element as HTMLTextAreaElement | undefined
            }
          "
          v-model="draft"
          rows="4"
          maxlength="1500"
          required
        />
        <div class="fact-actions">
          <button
            type="submit"
            :disabled="
              pending || !draft.trim() || draft.trim() === editing.text
            "
          >
            保存修订
          </button>
          <button
            type="button"
            :disabled="pending"
            @click="editing = undefined"
          >
            取消
          </button>
        </div>
      </form>
      <div v-else-if="revoking?.id === fact.id" class="fact-editor">
        <p>撤回后，已生成的报告仍保留原记录。</p>
        <div class="fact-actions">
          <button
            type="button"
            :disabled="pending"
            @click="change(revoking, true)"
          >
            确认撤回
          </button>
          <button
            type="button"
            :disabled="pending"
            @click="revoking = undefined"
          >
            取消
          </button>
        </div>
      </div>
      <div v-else-if="!fact.revoked" class="fact-actions">
        <button type="button" :disabled="pending" @click="edit(fact)">
          修订
        </button>
        <button type="button" :disabled="pending" @click="revoking = fact">
          撤回
        </button>
      </div>
    </article>
  </dialog>
</template>

<style scoped>
.facts-dialog {
  width: min(100% - 2rem, 40rem);
  max-height: min(82dvh, 46rem);
  padding: 1.4rem;
  border: 1px solid #d4dfd9;
  border-radius: 1.1rem;
  color: #20382d;
  background: #f9fbf9;
  box-shadow: 0 1rem 4rem #152e2340;
}
.facts-dialog::backdrop {
  background: #172a22a6;
}
.facts-header,
.fact-meta,
.fact-actions {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  align-items: center;
  gap: 0.65rem;
}
.facts-header h2,
.facts-dialog p {
  margin: 0;
}
.facts-header p,
.facts-feedback,
.fact-context,
.fact-meta {
  color: #4b6557;
  font-size: 0.88rem;
}
.facts-feedback:not(:empty) {
  margin-block: 0.6rem;
}
.facts-error {
  color: #992e2e;
}
.fact-entry {
  display: grid;
  gap: 0.7rem;
  margin-block-start: 0.9rem;
  padding: 0.95rem;
  border: 1px solid #dce6df;
  border-radius: 0.75rem;
  background: white;
}
.fact-text,
.fact-context {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
.fact-actions {
  justify-content: flex-start;
}
.fact-editor {
  display: grid;
  gap: 0.5rem;
}
.fact-editor textarea {
  width: 100%;
  min-width: 0;
}
.facts-dialog button {
  min-height: 2.25rem;
  padding-inline: 0.65rem;
  border: 1px solid #ccdcd3;
  border-radius: 0.5rem;
  background: #eef4ef;
  color: #214b36;
  cursor: pointer;
}
.facts-dialog button:disabled {
  opacity: 0.58;
  cursor: default;
}
.facts-dialog a {
  color: #236246;
}
</style>
