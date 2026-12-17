// Plugins
import Components from 'unplugin-vue-components/vite';
import Vue from '@vitejs/plugin-vue';
import Vuetify, { transformAssetUrls } from 'vite-plugin-vuetify';
import VueRouter from 'unplugin-vue-router/vite';
import { loadEnv } from 'vite';
import { readFileSync } from 'node:fs';
import { execSync } from 'node:child_process';

// Utilities
import { defineConfig } from 'vite';
import { fileURLToPath, URL } from 'node:url';

// https://vitejs.dev/config/
export default defineConfig(({ command, mode }) => {
  const isBuild = command === 'build';
  const env = loadEnv(mode, process.cwd());
  const pkg = JSON.parse(readFileSync(new URL('./package.json', import.meta.url), 'utf-8'));
  const gitSha = (() => {
    try {
      return execSync('git rev-parse --short HEAD', {
        cwd: fileURLToPath(new URL('.', import.meta.url)),
        stdio: ['ignore', 'pipe', 'ignore'],
      })
        .toString()
        .trim();
    } catch {
      return 'dev';
    }
  })();
  const buildTime = new Date().toISOString();
  return {
    plugins: [
      VueRouter({
        routesFolder: [
          {
            src: 'src/views',
            path: '',
            exclude: exclude =>
              exclude.concat([
                '**/components/**',
                '**/login.vue',
                '**/force-change-password.vue',
                '**/change-password.vue',
                '**/not-found.vue',
                '**/forbidden.vue',
              ]),
          },
        ],
        dts: 'src/types/vue-router.d.ts',
        // Disable chokidar watchers during production builds to avoid hitting
        // OS file watch limits after upgrading the routing/layout plugins.
        watch: !isBuild,
      }),
      Vue({
        template: { transformAssetUrls },
      }),
      // https://github.com/vuetifyjs/vuetify-loader/tree/master/packages/vite-plugin#readme
      Vuetify({
        autoImport: true,
        // Why: the plugin only injects `@use` when configFile is set; with the
        // bare "sass" string src/styles/settings.scss was silently ignored and
        // every typography class fell back to Roboto for CJK text.
        styles: { configFile: 'src/styles/settings.scss' },
      }),
      Components({
        dts: 'src/types/components.d.ts',
      }),
    ],
    optimizeDeps: {
      exclude: [
        'vuetify',
        'vue-router',
        'unplugin-vue-router/runtime',
        'unplugin-vue-router/data-loaders',
        'unplugin-vue-router/data-loaders/basic',
      ],
    },
    define: {
      'process.env': {},
      'import.meta.env.VITE_APP_VERSION': JSON.stringify(pkg.version || 'dev'),
      'import.meta.env.VITE_APP_BUILD_SHA': JSON.stringify(env.VITE_APP_BUILD_SHA || gitSha),
      'import.meta.env.VITE_APP_BUILD_TIME': JSON.stringify(env.VITE_APP_BUILD_TIME || buildTime),
      'import.meta.env.VITE_APP_ENV': JSON.stringify(env.VITE_APP_ENV || mode),
    },
    resolve: {
      alias: {
        '@': fileURLToPath(new URL('./src', import.meta.url)),
      },
      extensions: ['.json', '.ts', '.vue', '.json'],
    },
    build: {
      rolldownOptions: {
        output: {
          // Split large, independently versioned third-party libraries so route updates do not bust vendor caches.
          codeSplitting: {
            groups: [
              {
                name: 'vendor-vue',
                test: /node_modules[\\/](vue|vue-router|pinia|@vue)[\\/]/,
                priority: 20,
              },
              {
                name: 'vendor-vuetify',
                test: /node_modules[\\/](vuetify|@vuetify)[\\/]/,
                entriesAware: true,
                priority: 15,
              },
              {
                name: 'vendor-markdown',
                test: /node_modules[\\/](marked|dompurify|highlight\.js)[\\/]/,
                entriesAware: true,
                priority: 10,
              },
            ],
          },
        },
      },
    },
    server: {
      host: '0.0.0.0',
      port: 3030,
      proxy: {
        [env.VITE_API_BASE_URL]: {
          target: env.VITE_API_HOST,
          changeOrigin: false,
        },
      },
    },
  };
});
