import { expect, type APIRequestContext, type Page } from '@playwright/test';
import {
  loginAndEnsurePasswordRotated,
  resolveE2eCredentials,
  type AuthApiClient,
} from './auth-core';

export const credentials = resolveE2eCredentials(process.env);
export const username = credentials.username;
export const password = credentials.targetPassword;

function createPlaywrightAuthClient(request: APIRequestContext, apiBase = ''): AuthApiClient {
  const prefix = apiBase ? apiBase.replace(/\/$/, '') : '';
  return {
    async login(user: string, pass: string) {
      const res = await request.post(`${prefix}/api/v1/auth/login`, {
        data: { username: user, password: pass },
      });
      const body = await res.json().catch(() => ({}));
      return {
        ok: res.ok(),
        status: res.status(),
        code: typeof body?.code === 'number' ? body.code : undefined,
        message: typeof body?.message === 'string' ? body.message : undefined,
        token: typeof body?.data === 'string' ? body.data : null,
        mustChangePassword: Boolean(body?.mustChangePassword),
      };
    },
    async changePassword(token: string, currentPassword: string, newPassword: string) {
      const res = await request.post(`${prefix}/api/v1/auth/change-password`, {
        headers: { Authorization: `Bearer ${token}` },
        data: { currentPassword, newPassword },
      });
      const body = await res.json().catch(() => ({}));
      return {
        ok: res.ok(),
        status: res.status(),
        code: typeof body?.code === 'number' ? body.code : undefined,
        message: typeof body?.message === 'string' ? body.message : undefined,
        token: typeof body?.token === 'string' ? body.token : null,
        mustChangePassword: Boolean(body?.mustChangePassword),
      };
    },
  };
}

/**
 * Submits the login form on the current /login page using the idempotent E2E credentials.
 * If the database still holds the seeded default password, retries with the fallback default and
 * completes the /force-change-password form so the user finishes on the intended target route.
 */
export async function submitLoginForm(page: Page): Promise<void> {
  const attemptSignIn = async (pass: string): Promise<'navigated' | 'rejected'> => {
    await page.locator('input[autocomplete="username"]').fill(credentials.username);
    await page.locator('input[autocomplete="current-password"]').fill(pass);
    const [loginResponse] = await Promise.all([
      page.waitForResponse(
        res => res.url().includes('/api/v1/auth/login') && res.request().method() === 'POST'
      ),
      page.getByRole('button', { name: '登录' }).click(),
    ]);
    if (!loginResponse.ok()) {
      return 'rejected';
    }
    const body = await loginResponse.json().catch(() => ({}));
    return body?.code === 0 ? 'navigated' : 'rejected';
  };

  let usedPassword = credentials.targetPassword;
  let outcome = await attemptSignIn(credentials.targetPassword);

  if (outcome === 'rejected' && credentials.fallbackDefaultPassword) {
    usedPassword = credentials.fallbackDefaultPassword;
    outcome = await attemptSignIn(credentials.fallbackDefaultPassword);
  }
  expect(outcome, `UI login failed for '${credentials.username}'`).toBe('navigated');

  await page.waitForURL(url => url.pathname !== '/login');

  if (new URL(page.url()).pathname === '/force-change-password') {
    const nextPassword =
      usedPassword === credentials.targetPassword
        ? credentials.rotatedPassword || credentials.targetPassword
        : credentials.targetPassword;
    await page.getByTestId('force-current-password').locator('input').fill(usedPassword);
    await page.getByTestId('force-new-password').locator('input').fill(nextPassword);
    await page.getByTestId('force-confirm-password').locator('input').fill(nextPassword);
    await page.getByTestId('force-password-submit').click();
    await page.waitForURL(url => url.pathname !== '/force-change-password');
  }
}

export async function login(page: Page): Promise<void> {
  await page.goto('/login');
  await submitLoginForm(page);
  await expect(page).toHaveURL('/');
}

/**
 * Token-only login for tests that need API access, or a seeded browser session, without driving the
 * form. Idempotently rotates built-in default credentials on first run so callers always receive an
 * unlocked token permitted to call business APIs.
 */
export async function apiLogin(
  request: APIRequestContext,
  options?: { apiBase?: string }
): Promise<string> {
  const client = createPlaywrightAuthClient(request, options?.apiBase);
  const session = await loginAndEnsurePasswordRotated(client, credentials);
  return session.token;
}
