<script setup lang="ts">
  import Topbar from './default/Topbar.vue';
  import Footer from './default/Footer.vue';
  import CommandPalette from '@/components/CommandPalette.vue';
</script>

<template>
  <v-app>
    <!-- Why: Vuetify 4's app bar layout registration lives in v-layout, not v-app.
         Footer lives inside v-main in normal document flow so it never steals
         40px of fixed viewport height while still anchoring to the bottom on short pages. -->
    <v-layout>
      <a class="skip-link" href="#main-content">跳到主内容</a>
      <Topbar />
      <CommandPalette />
      <v-main id="main-content" class="layout-main" tabindex="-1">
        <div class="layout-content">
          <router-view />
        </div>
        <Footer />
      </v-main>
    </v-layout>
  </v-app>
</template>

<style scoped>
  .layout-main {
    display: flex;
    flex-direction: column;
    min-height: 100vh;
    background: rgb(var(--v-theme-background));
  }

  .layout-content {
    flex: 1 0 auto;
    min-width: 0;
  }

  .layout-main:focus {
    outline: none;
  }
</style>
