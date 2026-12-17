<template>
  <v-breadcrumbs :items="items"></v-breadcrumbs>
</template>

<script lang="ts">
  import { defineComponent } from 'vue';
  import type { RouteLocationRaw } from 'vue-router';

  export type BreadcrumbItem =
    | string
    | {
        title: string;
        disabled?: boolean;
        exact?: boolean;
        href?: string;
        replace?: boolean;
        to?: RouteLocationRaw;
      };

  export default defineComponent({
    name: 'AppBreadcrumb',
    computed: {
      items(): BreadcrumbItem[] {
        const breadcrumbs = this.$route?.matched?.[0]?.meta?.breadcrumbs;
        return Array.isArray(breadcrumbs) ? (breadcrumbs as BreadcrumbItem[]) : [];
      },
    },
  });
</script>
