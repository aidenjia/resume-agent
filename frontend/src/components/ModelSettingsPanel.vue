<script setup lang="ts">
import { computed, nextTick, onMounted, ref } from 'vue'
import {
  createIntakeApi,
  IntakeError,
  type ModelSettings,
} from '../features/intake/intake-api'

const emit = defineEmits<{
  status: [settings: ModelSettings | null]
  saving: [active: boolean]
}>()
const api = createIntakeApi()
const saved = ref<ModelSettings>()
const expanded = ref(false)
const loadFailed = ref(false)
const pending = ref<'load' | 'test' | 'save' | ''>('load')
const error = ref('')
const notice = ref('')
const baseUrl = ref('')
const model = ref('')
const apiKey = ref('')
const form = ref<HTMLFormElement>()
const endpoint = ref<HTMLInputElement>()
const toggle = ref<HTMLButtonElement>()
const canReuseKey = computed(
  () =>
    saved.value?.hasApiKey &&
    normalizedEndpoint(baseUrl.value) ===
      normalizedEndpoint(saved.value.baseUrl),
)

function normalizedEndpoint(value: string) {
  try {
    return new URL(value.trim()).href.replace(/\/+$/, '')
  } catch {
    return value.trim()
  }
}

function applySettings(settings: ModelSettings) {
  saved.value = settings
  baseUrl.value = settings.baseUrl
  model.value = settings.model
  apiKey.value = ''
  expanded.value = !settings.configured
  emit('status', settings)
}

async function load() {
  pending.value = 'load'
  loadFailed.value = false
  error.value = ''
  try {
    applySettings(await api.modelSettings())
  } catch {
    loadFailed.value = true
    error.value = '无法读取模型设置，请重试。'
    emit('status', null)
  } finally {
    pending.value = ''
  }
}

async function open() {
  if (loadFailed.value) await load()
  if (pending.value || loadFailed.value) return
  expanded.value = true
  await nextTick()
  endpoint.value?.focus()
}

function clearFeedback() {
  notice.value = ''
  error.value = ''
}

async function toggleSettings() {
  if (!expanded.value) {
    await open()
  } else if (saved.value?.configured) {
    clearFeedback()
    applySettings(saved.value)
  }
}

async function send(action: 'test' | 'save') {
  if (pending.value || !form.value?.reportValidity()) return
  clearFeedback()
  const draft = {
    baseUrl: baseUrl.value.trim(),
    model: model.value.trim(),
    apiKey: apiKey.value.trim() || undefined,
  }
  if (!draft.baseUrl || !draft.model || (!canReuseKey.value && !draft.apiKey)) {
    error.value = '请填写模型地址、模型名称和 API 密钥。'
    return
  }

  pending.value = action
  if (action === 'save') emit('saving', true)
  try {
    if (action === 'test') {
      const result = await api.testModel(draft)
      notice.value = result.message
    } else {
      applySettings(await api.saveModel(draft))
      notice.value = '模型设置已保存。'
    }
  } catch (cause) {
    error.value =
      cause instanceof IntakeError
        ? cause.message
        : action === 'test'
          ? '无法测试模型连接，请重试。'
          : '无法保存模型设置，请重试。'
  } finally {
    pending.value = ''
    if (action === 'save') emit('saving', false)
  }
  if (action === 'save' && !expanded.value) {
    await nextTick()
    toggle.value?.focus()
  }
}

defineExpose({ open })
onMounted(load)
</script>

<template>
  <section
    id="model-settings"
    class="model-settings"
    :class="{ 'model-settings--open': expanded }"
    aria-labelledby="model-settings-title"
  >
    <header class="model-settings__header">
      <div class="model-settings__label">
        <h2 id="model-settings-title">模型设置</h2>
        <p class="intake-muted" aria-live="polite">
          {{
            pending === 'load'
              ? '正在读取…'
              : saved?.configured
                ? `已配置 · ${saved.model}`
                : loadFailed
                  ? '读取失败'
                  : '尚未配置模型'
          }}
        </p>
      </div>
      <button
        v-if="saved?.configured"
        ref="toggle"
        class="secondary-action"
        type="button"
        aria-controls="model-settings-form"
        :aria-expanded="expanded"
        :disabled="Boolean(pending)"
        @click="toggleSettings"
      >
        {{ expanded ? '收起设置' : '编辑设置' }}
      </button>
      <button
        v-else-if="loadFailed"
        class="secondary-action"
        type="button"
        @click="load"
      >
        重试读取
      </button>
    </header>

    <form
      v-show="expanded"
      id="model-settings-form"
      ref="form"
      class="intake-form"
      autocomplete="off"
      @input="clearFeedback"
      @submit.prevent="send('save')"
    >
      <p v-if="!saved?.configured" class="intake-muted">
        填写并保存模型设置后，即可开始岗位匹配。
      </p>
      <fieldset class="model-settings__fields" :disabled="Boolean(pending)">
        <div class="model-settings__field">
          <label for="model-base-url">模型地址（Base URL）</label>
          <input
            id="model-base-url"
            ref="endpoint"
            v-model="baseUrl"
            type="url"
            placeholder="https://api.example.com/v1"
            spellcheck="false"
            required
          />
        </div>
        <div class="model-settings__field">
          <label for="model-name">模型名称</label>
          <input id="model-name" v-model="model" spellcheck="false" required />
        </div>
        <div class="model-settings__field">
          <label for="model-api-key">API 密钥</label>
          <input
            id="model-api-key"
            v-model="apiKey"
            type="password"
            autocomplete="off"
            :aria-describedby="canReuseKey ? 'model-key-hint' : undefined"
            :required="!canReuseKey"
          />
          <p v-if="canReuseKey" id="model-key-hint" class="intake-muted">
            已保存密钥，留空可继续使用。
          </p>
        </div>
      </fieldset>
      <div class="model-settings__actions">
        <button
          class="primary-action"
          type="submit"
          :disabled="Boolean(pending)"
        >
          {{ pending === 'save' ? '正在保存…' : '保存设置' }}
        </button>
        <button
          class="secondary-action"
          type="button"
          :disabled="Boolean(pending)"
          @click="send('test')"
        >
          {{ pending === 'test' ? '正在测试…' : '测试连接' }}
        </button>
      </div>
    </form>
    <p v-if="error" class="intake-error model-settings__feedback" role="alert">
      {{ error }}
    </p>
    <p
      v-if="notice"
      class="intake-success model-settings__feedback"
      role="status"
    >
      {{ notice }}
    </p>
  </section>
</template>

<style scoped>
.model-settings {
  margin-bottom: 22px;
  padding: 14px clamp(16px, 3vw, 30px);
  border: 1px solid var(--line);
  background: var(--paper);
}

.model-settings--open {
  border-top: 3px solid var(--accent);
}

.model-settings__header,
.model-settings__label,
.model-settings__actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 14px;
}

.model-settings__header {
  justify-content: space-between;
}

.model-settings__header h2 {
  margin: 0;
  font-size: 1rem;
}

.model-settings p {
  margin: 0;
}

.model-settings .intake-form {
  margin-top: 14px;
  padding-top: 14px;
  border-top: 1px solid var(--line);
}

.model-settings__fields {
  display: grid;
  grid-template-columns: minmax(0, 2fr) repeat(2, minmax(0, 1fr));
  gap: 14px;
  margin: 0;
  padding: 0;
  border: 0;
}

.model-settings__field {
  display: grid;
  align-content: start;
  min-width: 0;
  gap: 6px;
}

.model-settings__actions .primary-action {
  margin-top: 0;
}

p.model-settings__feedback {
  margin-top: 10px;
}

@media (max-width: 700px) {
  .model-settings__fields {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
