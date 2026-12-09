<script setup lang="ts">
import {
  computed,
  nextTick,
  onBeforeUnmount,
  onMounted,
  ref,
  shallowRef,
  watch,
} from 'vue'
import {
  confirmedFacts,
  factFollowUp,
  factStatusLabels,
  type AdviceDocument,
  type FactFollowUp,
} from '../features/job-analysis/advice-api'
import MatchReportPanel from '../features/job-analysis/MatchReportPanel.vue'
import {
  isFactEvidence,
  type FactSource,
} from '../features/job-analysis/confirmed-facts-api'
import type {
  AnalysisStage,
  MatchRequirement,
} from '../features/job-analysis/match-api'
import {
  createIntakeApi,
  IntakeError,
  type ConversationTurn,
  type IntakeCase,
  type ModelSettings,
  type ResumeBlock,
} from '../features/intake/intake-api'
import MaterialPreview from './MaterialPreview.vue'
import ModelSettingsPanel from './ModelSettingsPanel.vue'
import ConfirmedFactsPanel from './ConfirmedFactsPanel.vue'

const api = createIntakeApi()
const cases = ref<IntakeCase[]>([])
const currentCase = ref<IntakeCase | null>(null)
const turns = ref<ConversationTurn[]>([])
const blocks = ref<ResumeBlock[]>([])
const pending = ref<{ id: string; text: string } | null>(null)
const model = ref<ModelSettings | null>()
const settings = ref<InstanceType<typeof ModelSettingsPanel>>()
const reportPanel = ref<InstanceType<typeof MatchReportPanel>>()
const adviceState = ref<{ runId: string; document: AdviceDocument }>()
const memory = ref<InstanceType<typeof ConfirmedFactsPanel>>()
const savingMemory = ref('')
const memoryError = ref('')
const followUp = ref<FactFollowUp>()
const factDraft = ref('')
const factPreview = ref('')
const factInput = ref<HTMLTextAreaElement>()
const factReviewTitle = ref<HTMLElement>()
const busy = ref<
  '' | 'history' | 'resume' | 'job' | 'chat' | 'preview' | 'fact'
>('history')
const modelSaving = ref(false)
const error = ref('')
const historyFailed = ref(false)
const blocksError = ref('')
const notice = ref('')
const sidebarOpen = ref(false)
const conversationEnd = ref<HTMLElement>()
const input = ref<HTMLTextAreaElement>()
const fileInput = ref<HTMLInputElement>()
const jobSelection = ref<MatchRequirement | null>(null)
const materialView = ref<'file' | 'text' | 'job' | null>(null)
const materialPanel = ref<InstanceType<typeof MaterialPreview>>()
const analysisTitle = ref<HTMLElement>()
const selectedEvidence = ref<{ id: string; quote?: string }>()
const selectedFile = shallowRef<File>()
const selectedPdf = ref('')
const previewSelectedFile = ref(false)
const resumeError = ref('')
const jobText = ref('')
const analysisError = ref('')
const analysisStage = ref<AnalysisStage>('idle')
const startRequest = ref<{ key: string; number: number }>()
const results = ref<HTMLElement>()
let requestNumber = 0
let revealResults = false
let previewTrigger: HTMLElement | undefined
const text = ref('')
const sourceUrl = ref('')

const matchInput = computed(() => {
  const entry = currentCase.value
  if (!entry?.job || !entry.resume) return null
  return {
    caseId: entry.id,
    resumeVersionId: entry.resume.id,
    jobSnapshotId: entry.job.id,
  }
})
const matchKey = computed(() => JSON.stringify(matchInput.value))
const jobChanged = computed(
  () =>
    jobText.value.trim() !== (currentCase.value?.job?.text ?? '') ||
    sourceUrl.value.trim() !== (currentCase.value?.job?.sourceUrl ?? ''),
)
const analysisRunning = computed(() =>
  ['loading', 'matching', 'advising'].includes(analysisStage.value),
)
const analysisLabel = computed(() => {
  if (busy.value === 'resume') return '简历解析中…'
  if (busy.value === 'job') return '正在保存岗位…'
  if (analysisStage.value === 'matching') return '正在匹配…'
  if (!jobChanged.value && analysisStage.value === 'match-error')
    return '重试匹配'
  if (!jobChanged.value && analysisStage.value === 'ready') return '重新分析'
  return '分析岗位'
})
const analysisHint = computed(() => {
  if (!currentCase.value?.resume && !selectedFile.value)
    return '上传简历后即可分析。'
  if (busy.value === 'resume') return '正在解析简历，可以先填写岗位描述。'
  if (resumeError.value && selectedFile.value)
    return currentCase.value?.resume
      ? '请先重试解析，或继续使用已保存的简历。'
      : '请先重试解析。'
  if (!jobText.value.trim()) return '请粘贴岗位描述。'
  if (model.value?.configured !== true) return '请先配置分析模型。'
  if (busy.value === 'job') return '正在保存岗位描述…'
  if (jobChanged.value && !analysisRunning.value)
    return '分析时会保存这次填写的岗位描述。'
  switch (analysisStage.value) {
    case 'loading':
      return '正在读取已有结果…'
    case 'matching':
      return '正在匹配岗位要求和简历证据…'
    case 'advising':
      return '正在准备投递建议…'
    case 'advice-error':
      return '匹配报告已保留，可在结果区重试生成建议。'
    case 'advice-pending':
      return '匹配报告已就绪，可在结果区生成投递建议。'
    case 'ready':
      return '分析已完成。'
    default:
      return ''
  }
})
const canAnalyze = computed(() =>
  Boolean(
    currentCase.value?.resume &&
    jobText.value.trim() &&
    !selectedFile.value &&
    !busy.value &&
    !analysisRunning.value &&
    !pending.value &&
    !followUp.value &&
    model.value?.configured &&
    !modelSaving.value,
  ),
)
const savedFacts = computed(() => confirmedFacts(adviceState.value?.document))
const title = computed(() =>
  currentCase.value ? caseTitle(currentCase.value) : '简历助手',
)
const activity = computed(
  () =>
    ({
      history: '正在读取对话…',
      resume: '正在用 DeepSeek 解析简历…',
      job: '正在保存岗位描述…',
      chat: '助手正在回复…',
      preview: '正在读取简历页…',
      fact: '正在更新这条匹配判断…',
      '': '',
    })[busy.value],
)

watch(matchKey, () => {
  adviceState.value = undefined
  clearFollowUp()
  analysisStage.value = 'idle'
  jobSelection.value = null
  selectedEvidence.value = undefined
  memoryError.value = ''
})

function caseTitle(entry: IntakeCase) {
  return (
    entry.title?.trim() ||
    entry.job?.text.trim().split('\n')[0]?.slice(0, 60) ||
    entry.resume?.fileName ||
    '新对话'
  )
}

function message(cause: unknown, fallback: string) {
  return cause instanceof IntakeError ? cause.message : fallback
}

function promote(entry: IntakeCase) {
  cases.value = [
    entry,
    ...cases.value.filter((candidate) => candidate.id !== entry.id),
  ]
}

async function scrollToLatest() {
  await nextTick()
  conversationEnd.value?.scrollIntoView({ block: 'end' })
}

async function loadBlocks() {
  const entry = currentCase.value
  blocks.value = []
  blocksError.value = ''
  if (!entry?.resume) return
  try {
    blocks.value = await api.blocks(entry.id, entry.resume.id)
  } catch (cause) {
    blocksError.value = message(cause, '无法读取简历预览。')
  }
}

async function retryBlocks() {
  busy.value = 'preview'
  try {
    await loadBlocks()
  } finally {
    busy.value = ''
  }
}

async function activate(entry: IntakeCase, savedTurns: ConversationTurn[]) {
  currentCase.value = entry
  turns.value = savedTurns
  pending.value = null
  adviceState.value = undefined
  clearFollowUp()
  jobSelection.value = null
  materialView.value = null
  selectedEvidence.value = undefined
  startRequest.value = undefined
  analysisStage.value = 'idle'
  analysisError.value = ''
  revealResults = false
  discardSelectedFile()
  text.value = ''
  jobText.value = entry.job?.text ?? ''
  sourceUrl.value = entry.job?.sourceUrl ?? ''
  sidebarOpen.value = false
  notice.value = ''
  const url = new URL(window.location.href)
  url.searchParams.set('case', entry.id)
  url.hash = ''
  window.history.replaceState(null, '', url)
  await loadBlocks()
  if (savedTurns.length) await scrollToLatest()
}

function updateAdvice(runId?: string, document?: AdviceDocument) {
  adviceState.value = runId && document ? { runId, document } : undefined
}

function memorySource(requirementId: string): FactSource | undefined {
  const entry = currentCase.value
  const state = adviceState.value
  if (!entry || !state) return undefined
  return {
    caseId: entry.id,
    runId: state.runId,
    requirementId,
    adviceRevision: state.document.revision,
  }
}

function storedMemory(requirementId: string) {
  const source = memorySource(requirementId)
  return source && memory.value?.saved(source)
}

async function saveMemory(requirementId: string) {
  const source = memorySource(requirementId)
  if (!source || !memory.value || savingMemory.value) return
  savingMemory.value = requirementId
  memoryError.value = ''
  try {
    await memory.value.save(source)
  } catch (cause) {
    if (adviceState.value?.runId === source.runId)
      memoryError.value = message(cause, '无法保存长期事实，请重试。')
  } finally {
    savingMemory.value = ''
  }
}

function clearFollowUp() {
  followUp.value = undefined
  factDraft.value = ''
  factPreview.value = ''
}

async function openFollowUp(target: FactFollowUp) {
  if (
    busy.value ||
    pending.value ||
    followUp.value ||
    target.runId !== adviceState.value?.runId
  )
    return
  followUp.value = target
  error.value = ''
  notice.value = ''
  await scrollToLatest()
  factInput.value?.focus()
}

async function cancelFollowUp() {
  clearFollowUp()
  error.value = ''
  await nextTick()
  input.value?.focus()
}

async function editFact() {
  factPreview.value = ''
  error.value = ''
  await nextTick()
  factInput.value?.focus()
}

async function reviewFact() {
  const fact = factDraft.value.trim()
  if (!followUp.value || !fact || fact.length > 1500 || busy.value) return
  factPreview.value = fact
  error.value = ''
  await nextTick()
  factReviewTitle.value?.focus()
}

async function confirmReviewedFact() {
  const target = followUp.value
  const fact = factPreview.value
  const panel = reportPanel.value
  if (!target || !fact || !panel || busy.value || modelSaving.value) return
  busy.value = 'fact'
  error.value = ''
  let saved = false
  try {
    await panel.confirmFollowUp(target, fact)
    clearFollowUp()
    notice.value = '补充事实已确认，相关匹配判断已更新。'
    saved = true
  } catch (cause) {
    error.value =
      cause instanceof Error ? cause.message : '无法确认这条事实，请重试。'
    const latest = adviceState.value
    if (
      cause instanceof IntakeError &&
      cause.status === 409 &&
      latest?.runId === target.runId &&
      latest.document.revision !== target.revision
    ) {
      const current = factFollowUp(
        latest.runId,
        latest.document,
        target.requirementId,
      )
      if (current) {
        followUp.value = current
        factPreview.value = ''
        error.value = '匹配报告已更新，请重新预览后确认。'
        await nextTick()
        factInput.value?.focus()
      } else {
        clearFollowUp()
        error.value = '这条补证已更新，请查看该项的最新结果。'
      }
    }
  } finally {
    busy.value = ''
  }
  await scrollToLatest()
  if (saved) input.value?.focus()
}

async function restore() {
  busy.value = 'history'
  error.value = ''
  historyFailed.value = false
  try {
    cases.value = await api.listCases()
    const selected = new URLSearchParams(window.location.search).get('case')
    const entry =
      cases.value.find(({ id }) => id === selected) ?? cases.value[0]
    if (entry) {
      await activate(entry, await api.conversation(entry.id))
    } else {
      const created = await api.createCase()
      promote(created)
      await activate(created, [])
    }
  } catch (cause) {
    historyFailed.value = true
    error.value = message(cause, '无法读取对话，请重试。')
  } finally {
    busy.value = ''
  }
}

async function selectConversation(id: string) {
  if (busy.value) return
  if (currentCase.value?.id === id) {
    sidebarOpen.value = false
    return
  }
  busy.value = 'history'
  error.value = ''
  try {
    const [entry, history] = await Promise.all([
      api.readCase(id),
      api.conversation(id),
    ])
    await activate(entry, history)
  } catch (cause) {
    error.value = message(cause, '无法打开这条对话，请重试。')
  } finally {
    busy.value = ''
  }
}

async function newConversation() {
  if (busy.value) return
  busy.value = 'history'
  error.value = ''
  try {
    const entry = await api.createCase()
    promote(entry)
    await activate(entry, [])
    historyFailed.value = false
  } catch (cause) {
    error.value = message(cause, '无法新建对话，请重试。')
  } finally {
    busy.value = ''
  }
  input.value?.focus()
}

async function openSettings() {
  sidebarOpen.value = true
  await nextTick()
  await settings.value?.open()
}

async function uploadResume(event: Event) {
  const element = event.target as HTMLInputElement
  const file = element.files?.[0]
  element.value = ''
  if (!file || !currentCase.value || busy.value || analysisRunning.value) return
  notice.value = ''
  if (!/\.(pdf|docx)$/i.test(file.name) || file.size > 10 * 1024 * 1024) {
    resumeError.value = '请选择 10 MiB 以内的 PDF 或 DOCX 简历。'
    return
  }
  discardSelectedFile()
  selectedFile.value = file
  if (/\.pdf$/i.test(file.name)) {
    selectedPdf.value = URL.createObjectURL(
      new Blob([file], { type: 'application/pdf' }),
    )
  }
  await parseSelectedResume()
}

function discardSelectedFile() {
  if (selectedPdf.value) URL.revokeObjectURL(selectedPdf.value)
  selectedPdf.value = ''
  selectedFile.value = undefined
  previewSelectedFile.value = false
  resumeError.value = ''
}

async function parseSelectedResume() {
  const file = selectedFile.value
  const entry = currentCase.value
  if (!file || !entry || busy.value) return
  resumeError.value = ''
  busy.value = 'resume'
  try {
    entry.resume = await api.uploadResume(entry.id, file)
    promote(entry)
    discardSelectedFile()
    notice.value = '简历已解析。'
    await loadBlocks()
  } catch (cause) {
    resumeError.value = message(cause, '上传或解析失败，请重试。')
  } finally {
    busy.value = ''
  }
}

function isWebUrl(value: string) {
  if (!/^https?:\/\//i.test(value)) return false
  try {
    const url = new URL(value)
    return Boolean(url.hostname) && !url.username && !url.password
  } catch {
    return false
  }
}

async function analyze() {
  const entry = currentCase.value
  if (!entry || !canAnalyze.value) return
  const url = sourceUrl.value.trim()
  if (url && !isWebUrl(url)) {
    analysisError.value = '请填写完整的 http:// 或 https:// 来源链接。'
    return
  }
  analysisError.value = ''
  try {
    if (jobChanged.value || !entry.job) {
      busy.value = 'job'
      entry.job = await api.saveJob(entry.id, jobText.value.trim(), url || null)
      promote(entry)
    }
  } catch (cause) {
    analysisError.value = message(cause, '保存岗位描述失败，请重试。')
    return
  } finally {
    busy.value = ''
  }
  revealResults = true
  startRequest.value = { key: matchKey.value, number: ++requestNumber }
}

async function updateAnalysisStage(stage: AnalysisStage) {
  analysisStage.value = stage
  if (
    revealResults &&
    [
      'advising',
      'advice-pending',
      'advice-error',
      'ready',
      'match-error',
    ].includes(stage)
  ) {
    revealResults = false
    await nextTick()
    results.value?.scrollIntoView({ block: 'start' })
  }
}

async function sendPending() {
  const entry = currentCase.value
  const outgoing = pending.value
  if (!entry || !outgoing || busy.value) return
  busy.value = 'chat'
  error.value = ''
  notice.value = ''
  await scrollToLatest()
  try {
    const turn = await api.sendMessage(entry.id, outgoing.id, outgoing.text)
    turns.value = [
      ...turns.value.filter(({ id }) => id !== turn.id),
      turn,
    ].sort((left, right) => left.number - right.number)
    entry.title ||= turn.question.slice(0, 90)
    pending.value = null
    promote(entry)
  } catch (cause) {
    error.value = message(cause, '消息发送失败，请重试。')
  } finally {
    busy.value = ''
  }
  await scrollToLatest()
}

async function submit() {
  const entry = currentCase.value
  const value = text.value.trim()
  if (!entry || !value || busy.value) return
  error.value = ''
  notice.value = ''
  if (pending.value) return
  if (!model.value?.configured) {
    await openSettings()
    error.value = '请先保存模型设置，再发送消息。'
    return
  }
  pending.value = { id: crypto.randomUUID(), text: value }
  text.value = ''
  await sendPending()
}

function editPending() {
  text.value = pending.value?.text ?? ''
  pending.value = null
  error.value = ''
  input.value?.focus()
}

function onInputKey(event: KeyboardEvent) {
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
    event.preventDefault()
    void submit()
  }
}

async function locateJob(requirement: MatchRequirement) {
  const source = currentCase.value?.job?.text ?? ''
  if (
    requirement.start < 0 ||
    requirement.end > source.length ||
    requirement.start >= requirement.end
  )
    return
  jobSelection.value = requirement
  await showMaterials('job')
}

async function showMaterials(view: 'file' | 'text' | 'job', unsaved = false) {
  if (!materialView.value && document.activeElement instanceof HTMLElement) {
    previewTrigger = document.activeElement
  }
  previewSelectedFile.value = unsaved && Boolean(selectedPdf.value)
  materialView.value = view
  await nextTick()
  materialPanel.value?.focus()
}

async function closeMaterials() {
  materialView.value = null
  await nextTick()
  if (previewTrigger?.isConnected) previewTrigger.focus({ preventScroll: true })
}

function showAnalysisCard() {
  analysisTitle.value?.focus({ preventScroll: true })
  analysisTitle.value?.scrollIntoView({ block: 'start' })
}

function openResumePreview() {
  selectedEvidence.value = undefined
  void showMaterials('file', true)
}

async function followEvidence(event: MouseEvent) {
  const link = (event.target as HTMLElement).closest<HTMLAnchorElement>(
    'a[href^="#evidence-"]',
  )
  if (!link || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey)
    return
  event.preventDefault()
  const id = link.hash.slice('#evidence-'.length)
  if (isFactEvidence(id)) {
    memory.value?.open(id)
    return
  }
  selectedEvidence.value = {
    id,
    quote: link.dataset.evidenceQuote,
  }
  await showMaterials('file')
}

onMounted(restore)
onBeforeUnmount(discardSelectedFile)
</script>

<template>
  <div
    class="conversation-workbench"
    :class="{ 'conversation-workbench--preview': materialView }"
  >
    <ConfirmedFactsPanel ref="memory" />
    <aside
      id="conversation-sidebar"
      class="conversation-sidebar"
      :class="{ 'conversation-sidebar--open': sidebarOpen }"
      aria-label="对话与配置"
    >
      <div class="conversation-sidebar__top">
        <div class="site-brand">
          <span class="site-mark" aria-hidden="true"></span>Resume Agent
        </div>
        <button
          type="button"
          class="conversation-menu"
          @click="sidebarOpen = false"
        >
          关闭
        </button>
      </div>
      <button
        type="button"
        class="conversation-new"
        :disabled="Boolean(busy)"
        @click="newConversation"
      >
        <span aria-hidden="true">＋</span> 新对话
      </button>
      <nav
        class="conversation-history"
        aria-labelledby="conversation-history-title"
      >
        <h2 id="conversation-history-title">对话历史</h2>
        <ul v-if="cases.length">
          <li v-for="entry in cases" :key="entry.id">
            <button
              type="button"
              :aria-current="entry.id === currentCase?.id ? 'page' : undefined"
              :title="caseTitle(entry)"
              :disabled="Boolean(busy)"
              @click="selectConversation(entry.id)"
            >
              {{ caseTitle(entry) }}
            </button>
          </li>
        </ul>
        <p v-else class="intake-muted">暂无对话</p>
      </nav>
      <div class="conversation-settings">
        <button
          type="button"
          class="secondary-action memory-entry"
          @click="memory?.open()"
        >
          长期事实
        </button>
        <ModelSettingsPanel
          ref="settings"
          @status="model = $event"
          @saving="modelSaving = $event"
        />
      </div>
    </aside>

    <main id="main-content" class="conversation-main" tabindex="-1">
      <header class="conversation-header">
        <button
          type="button"
          class="conversation-menu"
          aria-controls="conversation-sidebar"
          :aria-expanded="sidebarOpen"
          @click="sidebarOpen = !sidebarOpen"
        >
          对话与设置
        </button>
        <h1>{{ title }}</h1>
        <button
          v-if="currentCase"
          type="button"
          class="conversation-tool analysis-shortcut"
          @click="showAnalysisCard"
        >
          材料与分析
        </button>
      </header>

      <div class="conversation-scroll">
        <div class="conversation-content">
          <section v-if="historyFailed" class="conversation-empty">
            <p role="alert">{{ error }}</p>
            <button class="secondary-action" type="button" @click="restore">
              重试读取
            </button>
          </section>
          <form
            v-else-if="currentCase"
            class="analysis-card"
            aria-labelledby="analysis-title"
            @submit.prevent="analyze"
          >
            <header>
              <h2 id="analysis-title" ref="analysisTitle" tabindex="-1">
                岗位分析
              </h2>
              <p>上传简历、粘贴岗位描述，查看匹配依据与投递建议。</p>
            </header>
            <div class="analysis-materials">
              <section
                class="analysis-resume"
                aria-labelledby="resume-upload-title"
              >
                <h3 id="resume-upload-title">简历</h3>
                <p
                  v-if="selectedFile || currentCase.resume"
                  class="analysis-file-name"
                >
                  {{ selectedFile?.name ?? currentCase.resume?.fileName }}
                </p>
                <p v-else class="intake-muted">PDF 或 DOCX，最大 10 MiB</p>
                <div class="analysis-actions">
                  <input
                    ref="fileInput"
                    type="file"
                    accept=".pdf,.docx"
                    aria-label="选择简历文件"
                    hidden
                    @change="uploadResume"
                  />
                  <button
                    type="button"
                    class="secondary-action"
                    :disabled="
                      Boolean(busy) ||
                      analysisRunning ||
                      Boolean(pending || followUp)
                    "
                    @click="fileInput?.click()"
                  >
                    {{
                      currentCase.resume || selectedFile
                        ? '更换简历'
                        : '上传简历'
                    }}
                  </button>
                  <button
                    v-if="selectedPdf || (currentCase.resume && !selectedFile)"
                    type="button"
                    class="conversation-tool"
                    @click="openResumePreview"
                  >
                    预览简历
                  </button>
                </div>
                <p v-if="resumeError" role="alert" class="intake-error">
                  {{ resumeError }}
                </p>
                <div
                  v-if="resumeError && selectedFile"
                  class="analysis-actions"
                >
                  <button
                    class="secondary-action"
                    type="button"
                    @click="parseSelectedResume"
                  >
                    重试解析
                  </button>
                  <button
                    v-if="currentCase.resume"
                    class="conversation-tool"
                    type="button"
                    @click="discardSelectedFile"
                  >
                    继续用已保存简历
                  </button>
                </div>
                <p
                  v-if="currentCase.resume && !selectedFile && !resumeError"
                  class="analysis-ready"
                >
                  简历已解析
                </p>
              </section>
              <div class="analysis-job">
                <label for="analysis-job-text">岗位描述</label>
                <textarea
                  id="analysis-job-text"
                  v-model="jobText"
                  maxlength="30000"
                  rows="5"
                  placeholder="在这里粘贴岗位职责和任职要求"
                  :readonly="busy === 'job' || analysisRunning"
                ></textarea>
                <details class="analysis-source">
                  <summary>岗位来源（可选）</summary>
                  <input
                    v-model="sourceUrl"
                    type="text"
                    inputmode="url"
                    aria-label="岗位来源链接（可选）"
                    placeholder="https://"
                    :readonly="busy === 'job' || analysisRunning"
                  />
                </details>
              </div>
            </div>
            <footer class="analysis-footer">
              <div>
                <p v-if="analysisError" class="intake-error" role="alert">
                  {{ analysisError }}
                </p>
                <p v-else-if="analysisHint" class="intake-muted" role="status">
                  {{ analysisHint }}
                </p>
                <button
                  v-if="model?.configured === false || model === null"
                  class="conversation-tool"
                  type="button"
                  @click="openSettings"
                >
                  配置模型
                </button>
              </div>
              <button
                class="primary-action"
                type="submit"
                :disabled="!canAnalyze"
              >
                {{ analysisLabel }}
              </button>
            </footer>
          </form>

          <section
            v-if="matchInput"
            :key="matchKey"
            ref="results"
            class="conversation-report"
            aria-label="匹配与投递建议"
            @click="followEvidence"
          >
            <p v-if="jobChanged" class="intake-muted analysis-previous">
              下方结果对应上次已保存的岗位描述。
            </p>
            <MatchReportPanel
              ref="reportPanel"
              :input="matchInput"
              :blocks="blocks"
              :word-enabled="
                Boolean(
                  currentCase?.resume?.fileName.toLowerCase().endsWith('.docx'),
                )
              "
              :disabled="Boolean(busy || pending || followUp) || modelSaving"
              :model-configured="model?.configured"
              :start-request="
                startRequest?.key === matchKey ? startRequest.number : undefined
              "
              @stage="updateAnalysisStage"
              @locate-job="locateJob"
              @open-follow-up="openFollowUp"
              @advice-updated="updateAdvice"
            />
          </section>

          <div
            v-if="turns.length || pending || followUp || savedFacts.length"
            class="conversation-messages"
            role="log"
            aria-label="聊天消息"
          >
            <template v-for="turn in turns" :key="turn.id">
              <div class="conversation-message conversation-message--user">
                <span class="visually-hidden">你：</span>
                <p>{{ turn.question }}</p>
              </div>
              <div class="conversation-message conversation-message--assistant">
                <span class="conversation-speaker">简历助手</span>
                <p>{{ turn.answer }}</p>
              </div>
            </template>
            <div
              v-if="pending"
              class="conversation-message conversation-message--user"
            >
              <span class="visually-hidden">你：</span>
              <p>{{ pending.text }}</p>
            </div>
            <div v-if="pending && !busy" class="conversation-retry">
              <button
                class="secondary-action"
                type="button"
                @click="sendPending"
              >
                重试发送
              </button>
              <button
                class="secondary-action"
                type="button"
                @click="editPending"
              >
                编辑消息
              </button>
            </div>
            <template
              v-for="action in savedFacts"
              :key="'fact-' + action.requirementId"
            >
              <div class="conversation-message conversation-message--assistant">
                <span class="conversation-speaker">岗位补证</span>
                <p>{{ action.question || action.title }}</p>
              </div>
              <div class="conversation-message conversation-message--user">
                <span class="conversation-fact-label">已确认的事实</span>
                <p>{{ action.resolution.fact }}</p>
                <button
                  v-if="!storedMemory(action.requirementId)"
                  class="secondary-action memory-save"
                  type="button"
                  :disabled="Boolean(savingMemory)"
                  @click="saveMemory(action.requirementId)"
                >
                  {{
                    savingMemory === action.requirementId
                      ? '正在保存…'
                      : '保存为长期事实'
                  }}
                </button>
                <span v-else class="memory-save" role="status">
                  {{
                    storedMemory(action.requirementId)?.revoked
                      ? '长期事实已撤回'
                      : '已保存为长期事实'
                  }}
                </span>
              </div>
              <div class="conversation-message conversation-message--assistant">
                <span class="conversation-speaker"
                  >匹配判断 ·
                  {{ factStatusLabels[action.resolution.status] }}</span
                >
                <p>{{ action.resolution.assessment }}</p>
              </div>
            </template>
            <p v-if="memoryError" role="alert">{{ memoryError }}</p>
            <div
              v-if="followUp"
              class="conversation-message conversation-message--assistant"
            >
              <span class="conversation-speaker"
                >岗位补证 · {{ followUp.title }}</span
              >
              <p>{{ followUp.question }}</p>
            </div>
          </div>
          <div ref="conversationEnd"></div>
        </div>
      </div>

      <div v-if="currentCase && !historyFailed" class="conversation-bottom">
        <form
          v-if="followUp"
          class="conversation-composer"
          @submit.prevent="factPreview ? confirmReviewedFact() : reviewFact()"
        >
          <div class="conversation-mode">
            <h2 v-if="factPreview" ref="factReviewTitle" tabindex="-1">
              确认补充事实
            </h2>
            <label v-else for="conversation-fact">补充真实经历</label>
            <button
              type="button"
              class="conversation-tool"
              :disabled="Boolean(busy)"
              @click="cancelFollowUp"
            >
              取消补证
            </button>
          </div>
          <template v-if="factPreview">
            <blockquote class="conversation-fact-preview">
              {{ factPreview }}
            </blockquote>
            <div class="conversation-tools">
              <button
                type="button"
                class="conversation-tool"
                :disabled="Boolean(busy)"
                @click="editFact"
              >
                返回编辑
              </button>
              <button
                type="submit"
                class="primary-action conversation-send"
                :disabled="Boolean(busy) || modelSaving"
              >
                确认并更新
              </button>
            </div>
          </template>
          <template v-else>
            <textarea
              id="conversation-fact"
              ref="factInput"
              v-model="factDraft"
              rows="3"
              maxlength="1500"
              placeholder="填写你能确认的真实经历"
            ></textarea>
            <div class="conversation-tools conversation-tools--end">
              <button
                type="submit"
                class="primary-action conversation-send"
                :disabled="Boolean(busy) || !factDraft.trim()"
              >
                预览事实
              </button>
            </div>
          </template>
        </form>
        <form v-else class="conversation-composer" @submit.prevent="submit">
          <label for="conversation-input" class="visually-hidden"
            >给简历助手发消息</label
          >
          <textarea
            id="conversation-input"
            ref="input"
            v-model="text"
            maxlength="4000"
            placeholder="继续问简历助手，例如：这份简历哪里最值得修改？"
            rows="2"
            :readonly="Boolean(busy) || Boolean(pending)"
            @keydown="onInputKey"
          ></textarea>
          <div class="conversation-tools conversation-tools--end">
            <button
              class="primary-action conversation-send"
              type="submit"
              :disabled="Boolean(busy) || Boolean(pending) || !text.trim()"
            >
              发送
            </button>
          </div>
        </form>
        <p v-if="error" class="conversation-feedback intake-error" role="alert">
          {{ error }}
        </p>
        <p
          v-else-if="activity || notice"
          class="conversation-feedback intake-muted"
          role="status"
        >
          {{ activity || notice }}
        </p>
      </div>
    </main>
    <MaterialPreview
      v-if="materialView && currentCase"
      ref="materialPanel"
      :view="materialView"
      :workbench="currentCase"
      :local-pdf="previewSelectedFile ? selectedPdf : undefined"
      :local-name="previewSelectedFile ? selectedFile?.name : undefined"
      :blocks="blocks"
      :blocks-error="blocksError"
      :evidence="selectedEvidence"
      :job-selection="jobSelection"
      @select="showMaterials($event, $event === 'file' && previewSelectedFile)"
      @close="closeMaterials"
      @retry-blocks="retryBlocks"
    />
  </div>
</template>

<style scoped>
.analysis-card {
  padding: 18px 20px;
  border: 1px solid #cbd8d0;
  border-radius: 12px;
  background: #fff;
  display: grid;
  gap: 16px;
}
.analysis-shortcut {
  margin-inline-start: auto;
  flex-shrink: 0;
}
.analysis-card h2,
.analysis-card h3,
.analysis-card p {
  margin: 0;
}
.analysis-card h2 {
  font-size: 1.2rem;
}
.analysis-card header p {
  color: #52675e;
  font-size: 0.875rem;
  margin-top: 5px;
}
.analysis-materials {
  display: grid;
  grid-template-columns: minmax(150px, 0.65fr) minmax(0, 1.35fr);
  gap: 16px;
}
.analysis-resume {
  border: 1px solid #d5ded9;
  border-radius: 8px;
  padding: 12px;
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 8px;
}
.analysis-card h3,
.analysis-job > label {
  font-size: 0.9rem;
  font-weight: 650;
}
.analysis-file-name {
  overflow-wrap: anywhere;
}
.analysis-job {
  min-width: 0;
  display: grid;
  gap: 6px;
}
.analysis-job textarea,
.analysis-source input {
  box-sizing: border-box;
  width: 100%;
  padding: 9px 11px;
  border: 1px solid #bccac2;
  border-radius: 7px;
  color: inherit;
  font: inherit;
  background: #f9fbfa;
}
.analysis-job textarea {
  resize: vertical;
  min-height: 7rem;
}
.analysis-source summary {
  font-size: 0.83rem;
  cursor: pointer;
}
.analysis-source input {
  margin-top: 5px;
}
.analysis-actions,
.analysis-footer {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}
.analysis-footer {
  justify-content: space-between;
  border-block-start: 1px solid #e2e9e4;
  padding-block-start: 12px;
}
.analysis-footer .primary-action {
  margin-inline-start: auto;
}
.analysis-ready {
  color: #235849;
  font-size: 0.82rem;
}
.analysis-previous {
  padding: 10px 16px 0;
  margin: 0;
}
.conversation-workbench :deep(.material-preview) {
  position: fixed;
  z-index: 6;
  inset: 0 0 0 auto;
  width: min(100%, 620px);
  box-shadow: -8px 0 28px rgba(29, 46, 40, 0.12);
}
@media (min-width: 1160px) {
  .conversation-workbench.conversation-workbench--preview {
    grid-template-columns: minmax(216px, 258px) minmax(0, 1fr) minmax(
        350px,
        34vw
      );
  }
  .conversation-workbench :deep(.material-preview) {
    position: static;
    width: auto;
    box-shadow: none;
  }
}
@media (max-width: 600px) {
  .analysis-materials {
    grid-template-columns: minmax(0, 1fr);
  }
  .analysis-card {
    padding: 14px;
  }
}
.conversation-workbench {
  --sidebar: #e9eeeb;
  --conversation: #fafbf9;
  --chat-line: #d5ded9;
  --user-message: #e5eee9;
  display: grid;
  grid-template-columns: minmax(240px, 286px) minmax(0, 1fr);
  height: 100dvh;
  background: var(--conversation);
}

.conversation-sidebar {
  display: flex;
  min-height: 0;
  flex-direction: column;
  gap: 20px;
  padding: 24px 18px 16px;
  overflow-y: auto;
  border-right: 1px solid var(--chat-line);
  background: var(--sidebar);
}

.conversation-sidebar__top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding-inline: 5px;
}

.conversation-new,
.conversation-history button,
.conversation-menu,
.conversation-tool {
  min-height: 36px;
  padding: 6px 10px;
  border: 1px solid transparent;
  border-radius: 8px;
  color: var(--ink);
  background: transparent;
  cursor: pointer;
}

.conversation-new {
  min-height: 44px;
  border-color: var(--chat-line);
  background: var(--paper);
  text-align: left;
  font-weight: 700;
}

.conversation-new span {
  margin-right: 7px;
  color: var(--accent);
}

.conversation-history {
  flex: 1 0 auto;
  min-width: 0;
}

.conversation-history h2 {
  margin: 0 0 6px 10px;
  color: var(--muted);
  font-size: 0.8rem;
  font-weight: 650;
}

.conversation-history ul {
  margin: 0;
  padding: 0;
  list-style: none;
}

.conversation-history button {
  width: 100%;
  overflow: hidden;
  text-align: left;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 0.875rem;
}

.conversation-history button[aria-current='page'] {
  color: #234a40;
  background: #d8e6de;
  font-weight: 700;
}

.conversation-new:hover,
.conversation-history button:hover,
.conversation-menu:hover,
.conversation-tool:hover {
  border-color: var(--chat-line);
  background: var(--user-message);
}

.conversation-new:disabled,
.conversation-history button:disabled,
.conversation-tool:disabled {
  cursor: wait;
  opacity: 0.65;
}

.conversation-settings {
  margin-top: auto;
  padding-top: 12px;
  border-top: 1px solid var(--chat-line);
}

.conversation-settings :deep(.model-settings) {
  margin: 0;
  padding: 10px 6px;
  border: 0;
  background: transparent;
}

.conversation-settings :deep(.model-settings__label) {
  display: grid;
  gap: 3px;
  overflow-wrap: anywhere;
}

.conversation-settings :deep(.model-settings__fields) {
  grid-template-columns: minmax(0, 1fr);
}

.conversation-settings :deep(.model-settings__actions) {
  gap: 6px;
}

.conversation-settings :deep(.model-settings__actions button) {
  min-height: 35px;
  padding: 5px 9px;
  font-size: 0.82rem;
}

.conversation-menu {
  display: none;
}

.conversation-main {
  display: flex;
  min-width: 0;
  min-height: 0;
  flex-direction: column;
}

.conversation-header {
  display: flex;
  min-height: 63px;
  flex: none;
  align-items: center;
  gap: 10px;
  padding: 8px clamp(16px, 3vw, 36px);
  border-bottom: 1px solid var(--chat-line);
}

.conversation-header h1 {
  min-width: 0;
  overflow: hidden;
  margin: 0;
  font-size: 1.04rem;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.conversation-scroll {
  display: flex;
  min-height: 0;
  flex: 1;
  overflow-y: auto;
  overscroll-behavior: contain;
}

.conversation-content,
.conversation-bottom {
  width: min(100% - 40px, 840px);
  margin-inline: auto;
}

.conversation-content {
  display: flex;
  min-height: min-content;
  flex-direction: column;
  gap: 16px;
  padding-block: 24px;
}

.conversation-empty {
  max-width: 640px;
  margin: auto;
  padding-block: 28px;
  text-align: center;
}

.conversation-empty p {
  margin: 12px 0 20px;
  color: var(--muted);
  line-height: 1.65;
}

.conversation-report {
  border: 1px solid var(--chat-line);
  border-radius: 10px;
  background: var(--paper);
}

.conversation-report :deep(.match-sheet) {
  margin: 0;
  border-width: 1px 0 0;
  border-radius: 0 0 10px 10px;
}

.conversation-messages {
  display: grid;
  gap: 24px;
}

.conversation-message {
  min-width: 0;
  max-width: 100%;
  font-size: 0.96rem;
  line-height: 1.75;
  overflow-wrap: anywhere;
}

.conversation-message p {
  margin: 0;
  white-space: pre-wrap;
}

.conversation-message--user {
  max-width: min(86%, 610px);
  justify-self: end;
  padding: 10px 15px;
  border-radius: 14px 14px 4px 14px;
  background: var(--user-message);
}

.conversation-message--assistant {
  padding: 0 4px;
}

.conversation-speaker {
  display: inline-block;
  margin-bottom: 6px;
  color: var(--accent);
  font-size: 0.82rem;
  font-weight: 700;
}

.conversation-fact-label {
  display: block;
  margin-bottom: 2px;
  color: var(--accent);
  font-size: 0.8rem;
  font-weight: 700;
}

.conversation-fact-preview {
  max-height: min(24dvh, 180px);
  overflow-y: auto;
  margin: 0;
  padding: 8px 11px;
  border-left: 2px solid var(--accent);
  background: var(--user-message);
  line-height: 1.55;
  overflow-wrap: anywhere;
  white-space: pre-wrap;
}

.conversation-retry {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}

.conversation-bottom {
  flex: 0 0 auto;
  padding-top: 4px;
  padding-bottom: max(12px, env(safe-area-inset-bottom));
}

.conversation-composer {
  display: grid;
  gap: 7px;
  padding: 10px 12px;
  border: 1px solid var(--chat-line);
  border-radius: 14px;
  background: var(--paper);
  box-shadow: 0 4px 18px #23352b0b;
}

.conversation-composer:focus-within {
  border-color: #72988a;
}

.conversation-composer textarea {
  width: 100%;
  max-height: min(34dvh, 260px);
  margin: 0;
  padding: 7px 5px;
  resize: vertical;
  border: 0;
  border-radius: 5px;
  color: var(--ink);
  background: var(--paper);
  line-height: 1.55;
}

.conversation-composer textarea:focus-visible {
  outline-offset: 0;
  outline-width: 1px;
}

.conversation-mode,
.conversation-tools {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 8px;
}

.conversation-mode,
.conversation-tools {
  justify-content: space-between;
}

.conversation-tools--end {
  justify-content: flex-end;
}

.conversation-mode label,
.conversation-mode h2 {
  margin: 0;
  padding-left: 5px;
  font-size: 1rem;
  font-weight: 700;
}

.conversation-tool {
  min-height: 32px;
  color: var(--accent);
  font-size: 0.84rem;
}

.conversation-send {
  min-width: 72px;
  min-height: 35px;
  margin: 0;
}

.conversation-feedback {
  margin: 7px 4px 0;
  overflow-wrap: anywhere;
}

.visually-hidden {
  position: absolute;
  width: 1px;
  height: 1px;
  overflow: hidden;
  clip-path: inset(50%);
  white-space: nowrap;
}

@media (max-width: 760px) {
  .conversation-workbench {
    grid-template-columns: minmax(0, 1fr);
  }

  .conversation-sidebar {
    position: fixed;
    z-index: 5;
    inset: 0 auto 0 0;
    display: none;
    width: min(88vw, 310px);
    box-shadow: 0 0 30px #17292035;
  }

  .conversation-sidebar--open {
    display: flex;
  }

  .conversation-menu {
    display: block;
    flex: none;
    border-color: var(--chat-line);
    background: var(--paper);
    font-size: 0.82rem;
  }

  .conversation-header {
    min-height: 54px;
    padding-inline: 12px;
  }

  .conversation-content,
  .conversation-bottom {
    width: calc(100% - 24px);
  }
}
</style>
