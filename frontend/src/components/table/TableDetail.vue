<template>
  <v-form ref="formRef" fast-fail tag="form" class="table-detail-shell" @submit.prevent="saveOds">
    <TableDetailState
      v-if="loading || loadError"
      :loading="loading"
      :error="loadError"
      @retry="loadDetail"
    />

    <template v-else>
      <HeroSummaryCard v-model:table="table" :target-options="targetOptions" />

      <v-alert
        v-if="storedPluginSecretPaths.length > 0"
        type="warning"
        variant="tonal"
        class="mb-3"
        title="检测到插件配置包含历史敏感凭据键"
      >
        违规键路径：<strong>{{ storedPluginSecretPaths.join(', ') }}</strong
        >。 修复步骤：到采集源/目标端确认密码 → 点击编辑并移除该键 →
        重新保存（仅影响该表，其他表照常调度）。
      </v-alert>

      <TableDetailCommandBar
        :editing="editing"
        :dirty="dirty"
        :saving="saving"
        :retired="isRetired"
        :can-write="canOperate"
        :updated-at="table.updatedAt"
        @edit="beginEdit"
        @cancel="cancelEdit"
        @save="saveOds"
      />

      <DetailOverviewCard
        v-if="!editing"
        :table="table"
        :reader-plugin-config-text="readerPluginConfigText"
        :writer-plugin-config-text="writerPluginConfigText"
        @show-placeholder-help="showPlaceholderInfo = true"
        @show-filter-help="showFilterRuleInfo = true"
      />

      <TableDetailEditForm
        v-else
        v-model:table="table"
        v-model:reader-plugin-config-text="readerPluginConfigText"
        v-model:writer-plugin-config-text="writerPluginConfigText"
        :target-options="targetOptions"
        :target-type="selectedTargetType"
        :writer-template-key="selectedTargetWriterKey"
        @show-placeholder-help="showPlaceholderInfo = true"
        @show-filter-help="showFilterRuleInfo = true"
      />
    </template>

    <DynamicNameHelpDialog v-model="showPlaceholderInfo" />
    <FilterRuleHelpDialog
      v-model="showFilterRuleInfo"
      :mongo="table.dbType === 'mongodb'"
      :es="table.dbType === 'elasticsearch'"
    />
    <ConfirmDialog
      v-model="leaveDialogOpen"
      title="放弃未保存的修改？"
      message="当前编辑内容尚未保存，离开后修改将会丢失。"
      confirm-text="放弃并离开"
      cancel-text="继续编辑"
      @confirm="confirmLeave"
      @cancel="cancelLeave"
    />
  </v-form>
</template>

<script setup lang="ts">
  import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
  import { onBeforeRouteLeave, useRoute } from 'vue-router';
  import { notify } from '@/stores/notifier';
  import tableService from '@/service/table-service';
  import targetService from '@/service/target-service';
  import { VEtlWithSource, EtlTable, EtlTarget, EtlTargetOptions } from '@/types/database';
  import {
    toJsonText,
    parseJsonObjectOrNull,
    findSensitivePluginKeyPaths,
  } from '@/utils/json-plugin';
  import { normalizeTargetOptions, pickTargetOptions } from '@/utils/target-options';
  import HeroSummaryCard from './detail/HeroSummaryCard.vue';
  import DynamicNameHelpDialog from './detail/DynamicNameHelpDialog.vue';
  import FilterRuleHelpDialog from './detail/FilterRuleHelpDialog.vue';
  import DetailOverviewCard from './detail/DetailOverviewCard.vue';
  import TableDetailCommandBar from './detail/TableDetailCommandBar.vue';
  import TableDetailEditForm from './detail/TableDetailEditForm.vue';
  import TableDetailState from './detail/TableDetailState.vue';
  import ConfirmDialog from '@/components/ConfirmDialog.vue';
  import { useAuthStore } from '@/stores/auth';

  const route = useRoute();
  const emit = defineEmits<{ updated: [table: VEtlWithSource] }>();
  // cast: unplugin-vue-router does not type custom route-block path params
  const tid = computed(() => Number((route.params as Record<string, string>).tid));

  const targetOptions = ref<
    {
      label: string;
      value: number;
      targetType: string;
      writerTemplateKey?: string;
    }[]
  >([]);

  // Render with a normalized options bag so the target-specific fields always have an object to bind to.
  const table = ref<VEtlWithSource>({ targetOptions: normalizeTargetOptions() } as VEtlWithSource);
  const authStore = useAuthStore();
  const canOperate = computed(
    () => table.value.sid != null && authStore.canOperateSource(table.value.sid)
  );
  // The bag as stored on the row, so a save keeps the section of the other target family untouched.
  const storedOptions = ref<Partial<EtlTargetOptions>>({});
  const readerPluginConfigText = ref('');
  const writerPluginConfigText = ref('');
  const showPlaceholderInfo = ref(false);
  const showFilterRuleInfo = ref(false);
  const loading = ref(true);
  const loadError = ref('');
  const editing = ref(false);
  const dirty = ref(false);
  const saving = ref(false);
  const cleanSignature = ref('');
  const originalTable = ref<VEtlWithSource | null>(null);

  // The loaded value is a Vue proxy; a JSON round-trip provides a detached editable snapshot.
  const cloneTable = (value: VEtlWithSource) => JSON.parse(JSON.stringify(value)) as VEtlWithSource;

  const normalizeFilter = (value?: string | null) => (value ?? '').trim();

  const currentSignature = () =>
    JSON.stringify({
      table: table.value,
      readerPluginConfigText: readerPluginConfigText.value,
      writerPluginConfigText: writerPluginConfigText.value,
    });

  const syncTableData = (newTable: VEtlWithSource) => {
    storedOptions.value = newTable.targetOptions ?? {};
    table.value = { ...newTable, targetOptions: normalizeTargetOptions(newTable.targetOptions) };
    readerPluginConfigText.value = toJsonText(newTable.readerPluginConfig);
    writerPluginConfigText.value = toJsonText(newTable.writerPluginConfig);
  };

  const markClean = () => {
    cleanSignature.value = currentSignature();
    dirty.value = false;
  };

  const beginEdit = () => {
    if (isRetired.value) return;
    originalTable.value = cloneTable(table.value);
    markClean();
    editing.value = true;
  };

  const cancelEdit = () => {
    if (originalTable.value) {
      syncTableData(cloneTable(originalTable.value));
    }
    editing.value = false;
    markClean();
  };

  const leaveDialogOpen = ref(false);
  let leaveResolver: ((value: boolean) => void) | null = null;

  const canLeave = (): boolean | Promise<boolean> => {
    if (!dirty.value) return true;
    leaveDialogOpen.value = true;
    return new Promise<boolean>(resolve => {
      leaveResolver = resolve;
    });
  };

  const confirmLeave = () => {
    leaveDialogOpen.value = false;
    leaveResolver?.(true);
    leaveResolver = null;
  };

  const cancelLeave = () => {
    leaveDialogOpen.value = false;
    leaveResolver?.(false);
    leaveResolver = null;
  };

  // Resolve pending leave guard if the dialog is dismissed via Escape or backdrop click.
  watch(leaveDialogOpen, open => {
    if (!open && leaveResolver) {
      leaveResolver(false);
      leaveResolver = null;
    }
  });

  watch(
    [table, readerPluginConfigText, writerPluginConfigText],
    () => {
      dirty.value = editing.value && currentSignature() !== cleanSignature.value;
    },
    { deep: true }
  );

  // The card re-renders on an unsaved target change, so prefer the picked endpoint over the persisted type.
  const selectedTargetType = computed(() => {
    const picked = targetOptions.value.find(t => t.value === table.value.targetId);
    return picked?.targetType || table.value.targetType;
  });

  const selectedTargetWriterKey = computed(() => {
    const picked = targetOptions.value.find(t => t.value === table.value.targetId);
    return picked?.writerTemplateKey || table.value.targetWriterTemplateKey;
  });

  const isRetired = computed(() => !!table.value.retiredAt);
  const storedPluginSecretPaths = computed(() => [
    ...findSensitivePluginKeyPaths(table.value.readerPluginConfig, 'reader_plugin_config'),
    ...findSensitivePluginKeyPaths(table.value.writerPluginConfig, 'writer_plugin_config'),
  ]);

  const loadDetail = async () => {
    if (!tid.value) {
      loading.value = false;
      loadError.value = '缺少采集表编号';
      return;
    }

    loading.value = true;
    loadError.value = '';
    editing.value = false;

    try {
      const details = await tableService.fetchTableDetail(tid.value);
      originalTable.value = cloneTable(details);
      syncTableData(details);
      markClean();
    } catch (e) {
      loadError.value = (e as Error)?.message || String(e);
    } finally {
      loading.value = false;
    }

    try {
      const targets = await targetService.list(true);
      targetOptions.value = targets
        .filter(t => t.id !== undefined)
        .map((t: EtlTarget) => ({
          label: `${t.name} (${t.targetType})`,
          value: t.id as number,
          targetType: t.targetType,
          writerTemplateKey: t.writerTemplateKey,
        }));
    } catch {
      notify('加载目标端列表失败', 'warning');
    }
  };

  const onBeforeUnload = (event: BeforeUnloadEvent) => {
    if (!dirty.value) return;
    event.preventDefault();
    event.returnValue = '';
  };

  onMounted(() => {
    loadDetail();
    window.addEventListener('beforeunload', onBeforeUnload);
  });

  onBeforeUnmount(() => {
    window.removeEventListener('beforeunload', onBeforeUnload);
  });

  onBeforeRouteLeave(() => canLeave());

  defineExpose({ canLeave });

  const saveOds = async () => {
    if (!editing.value || isRetired.value) return;

    if (typeof (formRef?.value as any)?.validate === 'function') {
      const valid = await (formRef?.value as any).validate();
      if (!valid.valid) {
        notify('请修正表单错误', 'error');
        return;
      }
    }

    let readerPluginConfig: Record<string, unknown> | null;
    let writerPluginConfig: Record<string, unknown> | null;
    try {
      readerPluginConfig = parseJsonObjectOrNull(readerPluginConfigText.value, '读取插件配置');
      writerPluginConfig = parseJsonObjectOrNull(writerPluginConfigText.value, '写入插件配置');
    } catch (e) {
      notify((e as Error).message, 'error');
      return;
    }

    const sensitiveViolations = [
      ...findSensitivePluginKeyPaths(readerPluginConfig, 'reader_plugin_config'),
      ...findSensitivePluginKeyPaths(writerPluginConfig, 'writer_plugin_config'),
    ];
    if (sensitiveViolations.length > 0) {
      notify(
        `插件配置中包含禁止填写的敏感键 [${sensitiveViolations.join(', ')}]：密码等敏感凭据只能填在采集源或目标端配置中`,
        'error'
      );
      return;
    }

    table.value.readerPluginConfig = readerPluginConfig;
    table.value.writerPluginConfig = writerPluginConfig;

    const previousFilter = normalizeFilter(originalTable.value?.filter);
    const loaded = originalTable.value;
    const statusChanged = loaded != null && table.value.status !== loaded.status;
    const rawRetryCnt: unknown = table.value.retryCnt;
    const nextRetryCnt = rawRetryCnt === '' || rawRetryCnt == null ? null : Number(rawRetryCnt);
    const retryCntChanged = loaded != null && nextRetryCnt !== (loaded.retryCnt ?? null);

    const etlTableData: Partial<EtlTable> = {
      id: table.value.id,
      sourceDb: table.value.sourceDb,
      sourceTable: table.value.sourceTable,
      targetDb: table.value.targetDb,
      targetTable: table.value.targetTable,
      // Merge over the stored bag: switching target families must not drop the other family's settings.
      targetOptions: {
        ...storedOptions.value,
        ...pickTargetOptions(
          table.value.targetOptions,
          selectedTargetWriterKey.value,
          selectedTargetType.value
        ),
      },
      splitPk: table.value.splitPk,
      autoPk: table.value.autoPk,
      filter: table.value.filter,
      // Omitted when untouched so a stale form cannot roll back a runtime status/retry written
      // while the page was open; the backend keeps its current value for null.
      status: statusChanged ? table.value.status : undefined,
      retryCnt: retryCntChanged && nextRetryCnt != null ? nextRetryCnt : undefined,
      startTime: table.value.startTime,
      endTime: table.value.endTime,
      maxRuntime: table.value.maxRuntime,
      sid: table.value.sid,
      duration: table.value.duration,
      writeMode: table.value.writeMode || 'overwrite',
      startAt: table.value.startAt || null,
      targetId: table.value.targetId ?? null,
      schemaManagementMode: table.value.schemaManagementMode || 'MANAGED',
      targetSchemaFingerprint: table.value.targetSchemaFingerprint ?? null,
      readerPluginConfig,
      writerPluginConfig,
      createdAt: table.value.createdAt,
      updatedAt: table.value.updatedAt,
    };

    saving.value = true;
    try {
      const updatedRecord = await tableService.save(etlTableData as EtlTable);
      const externalSchema = (updatedRecord.schemaManagementMode || 'MANAGED') === 'EXTERNAL';
      if (externalSchema) {
        await tableService.updateSingleTable(updatedRecord.id);
      }
      notify('保存成功', 'success');
      // The job JSON intentionally keeps the last generated content, so a filter change alone must
      // not look effective until the table is refreshed.
      if (!externalSchema && normalizeFilter(updatedRecord.filter) !== previousFilter) {
        notify('过滤规则已保存，任务内容未更新；请在采集表列表点击「更新表结构」后生效', 'warning');
      }
      syncTableData({ ...table.value, ...updatedRecord } as VEtlWithSource);
      originalTable.value = cloneTable(table.value);
      editing.value = false;
      markClean();
      emit('updated', cloneTable(table.value));
    } catch (err) {
      notify('保存失败: ' + ((err as Error)?.message || String(err)), 'error');
    } finally {
      saving.value = false;
    }
  };

  const formRef = ref(null);
</script>

<style scoped>
  .table-detail-shell {
    display: flex;
    flex-direction: column;
    gap: 12px;
  }
</style>
