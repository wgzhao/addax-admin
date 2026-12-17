import { describe, expect, it, vi } from 'vitest';
import { evaluateAuthGuard, type AuthGuardStore, type AuthGuardTarget } from '@/router/auth-guard';

function makeStore(overrides: Partial<AuthGuardStore> = {}): AuthGuardStore {
  return {
    token: 'valid-token',
    role: 'admin',
    roleLoaded: true,
    mustChangePassword: false,
    isTokenExpired: () => false,
    loadCurrentUser: vi.fn().mockResolvedValue(undefined),
    logout: vi.fn(),
    ...overrides,
  };
}

function makeTarget(overrides: Partial<AuthGuardTarget> = {}): AuthGuardTarget {
  return {
    path: '/table',
    fullPath: '/table?q=orders&page=2',
    meta: { requiresAuth: true },
    query: {},
    ...overrides,
  };
}

describe('evaluateAuthGuard', () => {
  it('allows /login and explicitly public routes without a token', async () => {
    const store = makeStore({ token: null, roleLoaded: false });
    await expect(
      evaluateAuthGuard(makeTarget({ path: '/login', fullPath: '/login' }), store)
    ).resolves.toBe(true);
    await expect(
      evaluateAuthGuard(
        makeTarget({ path: '/public', fullPath: '/public', meta: { requiresAuth: false } }),
        store
      )
    ).resolves.toBe(true);
  });

  it('redirects unauthenticated or expired sessions to /login preserving redirect', async () => {
    const noToken = makeStore({ token: null });
    await expect(evaluateAuthGuard(makeTarget(), noToken)).resolves.toEqual({
      path: '/login',
      query: { redirect: '/table?q=orders&page=2' },
    });

    const expired = makeStore({ isTokenExpired: () => true });
    await expect(evaluateAuthGuard(makeTarget(), expired)).resolves.toEqual({
      path: '/login',
      query: { redirect: '/table?q=orders&page=2' },
    });
    expect(expired.logout).toHaveBeenCalledTimes(1);
  });

  it('locks accounts with mustChangePassword onto /force-change-password while preserving target', async () => {
    const store = makeStore({ mustChangePassword: true });

    await expect(evaluateAuthGuard(makeTarget(), store)).resolves.toEqual({
      path: '/force-change-password',
      query: { redirect: '/table?q=orders&page=2' },
    });

    await expect(
      evaluateAuthGuard(makeTarget({ path: '/', fullPath: '/' }), store)
    ).resolves.toEqual({
      path: '/force-change-password',
    });

    await expect(
      evaluateAuthGuard(
        makeTarget({ path: '/force-change-password', fullPath: '/force-change-password' }),
        store
      )
    ).resolves.toBe(true);
  });

  it('loads user state before evaluating mustChangePassword and unlocks after rotation', async () => {
    const store = makeStore({ roleLoaded: false, mustChangePassword: false });
    store.loadCurrentUser = vi.fn().mockImplementation(async () => {
      store.roleLoaded = true;
      store.mustChangePassword = true;
    });

    await expect(evaluateAuthGuard(makeTarget(), store)).resolves.toEqual({
      path: '/force-change-password',
      query: { redirect: '/table?q=orders&page=2' },
    });
    expect(store.loadCurrentUser).toHaveBeenCalledTimes(1);

    // After password rotation clears mustChangePassword, /force-change-password redirects to target
    store.mustChangePassword = false;
    await expect(
      evaluateAuthGuard(
        makeTarget({
          path: '/force-change-password',
          fullPath: '/force-change-password?redirect=%2Ftable%3Fq%3Dorders',
          query: { redirect: '/table?q=orders' },
        }),
        store
      )
    ).resolves.toEqual({ path: '/table?q=orders' });

    // Unsafe redirects are normalized to root
    await expect(
      evaluateAuthGuard(
        makeTarget({
          path: '/force-change-password',
          fullPath: '/force-change-password?redirect=//evil.test',
          query: { redirect: '//evil.test' },
        }),
        store
      )
    ).resolves.toEqual({ path: '/' });

    await expect(evaluateAuthGuard(makeTarget(), store)).resolves.toBe(true);
  });

  it('redirects to /login if loadCurrentUser clears an invalid token and enforces role checks', async () => {
    const revoked = makeStore({ roleLoaded: false });
    revoked.loadCurrentUser = vi.fn().mockImplementation(async () => {
      revoked.token = null;
      revoked.roleLoaded = true;
    });
    await expect(evaluateAuthGuard(makeTarget(), revoked)).resolves.toEqual({
      path: '/login',
      query: { redirect: '/table?q=orders&page=2' },
    });

    const userStore = makeStore({ role: 'user', mustChangePassword: false });
    await expect(
      evaluateAuthGuard(
        makeTarget({ path: '/accounts', fullPath: '/accounts', meta: { roles: ['admin'] } }),
        userStore
      )
    ).resolves.toEqual({ path: '/forbidden' });
  });
});
