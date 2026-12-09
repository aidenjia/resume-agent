<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import {
  createIntakeApi,
  resumeFilePath,
  type IntakeCase,
  type ResumeBlock,
} from '../features/intake/intake-api'
import type { MatchRequirement } from '../features/job-analysis/match-api'
import EvidencePanel from './EvidencePanel.vue'

type View = 'file' | 'text' | 'job'
const props = defineProps<{
  view: View
  workbench: IntakeCase
  localPdf?: string
  localName?: string
  blocks: ResumeBlock[]
  blocksError: string
  evidence?: { id: string; quote?: string }
  jobSelection: MatchRequirement | null
}>()
const emit = defineEmits<{ select: [view: View]; close: []; retryBlocks: [] }>()
const api = createIntakeApi()
const heading = ref<HTMLElement>()
const jobMark = ref<HTMLElement>()
const downloadedPdf = ref('')
const loading = ref(false)
const previewError = ref('')
let previewRequest: AbortController | undefined

const documentId = computed(() => props.workbench.resume?.id)
const name = computed(
  () => props.localName || props.workbench.resume?.fileName || '',
)
const activeBlock = computed(() =>
  props.blocks.find(({ id }) => id === props.evidence?.id),
)
const pageNumber = computed(
  () => activeBlock.value?.location.match(/[0-9]+/)?.[0] ?? '1',
)
const iframeSource = computed(() => {
  if (props.localPdf) return props.localPdf + '#page=1'
  return downloadedPdf.value
    ? downloadedPdf.value + '#page=' + pageNumber.value
    : ''
})
const canDownload = computed(() => Boolean(documentId.value && !props.localPdf))

function clearPreview() {
  previewRequest?.abort()
  previewRequest = undefined
  if (downloadedPdf.value) URL.revokeObjectURL(downloadedPdf.value)
  downloadedPdf.value = ''
  loading.value = false
  previewError.value = ''
}

async function loadPreview() {
  const id = documentId.value
  if (!id || props.localPdf || downloadedPdf.value || loading.value) return
  previewError.value = ''
  const request = new AbortController()
  previewRequest = request
  loading.value = true
  try {
    const content = await api.previewResume(
      props.workbench.id,
      id,
      request.signal,
    )
    if (!request.signal.aborted)
      downloadedPdf.value = URL.createObjectURL(content)
  } catch (cause) {
    if (!request.signal.aborted) {
      previewError.value =
        cause instanceof Error ? cause.message : '暂时无法打开版式预览。'
    }
  } finally {
    if (previewRequest === request) {
      loading.value = false
      previewRequest = undefined
    }
  }
}

watch(documentId, clearPreview)
watch(
  () => [props.view, props.localPdf, documentId.value],
  () => {
    if (props.view === 'file' && !props.localPdf && !previewError.value)
      void loadPreview()
  },
  { immediate: true },
)

function focus() {
  if (props.view === 'job' && jobMark.value) {
    jobMark.value.focus({ preventScroll: true })
    jobMark.value.scrollIntoView({ block: 'center' })
  } else {
    heading.value?.focus({ preventScroll: true })
  }
}

defineExpose({ focus })
onBeforeUnmount(clearPreview)
</script>

<template>
  <aside
    class="material-preview"
    aria-label="材料预览"
    @keydown.esc.stop="emit('close')"
  >
    <header class="preview-header">
      <div>
        <h2 ref="heading" tabindex="-1">材料预览</h2>
        <p v-if="name && view !== 'job'">{{ name }}</p>
      </div>
      <button
        type="button"
        class="secondary-action preview-close"
        aria-label="关闭材料预览"
        @click="emit('close')"
      >
        关闭
      </button>
    </header>
    <nav class="preview-tabs" aria-label="预览内容">
      <button
        v-if="documentId || localPdf"
        type="button"
        :aria-pressed="view === 'file'"
        @click="emit('select', 'file')"
      >
        文件预览
      </button>
      <button
        v-if="documentId"
        type="button"
        :aria-pressed="view === 'text'"
        @click="emit('select', 'text')"
      >
        识别文本
      </button>
      <button
        v-if="workbench.job"
        type="button"
        :aria-pressed="view === 'job'"
        @click="emit('select', 'job')"
      >
        岗位原文
      </button>
    </nav>
    <div v-if="view === 'file'" class="preview-file">
      <div v-if="activeBlock && !localPdf" class="preview-source">
        <strong>简历依据 · {{ activeBlock.location }}</strong>
        <blockquote v-if="evidence?.quote">{{ evidence.quote }}</blockquote>
        <button
          v-else
          class="secondary-action"
          type="button"
          @click="emit('select', 'text')"
        >
          查看该页识别文本
        </button>
      </div>
      <iframe
        v-if="iframeSource"
        :key="iframeSource"
        :src="iframeSource"
        :title="name + '版式预览'"
      ></iframe>
      <p v-else-if="loading" class="preview-message intake-muted" role="status">
        正在加载版式预览…
      </p>
      <div v-else-if="previewError" class="preview-message">
        <p class="intake-error" role="alert">{{ previewError }}</p>
        <button class="secondary-action" type="button" @click="loadPreview">
          重试预览
        </button>
      </div>
      <div v-if="canDownload" class="preview-footer">
        <a :href="resumeFilePath(workbench.id, documentId!)" download
          >下载简历原件</a
        >
      </div>
    </div>
    <div v-else-if="view === 'text'" class="preview-text">
      <ul
        v-if="workbench.resume?.coverageWarnings.length"
        class="resume-warnings"
      >
        <li v-for="warning in workbench.resume.coverageWarnings" :key="warning">
          {{ warning }}
        </li>
      </ul>
      <div v-if="blocksError">
        <p class="intake-error" role="alert">{{ blocksError }}</p>
        <button
          class="secondary-action"
          type="button"
          @click="emit('retryBlocks')"
        >
          重试读取
        </button>
      </div>
      <template v-else>
        <div v-if="activeBlock" class="preview-source">
          <strong>{{ activeBlock.location }} · 识别文本</strong>
          <blockquote v-if="evidence?.quote">{{ evidence.quote }}</blockquote>
        </div>
        <EvidencePanel :blocks="activeBlock ? [activeBlock] : blocks" />
      </template>
    </div>
    <div v-else-if="workbench.job" class="preview-text">
      <a
        v-if="workbench.job.sourceUrl"
        :href="workbench.job.sourceUrl"
        target="_blank"
        rel="noopener noreferrer"
        >打开岗位来源</a
      >
      <div class="preview-job-text">
        <template v-if="jobSelection"
          ><span v-text="workbench.job.text.slice(0, jobSelection.start)"></span
          ><mark
            ref="jobMark"
            tabindex="-1"
            v-text="
              workbench.job.text.slice(jobSelection.start, jobSelection.end)
            "
          ></mark
          ><span v-text="workbench.job.text.slice(jobSelection.end)"></span
        ></template>
        <template v-else>{{ workbench.job.text }}</template>
      </div>
    </div>
  </aside>
</template>

<style scoped>
.material-preview {
  min-width: 0;
  min-height: 0;
  display: flex;
  flex-direction: column;
  background: #f8faf8;
  border-inline-start: 1px solid #d5ded9;
}
.preview-header,
.preview-tabs,
.preview-footer,
.preview-message,
.preview-text,
.preview-source {
  padding: 12px 16px;
}
.preview-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
}
.preview-header h2 {
  margin: 0 0 3px;
  font-size: 1rem;
}
.preview-header p {
  margin: 0;
  overflow-wrap: anywhere;
  color: #4b6055;
  font-size: 0.875rem;
}
.preview-tabs {
  display: flex;
  gap: 12px;
  border-block: 1px solid #d5ded9;
  padding-block: 0;
}
.preview-tabs button {
  color: inherit;
  background: transparent;
  border: 0;
  border-block-end: 2px solid transparent;
  padding: 10px 3px 8px;
  cursor: pointer;
}
.preview-tabs button[aria-pressed='true'] {
  border-block-end-color: #234e42;
  color: #234e42;
  font-weight: 650;
}
.preview-file {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
}
.preview-file iframe {
  flex: 1;
  width: 100%;
  min-height: 0;
  border: 0;
  background: #e9eeeb;
}
.preview-source {
  background: #e9f0ec;
  overflow: auto;
  max-height: 30vh;
}
.preview-source blockquote {
  margin: 6px 0 0;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
.preview-text {
  flex: 1;
  min-height: 0;
  overflow: auto;
}
.preview-job-text {
  margin-top: 8px;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  line-height: 1.7;
}
.preview-job-text mark {
  background: #fde8ab;
  color: #29201b;
}
</style>
