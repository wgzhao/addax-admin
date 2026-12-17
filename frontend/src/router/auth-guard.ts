import type { RouteLocationNormalized, RouteLocationRaw } from 'vue-router';
import { resolveSafeRedirect } from '@/utils/auth-redirect';

export interface AuthGuardStore {
  token: string | null;
  role: string;
  roleLoaded: boolean;
  mustChangePassword: boolean;
  isTokenExpired?: () => boolean;
  loadCurrentUser: () => Promise<void>;
  logout: () => void;
}

export type AuthGuardTarget = Pick<RouteLocationNormalized, 'path' | 'fullPath' | 'meta' | 'query'>;

/**
 * Evaluates authentication, forced password rotation, and role-based route access.
 * Extracted from router/index.ts so route-locking rules can be unit tested directly.
 */
export async function evaluateAuthGuard(
  to: AuthGuardTarget,
  authStore: AuthGuardStore
): Promise<boolean | RouteLocationRaw> {
  if (to.path === '/login') {
    return true;
  }

  if (to.meta.requiresAuth === false) {
    return true;
  }

  if (!authStore.token) {
    return { path: '/login', query: { redirect: to.fullPath } };
  }

  if (authStore.isTokenExpired && authStore.isTokenExpired()) {
    authStore.logout();
    return { path: '/login', query: { redirect: to.fullPath } };
  }

  // The role lives on the server. Wait for it before deciding whether the route is visible; the
  // default is guest, so a slow response can never expose an admin page.
  if (!authStore.roleLoaded) {
    await authStore.loadCurrentUser();
  }
  if (!authStore.token) {
    return { path: '/login', query: { redirect: to.fullPath } };
  }

  // Accounts still using a default password or flagged for rotation are locked onto the
  // dedicated password-change screen until they complete rotation.
  if (authStore.mustChangePassword) {
    if (to.path === '/force-change-password') {
      return true;
    }
    const target = resolveSafeRedirect(to.fullPath);
    return target !== '/'
      ? { path: '/force-change-password', query: { redirect: target } }
      : { path: '/force-change-password' };
  }
  if (to.path === '/force-change-password') {
    return { path: resolveSafeRedirect(to.query.redirect) };
  }

  const requiredRoles = Array.isArray(to.meta.roles) ? (to.meta.roles as string[]) : null;
  if (requiredRoles && !requiredRoles.includes(authStore.role)) {
    return { path: '/forbidden' };
  }

  return true;
}
