<template>
  <v-dialog
    v-model="open"
    class="ds-dialog-overlay palette-dialog"
    max-width="620"
    :retain-focus="false"
    @after-enter="focusInput"
  >
    <v-card class="palette">
      <div class="palette-input">
        <v-icon size="18">mdi-magnify</v-icon>
        <input
          ref="inputRef"
          v-model="keyword"
          type="text"
          class="palette-field"
          role="combobox"
          aria-autocomplete="list"
          :aria-expanded="open"
          aria-controls="command-palette-listbox"
          :aria-activedescendant="activeItemId"
          placeholder="搜索页面、采集表，或输入操作…"
          aria-label="命令面板搜索"
          @keydown.down.prevent="move(1)"
          @keydown.up.prevent="move(-1)"
          @keydown.enter="onEnter"
        />
        <v-kbd class="palette-kbd">Esc</v-kbd>
      </div>

      <v-divider />

      <div
        id="command-palette-listbox"
        class="palette-list"
        role="listbox"
        aria-label="命令面板结果"
      >
        <template v-for="group in grouped" :key="group.name">
          <div class="palette-group">{{ group.name }}</div>
          <button
            v-for="item in group.items"
            :id="optionId(item.id)"
            :key="item.id"
            type="button"
            class="palette-item"
            :class="{ 'palette-item--active': item.index === active }"
            role="option"
            :aria-selected="item.index === active"
            @mouseenter="active = item.index"
            @click="run(item)"
          >
            <v-icon size="16" class="palette-icon">{{ item.icon }}</v-icon>
            <span class="palette-label">{{ item.label }}</span>
            <span v-if="item.hint" class="palette-hint">{{ item.hint }}</span>
          </button>
        </template>
        <div v-if="!items.length" class="palette-empty">
          {{ keyword ? '没有匹配的结果' : '输入关键字以搜索' }}
        </div>
      </div>

      <div class="palette-footer">
        <span>↑↓ 选择</span>
        <span>Enter 打开</span>
        <span>Esc 关闭</span>
        <v-hotkey keys="cmd+k" class="palette-shortcut" />
      </div>
    </v-card>
  </v-dialog>
</template>

<script setup lang="ts">
  import { computed, nextTick, ref, useTemplateRef, watch } from 'vue';
  import { useEventListener } from '@vueuse/core';
  import { useRouter } from 'vue-router';
  import tableService from '@/service/table-service';
  import { defaultFilters } from '@/components/table/filter-fields';
  import { useAppTheme } from '@/composables/useAppTheme';
  import { commandPaletteOpen, toggleCommandPalette } from '@/stores/command-palette';
  import { useAuthStore } from '@/stores/auth';
  import { buildNavMenu } from '@/config/navigation';

  interface PaletteItem {
    id: string;
    group: string;
    label: string;
    hint?: string;
    icon: string;
    index: number;
    run: () => void;
  }

  const open = commandPaletteOpen;
  const keyword = ref('');
  const active = ref(0);
  const inputRef = useTemplateRef<HTMLInputElement>('inputRef');
  const tableResults = ref<{ id: number; label: string; hint: string }[]>([]);

  const router = useRouter();
  const { toggleTheme } = useAppTheme();
  const authStore = useAuthStore();

  // Why: the palette must show exactly what the top navigation shows for this role;
  // deriving both from buildNavMenu keeps labels, grouping and permissions in one place.
  const navItems = computed<PaletteItem[]>(() => {
    const items: PaletteItem[] = [];
    buildNavMenu(router.getRoutes(), authStore.role).forEach(entry => {
      if (entry.children?.length) {
        entry.children.forEach(child => {
          if (!child.path) return;
          items.push({
            id: `nav-${child.path}`,
            group: entry.title,
            label: child.title,
            icon: child.icon || 'mdi-chevron-right',
            index: 0,
            run: () => router.push(child.path!),
          });
        });
        return;
      }
      if (entry.path) {
        items.push({
          id: `nav-${entry.path}`,
          group: '跳转',
          label: entry.title,
          icon: entry.icon || 'mdi-home',
          index: 0,
          run: () => router.push(entry.path!),
        });
      }
    });
    return items;
  });

  const actions = computed<PaletteItem[]>(() => {
    const list: PaletteItem[] = [];
    if (authStore.canWrite) {
      list.push(
        {
          id: 'action-source',
          group: '操作',
          label: '新增采集源',
          icon: 'mdi-plus-circle-outline',
          index: 0,
          run: () => router.push({ path: '/source', query: { action: 'create' } }),
        },
        {
          id: 'action-target',
          group: '操作',
          label: '新增目标端',
          icon: 'mdi-plus-circle-outline',
          index: 0,
          run: () => router.push({ path: '/target', query: { action: 'create' } }),
        },
        {
          id: 'action-table',
          group: '操作',
          label: '新增采集表',
          icon: 'mdi-table-plus',
          index: 0,
          run: () => router.push('/table/batch-add'),
        }
      );
    }
    list.push({
      id: 'action-account',
      group: '操作',
      label: '我的账号',
      icon: 'mdi-account-circle-outline',
      index: 0,
      run: () => router.push('/account'),
    });
    list.push({
      id: 'action-theme',
      group: '操作',
      label: '切换浅色 / 深色主题',
      icon: 'mdi-theme-light-dark',
      index: 0,
      run: () => toggleTheme(),
    });
    return list;
  });

  const items = computed<PaletteItem[]>(() => {
    const q = keyword.value.trim().toLowerCase();
    const match = (item: PaletteItem) => !q || item.label.toLowerCase().includes(q);
    const base = [...navItems.value.filter(match), ...actions.value.filter(match)];
    const tables = tableResults.value.map((row, i) => ({
      id: `table-${row.id}`,
      group: '采集表',
      label: row.label,
      hint: row.hint,
      icon: 'mdi-table-arrow-right',
      index: 0,
      run: () =>
        router.push({
          path: `/table/detail/${row.id}`,
          query: { tab: 'info' },
        }),
    }));
    const list = [...base, ...tables];
    return list.map((item, index) => ({ ...item, index }));
  });

  const grouped = computed(() => {
    const groups: { name: string; items: PaletteItem[] }[] = [];
    for (const item of items.value) {
      const last = groups[groups.length - 1];
      if (last && last.name === item.group) last.items.push(item);
      else groups.push({ name: item.group, items: [item] });
    }
    return groups;
  });

  let timer: ReturnType<typeof setTimeout> | null = null;
  watch(keyword, value => {
    active.value = 0;
    if (timer) clearTimeout(timer);
    const q = value.trim();
    if (q.length < 1) {
      tableResults.value = [];
      return;
    }
    timer = setTimeout(async () => {
      try {
        const page = await tableService.fetchTableList(0, 6, {
          ...defaultFilters(),
          q,
        });
        tableResults.value = (page.content || []).map(row => ({
          id: row.id,
          label: `${row.sourceDb ? row.sourceDb + '.' : ''}${row.sourceTable || row.id}`,
          hint: row.name || '',
        }));
      } catch {
        tableResults.value = [];
      }
    }, 250);
  });

  const focusInput = () => {
    nextTick(() => inputRef.value?.focus());
  };

  const move = (delta: number) => {
    if (!items.value.length) return;
    const next = (active.value + delta + items.value.length) % items.value.length;
    active.value = next;
  };

  const run = (item: PaletteItem) => {
    open.value = false;
    item.run();
  };

  const optionId = (id: string) => `palette-option-${id.replace(/[^a-zA-Z0-9_-]/g, '-')}`;

  const activeItemId = computed(() => {
    const item = items.value[active.value];
    return item ? optionId(item.id) : undefined;
  });

  const runActive = () => {
    const item = items.value[active.value];
    if (item) run(item);
  };

  const onEnter = (event: KeyboardEvent) => {
    // Ignore IME confirmation Enter (keyCode 229 covers Safari's inverted compositionend order).
    if (event.isComposing || event.keyCode === 229) return;
    event.preventDefault();
    runActive();
  };

  const onKeydown = (event: KeyboardEvent) => {
    if ((event.metaKey || event.ctrlKey) && event.key.toLowerCase() === 'k') {
      event.preventDefault();
      toggleCommandPalette();
    }
  };

  watch(open, value => {
    if (value) {
      keyword.value = '';
      tableResults.value = [];
      active.value = 0;
      focusInput();
    }
  });

  useEventListener(window, 'keydown', onKeydown);
</script>

<style scoped>
  .palette {
    overflow: hidden;
    border-radius: 12px;
  }

  .palette-input {
    display: flex;
    align-items: center;
    gap: 10px;
    padding: 14px 16px;
  }

  .palette-input:focus-within {
    outline: 2px solid rgb(var(--v-theme-primary));
    outline-offset: -2px;
    border-top-left-radius: 12px;
    border-top-right-radius: 12px;
  }

  .palette-field {
    flex: 1;
    border: none;
    outline: none;
    background: transparent;
    color: rgb(var(--v-theme-on-surface));
    font-size: 15px;
  }

  .palette-kbd {
    padding: 2px 6px;
    border: 1px solid var(--ds-border-default);
    border-radius: 4px;
    font-size: 11px;
    color: var(--ds-text-2);
  }

  .palette-list {
    max-height: 380px;
    overflow-y: auto;
    padding: 6px;
  }

  .palette-group {
    padding: 8px 10px 4px;
    font-size: 11px;
    letter-spacing: 0;
    color: var(--ds-text-3);
  }

  .palette-item {
    display: flex;
    align-items: center;
    gap: 10px;
    width: 100%;
    padding: 9px 10px;
    border: none;
    border-radius: 8px;
    background: transparent;
    color: rgb(var(--v-theme-on-surface));
    font-size: 14px;
    text-align: left;
    cursor: pointer;
  }

  .palette-item--active {
    background: rgba(var(--v-theme-primary), 0.1);
  }

  .palette-icon {
    color: var(--ds-text-2);
  }

  .palette-label {
    flex: 1;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .palette-hint {
    font-size: 12px;
    color: var(--ds-text-2);
  }

  .palette-empty {
    padding: 28px 0;
    text-align: center;
    font-size: 13px;
    color: var(--ds-text-2);
  }

  .palette-footer {
    display: flex;
    gap: 14px;
    padding: 8px 16px;
    border-top: 1px solid var(--ds-border-subtle);
    font-size: 11px;
    color: var(--ds-text-3);
  }

  .palette-shortcut {
    margin-left: auto;
  }
</style>
