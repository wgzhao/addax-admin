<template>
  <v-card flat class="ds-card section-card">
    <v-card-text class="section-body">
      <div class="section-head">
        <div>
          <div class="section-title">插件配置</div>
        </div>
      </div>

      <v-alert
        v-if="allViolations.length > 0"
        type="error"
        variant="tonal"
        density="compact"
        class="mb-3"
      >
        检测到禁止填写的敏感凭据键：
        <strong>{{ allViolations.join(', ') }}</strong>
        。密码等敏感凭据只能填在采集源或目标端配置中，请移除后再保存。
      </v-alert>

      <v-row density="comfortable">
        <v-col cols="12">
          <div class="field-block">
            <div class="field-label">读取插件配置 (JSON)</div>
            <v-textarea
              v-model="readerPluginConfigText"
              variant="outlined"
              density="comfortable"
              placeholder='例如: {"fetchSize": 50000}'
              :rules="[jsonObjectOrEmpty, readerSensitiveRule]"
              :error="readerViolations.length > 0"
              rows="5"
              auto-grow
              hide-details="auto"
              class="mono-input"
            />
          </div>
        </v-col>

        <v-col cols="12">
          <div class="field-block">
            <div class="field-label">写入插件配置 (JSON)</div>
            <v-textarea
              v-model="writerPluginConfigText"
              variant="outlined"
              density="comfortable"
              placeholder='例如: {"writeMode": "append"}'
              :rules="[jsonObjectOrEmpty, writerSensitiveRule]"
              :error="writerViolations.length > 0"
              rows="5"
              auto-grow
              hide-details="auto"
              class="mono-input"
            />
          </div>
        </v-col>
      </v-row>
    </v-card-text>
  </v-card>
</template>

<script setup lang="ts">
  import { computed } from 'vue';
  import {
    findSensitivePluginKeyPathsFromText,
    jsonObjectOrEmpty,
    noSensitivePluginKeysRule,
  } from '@/utils/json-plugin';

  const readerPluginConfigText = defineModel<string>('readerPluginConfigText', { required: true });
  const writerPluginConfigText = defineModel<string>('writerPluginConfigText', { required: true });

  const readerSensitiveRule = noSensitivePluginKeysRule('reader_plugin_config');
  const writerSensitiveRule = noSensitivePluginKeysRule('writer_plugin_config');

  const readerViolations = computed(() =>
    findSensitivePluginKeyPathsFromText(readerPluginConfigText.value, 'reader_plugin_config')
  );
  const writerViolations = computed(() =>
    findSensitivePluginKeyPathsFromText(writerPluginConfigText.value, 'writer_plugin_config')
  );
  const allViolations = computed(() => [...readerViolations.value, ...writerViolations.value]);
</script>

<style lang="scss" scoped>
  @use './detail-shared' as *;
</style>
