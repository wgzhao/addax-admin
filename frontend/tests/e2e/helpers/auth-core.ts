export const SEEDED_DEFAULT_PASSWORDS: Record<string, string> = {
  admin: 'admin123',
  user: 'user123',
};

export const DEFAULT_ROTATED_E2E_PASSWORD = 'E2eAdmin!2026';

export interface E2eCredentials {
  username: string;
  targetPassword: string;
  fallbackDefaultPassword: string | null;
  rotatedPassword: string | null;
}

export interface AuthLoginApiResult {
  ok: boolean;
  status: number;
  code?: number;
  message?: string;
  token?: string | null;
  mustChangePassword?: boolean;
}

export interface ChangePasswordApiResult {
  ok: boolean;
  status: number;
  code?: number;
  message?: string;
  token?: string | null;
  mustChangePassword?: boolean;
}

export interface AuthApiClient {
  login(username: string, password: string): Promise<AuthLoginApiResult>;
  changePassword(
    token: string,
    currentPassword: string,
    newPassword: string
  ): Promise<ChangePasswordApiResult>;
}

export interface ResolvedAuthSession {
  token: string;
  passwordUsed: string;
  rotated: boolean;
}

export function isBuiltInDefaultPassword(password?: string | null): boolean {
  if (!password) {
    return false;
  }
  return Object.values(SEEDED_DEFAULT_PASSWORDS).includes(password);
}

/**
 * Resolves E2E login credentials in an idempotent way across fresh and already-rotated databases.
 *
 * - If E2E_PASSWORD is unset or still set to a built-in default (e.g. legacy E2E_PASSWORD=admin123),
 *   targetPassword defaults to E2E_ROTATED_PASSWORD (when non-default) or DEFAULT_ROTATED_E2E_PASSWORD,
 *   while fallbackDefaultPassword keeps the account's seeded default for first-run rotation.
 * - If E2E_PASSWORD is set to a custom non-default password, it is used directly as targetPassword
 *   and seeded accounts still fall back to their built-in default on a fresh database to rotate once.
 */
export function resolveE2eCredentials(
  env: Record<string, string | undefined> = process.env
): E2eCredentials {
  const username = env.E2E_USERNAME?.trim() || 'admin';
  const seededDefault = SEEDED_DEFAULT_PASSWORDS[username] ?? null;
  const rawEnvPassword = env.E2E_PASSWORD?.trim() || '';
  const rawRotatedPassword = env.E2E_ROTATED_PASSWORD?.trim() || '';

  const validRotated =
    rawRotatedPassword && !isBuiltInDefaultPassword(rawRotatedPassword) ? rawRotatedPassword : null;

  const targetPassword =
    rawEnvPassword && !isBuiltInDefaultPassword(rawEnvPassword)
      ? rawEnvPassword
      : validRotated || DEFAULT_ROTATED_E2E_PASSWORD;

  return {
    username,
    targetPassword,
    fallbackDefaultPassword:
      seededDefault && seededDefault !== targetPassword ? seededDefault : null,
    rotatedPassword: validRotated && validRotated !== targetPassword ? validRotated : null,
  };
}

/**
 * Logs in via API and guarantees the returned token is unlocked (mustChangePassword === false).
 *
 * First tries targetPassword so reruns on an already-rotated database complete in one request.
 * On a fresh database (401 on targetPassword), falls back to the seeded default password, rotates
 * it to targetPassword via /auth/change-password, and returns the refreshed token. Also handles a
 * concurrent worker completing the rotation between attempts.
 */
export async function loginAndEnsurePasswordRotated(
  client: AuthApiClient,
  credentials: E2eCredentials
): Promise<ResolvedAuthSession> {
  const primary = await client.login(credentials.username, credentials.targetPassword);
  if (primary.ok && primary.code === 0 && primary.token) {
    if (!primary.mustChangePassword) {
      return {
        token: primary.token,
        passwordUsed: credentials.targetPassword,
        rotated: false,
      };
    }
    if (!credentials.rotatedPassword) {
      throw new Error(
        `Account '${credentials.username}' requires a password change after login with target password. ` +
          'Set E2E_ROTATED_PASSWORD to a new non-default password or rotate the account password first.'
      );
    }
    return rotateAndExtractToken(
      client,
      credentials.username,
      primary.token,
      credentials.targetPassword,
      credentials.rotatedPassword
    );
  }

  if (primary.status === 401 && credentials.fallbackDefaultPassword) {
    const fallback = await client.login(credentials.username, credentials.fallbackDefaultPassword);
    if (fallback.ok && fallback.code === 0 && fallback.token) {
      if (!fallback.mustChangePassword) {
        return {
          token: fallback.token,
          passwordUsed: credentials.fallbackDefaultPassword,
          rotated: false,
        };
      }
      try {
        return await rotateAndExtractToken(
          client,
          credentials.username,
          fallback.token,
          credentials.fallbackDefaultPassword,
          credentials.targetPassword
        );
      } catch (rotationErr) {
        // Another parallel setup/worker may have rotated the seeded password concurrently.
        const retried = await client.login(credentials.username, credentials.targetPassword);
        if (retried.ok && retried.code === 0 && retried.token && !retried.mustChangePassword) {
          return {
            token: retried.token,
            passwordUsed: credentials.targetPassword,
            rotated: false,
          };
        }
        throw rotationErr;
      }
    }

    // Retry targetPassword once in case a concurrent worker finished rotating between the two calls.
    if (fallback.status === 401) {
      const retried = await client.login(credentials.username, credentials.targetPassword);
      if (retried.ok && retried.code === 0 && retried.token && !retried.mustChangePassword) {
        return {
          token: retried.token,
          passwordUsed: credentials.targetPassword,
          rotated: false,
        };
      }
    }

    throw new Error(
      `E2E login failed for '${credentials.username}' with both target and fallback default password ` +
        `(primary status=${primary.status}, fallback status=${fallback.status}: ${fallback.message || 'unknown error'})`
    );
  }

  throw new Error(
    `E2E login failed for '${credentials.username}' (status=${primary.status}, code=${primary.code ?? 'n/a'}): ` +
      (primary.message || 'unknown error')
  );
}

async function rotateAndExtractToken(
  client: AuthApiClient,
  username: string,
  initialToken: string,
  currentPassword: string,
  newPassword: string
): Promise<ResolvedAuthSession> {
  const changed = await client.changePassword(initialToken, currentPassword, newPassword);
  if (!changed.ok || changed.code !== 0) {
    throw new Error(
      `Failed to rotate default password for '${username}' ` +
        `(status=${changed.status}, code=${changed.code ?? 'n/a'}): ${changed.message || 'unknown error'}`
    );
  }
  if (changed.token) {
    return {
      token: changed.token,
      passwordUsed: newPassword,
      rotated: true,
    };
  }
  const relogin = await client.login(username, newPassword);
  if (!relogin.ok || relogin.code !== 0 || !relogin.token || relogin.mustChangePassword) {
    throw new Error(
      `Password rotated for '${username}', but follow-up login did not yield an active token ` +
        `(status=${relogin.status}, mustChangePassword=${String(relogin.mustChangePassword)})`
    );
  }
  return {
    token: relogin.token,
    passwordUsed: newPassword,
    rotated: true,
  };
}
