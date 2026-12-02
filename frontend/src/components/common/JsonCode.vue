<template>
  <pre class="json-code"><code class="language-json hljs" v-html="highlighted"></code></pre>
</template>

<script setup lang="ts">
  import { computed } from 'vue';
  import hljs from 'highlight.js/lib/core';
  import json from 'highlight.js/lib/languages/json';
  import { toJsonText } from '@/utils/json-plugin';

  hljs.registerLanguage('json', json);

  const props = withDefaults(
    defineProps<{
      // Accepts raw text or an already-parsed object: the API client may parse the payload.
      content: unknown;
      maxHeight?: string;
    }>(),
    { maxHeight: '60vh' }
  );

  // Why: snapshots may store compact JSON, so normalize before highlighting to keep it readable.
  const displayText = computed(() => toJsonText(props.content));

  // hljs escapes its input, so the rendered HTML is safe to bind.
  const highlighted = computed(() =>
    displayText.value ? hljs.highlight(displayText.value, { language: 'json' }).value : ''
  );
</script>

<style scoped>
  .json-code {
    margin: 0;
    max-height: v-bind(maxHeight);
    padding: 16px;
    overflow: auto;
    /* surface-variant is the recessed tone of each palette, so the block follows
       the app theme; token colours come from the themed sets in overrides.scss. */
    background: rgb(var(--v-theme-surface-variant));
    border: 1px solid rgba(var(--v-theme-on-surface), 0.08);
    border-radius: 14px;
    color: rgb(var(--v-theme-on-surface));
    font-family:
      'SF Mono', 'Monaco', 'Inconsolata', 'Roboto Mono', 'Consolas', 'Courier New', monospace;
    font-size: 12.5px;
    line-height: 1.72;
    white-space: pre-wrap;
    word-break: break-word;
  }

  .json-code code {
    font-family: inherit;
  }
</style>
