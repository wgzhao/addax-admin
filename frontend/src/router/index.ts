import { createRouter, createWebHistory, RouteRecordRaw } from 'vue-router';
import { routes as autoRoutes } from 'vue-router/auto-routes';
import { useAuthStore } from '@/stores/auth';
import { APP_NAME, APP_SUBTITLE } from '@/config/branding';
import { evaluateAuthGuard } from '@/router/auth-guard';

// The generated routes from unplugin-vue-router carry their own vue-router type
// instances. Cast to the workspace's RouteRecordRaw to avoid cross-package
// type mismatch after the dependency upgrade.
const routes = autoRoutes as unknown as RouteRecordRaw[];

// 为特定路由添加 meta 信息
routes.forEach(route => {
  // 登录页与强制改密页使用独立无导航栏布局，避免未改密前触发业务导航或通知请求
  if (
    route.path === '/login' ||
    route.path === '/force-change-password' ||
    route.meta?.layout === 'login'
  ) {
    route.meta = { ...route.meta, layout: 'login' };
  } else {
    // 其他页面使用默认布局
    route.meta = { ...route.meta, layout: 'default' };
  }
});

// Password maintenance moved into the account page; keep old bookmarks working.
routes.push({
  path: '/change-password',
  redirect: '/account',
});

routes.push({
  path: '/login',
  name: 'Login',
  component: () => import('@/views/login.vue'),
  meta: { layout: 'login', navHidden: true },
});

routes.push({
  path: '/force-change-password',
  name: 'ForceChangePassword',
  component: () => import('@/views/force-change-password.vue'),
  meta: { layout: 'login', requiresAuth: true, navHidden: true, title: '修改初始密码' },
});

routes.push({
  path: '/forbidden',
  name: 'Forbidden',
  component: () => import('@/views/forbidden.vue'),
  meta: { layout: 'default', navHidden: true, title: '无权访问' },
});

// The former cluster page is now part of system status; keep old bookmarks working.
routes.push({
  path: '/cluster',
  redirect: '/status',
});

// 运行监控 was retired: business progress lives on the dashboard, failures in the
// error centre and infrastructure in system status. Keep old bookmarks working.
routes.push({
  path: '/monitor',
  redirect: '/',
});

routes.push({
  path: '/:pathMatch(.*)*',
  name: 'NotFound',
  component: () => import('@/views/not-found.vue'),
  meta: { layout: 'default', navHidden: true, title: '页面不存在' },
});

const router = createRouter({
  history: createWebHistory(),
  routes,
});

// Vue Router 5 deprecates the next() callback in guards; return the outcome instead.
router.beforeEach(to => evaluateAuthGuard(to, useAuthStore()));

router.afterEach(to => {
  const title = typeof to.meta.title === 'string' ? to.meta.title.trim() : '';
  document.title = title ? `${title} · ${APP_NAME}` : `${APP_NAME} · ${APP_SUBTITLE}`;
});

export default router;
