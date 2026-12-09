<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import type { MatchRun } from './match-api'
import {
  createWordVersionApi,
  wordFilePath,
  type WordSelection,
  type WordVersion,
} from './word-version-api'

const props = defineProps<{
  run: MatchRun
  choices: Array<{ title: string; selection: WordSelection }>
  disabled: boolean
}>()

const api = createWordVersionApi()
const lifecycle = new AbortController()
const chosen = ref<string[]>([])
const versions = ref<WordVersion[]>([])
const visibleVersionId = ref('')
const generating = ref(false)
const loading = ref(false)
const loadError = ref('')
const exportError = ref('')
const notice = ref('')

function key(selection: WordSelection) {
  return JSON.stringify(selection)
}

const selectedEdits = computed(() =>
  props.choices
    .filter(({ selection }) => chosen.value.includes(key(selection)))
    .map(({ selection }) => selection),
)

async function loadVersions() {
  loading.value = true
  loadError.value = ''
  try {
    versions.value = await api.list(props.run.caseId, lifecycle.signal)
  } catch (cause) {
    if (!lifecycle.signal.aborted) {
      loadError.value =
        cause instanceof Error ? cause.message : '无法读取 Word 副本。'
    }
  } finally {
    loading.value = false
  }
}

async function generate() {
  if (
    props.disabled ||
    loading.value ||
    generating.value ||
    !selectedEdits.value.length
  )
    return
  const selected = [...selectedEdits.value]
  generating.value = true
  exportError.value = ''
  notice.value = ''
  try {
    const membership = selected.map(key).sort()
    const fingerprint = new TextEncoder().encode(JSON.stringify(membership))
    const bytes = await crypto.subtle.digest('SHA-256', fingerprint)
    const idempotencyKey = Array.from(new Uint8Array(bytes), (byte) =>
      byte.toString(16).padStart(2, '0'),
    ).join('')
    const version = await api.apply(
      props.run.caseId,
      {
        baseVersionId: props.run.resumeVersionId,
        jobSnapshotId: props.run.jobSnapshotId,
        selectedEdits: selected,
        idempotencyKey,
      },
      lifecycle.signal,
    )
    if (!versions.value.some(({ id }) => id === version.id)) {
      versions.value = [version, ...versions.value]
    }
    visibleVersionId.value = version.id
    notice.value = 'Word 副本已就绪。'
  } catch (cause) {
    if (!lifecycle.signal.aborted) {
      exportError.value =
        cause instanceof Error ? cause.message : '生成 Word 副本失败，请重试。'
    }
  } finally {
    generating.value = false
  }
}

onMounted(loadVersions)
onBeforeUnmount(() => lifecycle.abort())
</script>

<template>
  <section class="word-versions" aria-label="Word 副本">
    <h4>Word 副本</h4>
    <form v-if="choices.length" class="word-form" @submit.prevent="generate">
      <fieldset :disabled="disabled || generating">
        <legend>选择要写入 Word 的已采纳改写</legend>
        <label v-for="{ title, selection } in choices" :key="key(selection)">
          <input v-model="chosen" type="checkbox" :value="key(selection)" />
          <span>{{ title }}</span>
        </label>
      </fieldset>
      <button
        type="submit"
        class="secondary-action"
        :disabled="disabled || loading || generating || !selectedEdits.length"
      >
        {{ generating ? '正在生成…' : '生成 Word 副本' }}
      </button>
    </form>
    <p v-else class="intake-muted">
      采纳带有简历原句的改写后，可以生成 Word 副本。
    </p>
    <p v-if="exportError" class="intake-error" role="alert">
      {{ exportError }}
    </p>
    <p v-if="notice" class="intake-muted" role="status">{{ notice }}</p>
    <div v-if="loadError">
      <p class="intake-error" role="alert">{{ loadError }}</p>
      <button
        type="button"
        class="secondary-action"
        :disabled="loading || generating"
        @click="loadVersions"
      >
        重新读取 Word 副本
      </button>
    </div>
    <ul v-if="versions.length" class="word-version-list">
      <li v-for="version in versions" :key="version.id">
        <details :open="version.id === visibleVersionId">
          <summary>
            {{ version.fileName }} · {{ version.changes.length }} 处改写
            <time :datetime="version.createdAt">{{
              new Date(version.createdAt).toLocaleString('zh-CN')
            }}</time>
          </summary>
          <a
            class="word-download"
            :href="wordFilePath(run.caseId, version.id)"
            download
            >下载 Word</a
          >
          <section
            v-for="change in version.changes"
            :key="key(change.selection)"
            class="word-change"
          >
            <h5>{{ change.title }}</h5>
            <dl>
              <div>
                <dt>原句</dt>
                <dd>{{ change.before }}</dd>
              </div>
              <div>
                <dt>最终稿</dt>
                <dd>{{ change.after }}</dd>
              </div>
            </dl>
          </section>
        </details>
      </li>
    </ul>
  </section>
</template>

<style scoped>
.word-versions {
  display: grid;
  gap: 0.75rem;
  padding-block: 1rem;
  border-block: 1px solid var(--line, #dce3e0);
}
.word-versions h4,
.word-versions h5,
.word-versions p {
  margin: 0;
}
.word-form {
  display: grid;
  gap: 0.65rem;
  justify-items: start;
}
.word-form fieldset {
  min-inline-size: 0;
  margin: 0;
  padding: 0;
  border: 0;
}
.word-form legend {
  padding: 0 0 0.35rem;
  font-size: 0.875rem;
}
.word-form label {
  display: flex;
  align-items: baseline;
  gap: 0.5rem;
  padding-block: 0.25rem;
  overflow-wrap: anywhere;
}
.word-version-list {
  display: grid;
  gap: 0.75rem;
  margin: 0;
  padding: 0;
  list-style: none;
}
.word-version-list summary {
  cursor: pointer;
  overflow-wrap: anywhere;
}
.word-version-list time {
  margin-inline-start: 0.5rem;
  font-size: 0.8rem;
}
.word-download {
  display: inline-block;
  margin-block: 0.5rem;
}
.word-change {
  padding-block: 0.55rem;
}
.word-change dl {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 0.75rem;
  margin: 0.35rem 0 0;
}
.word-change dl > div {
  min-inline-size: 0;
}
.word-change dt {
  font-weight: 600;
}
.word-change dd {
  margin: 0.25rem 0 0;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
@media (max-width: 600px) {
  .word-change dl {
    grid-template-columns: 1fr;
  }
}
</style>
