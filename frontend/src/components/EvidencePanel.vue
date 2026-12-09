<script setup lang="ts">
import type { ResumeBlock } from '../features/intake/intake-api'

defineProps<{ blocks: ResumeBlock[] }>()
</script>

<template>
  <details v-if="blocks.length > 1" class="evidence-index">
    <summary>查找简历证据</summary>
    <nav aria-label="简历证据位置">
      <a
        v-for="block in blocks"
        :key="block.id"
        :href="`#evidence-${block.id}`"
      >
        {{ block.location }}
      </a>
    </nav>
  </details>
  <ol v-if="blocks.length" class="evidence-blocks">
    <li
      v-for="block in blocks"
      :id="`evidence-${block.id}`"
      :key="block.id"
      tabindex="-1"
    >
      <div class="evidence-meta">
        <a
          :href="`#evidence-${block.id}`"
          :aria-label="`定位到${block.location}`"
        >
          {{ block.location }}
        </a>
      </div>
      <p>{{ block.text }}</p>
    </li>
  </ol>
  <p v-else class="intake-muted">这份简历没有可预览的文字。</p>
</template>
