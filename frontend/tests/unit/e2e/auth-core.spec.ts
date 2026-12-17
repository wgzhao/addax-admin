import { describe, expect, it, vi } from 'vitest';
import {
  DEFAULT_ROTATED_E2E_PASSWORD,
  isBuiltInDefaultPassword,
  loginAndEnsurePasswordRotated,
  resolveE2eCredentials,
  type AuthApiClient,
} from '../../e2e/helpers/auth-core';

describe('e2e auth-core helper', () => {
  describe('resolveE2eCredentials', () => {
    it('defaults to rotating admin from admin123 to DEFAULT_ROTATED_E2E_PASSWORD', () => {
      const creds = resolveE2eCredentials({});
      expect(creds).toEqual({
        username: 'admin',
        targetPassword: DEFAULT_ROTATED_E2E_PASSWORD,
        fallbackDefaultPassword: 'admin123',
        rotatedPassword: null,
      });
    });

    it('treats legacy E2E_PASSWORD=admin123 as requiring rotation to a non-default target', () => {
      const creds = resolveE2eCredentials({
        E2E_USERNAME: 'admin',
        E2E_PASSWORD: 'admin123',
      });
      expect(creds.targetPassword).toBe(DEFAULT_ROTATED_E2E_PASSWORD);
      expect(creds.fallbackDefaultPassword).toBe('admin123');
      expect(isBuiltInDefaultPassword(creds.targetPassword)).toBe(false);
    });

    it('honors explicit E2E_ROTATED_PASSWORD when E2E_PASSWORD is unset or default', () => {
      const creds = resolveE2eCredentials({
        E2E_USERNAME: 'admin',
        E2E_PASSWORD: 'admin123',
        E2E_ROTATED_PASSWORD: 'CustomRotated#99',
      });
      expect(creds.targetPassword).toBe('CustomRotated#99');
      expect(creds.fallbackDefaultPassword).toBe('admin123');
      expect(creds.rotatedPassword).toBeNull();
    });

    it('uses custom non-default E2E_PASSWORD directly while keeping seeded fallback for admin', () => {
      const creds = resolveE2eCredentials({
        E2E_USERNAME: 'admin',
        E2E_PASSWORD: 'MyStrongPass#2026',
      });
      expect(creds).toEqual({
        username: 'admin',
        targetPassword: 'MyStrongPass#2026',
        fallbackDefaultPassword: 'admin123',
        rotatedPassword: null,
      });
    });

    it('omits seeded fallback for non-seeded custom usernames', () => {
      const creds = resolveE2eCredentials({
        E2E_USERNAME: 'qa_operator',
        E2E_PASSWORD: 'QaSecret#2026',
      });
      expect(creds).toEqual({
        username: 'qa_operator',
        targetPassword: 'QaSecret#2026',
        fallbackDefaultPassword: null,
        rotatedPassword: null,
      });
    });
  });

  describe('loginAndEnsurePasswordRotated', () => {
    it('rotates default password once on a fresh database and returns the refreshed token', async () => {
      const client: AuthApiClient = {
        login: vi
          .fn()
          .mockResolvedValueOnce({ ok: false, status: 401, code: 401, message: 'bad creds' })
          .mockResolvedValueOnce({
            ok: true,
            status: 200,
            code: 0,
            token: 'tok-initial',
            mustChangePassword: true,
          }),
        changePassword: vi.fn().mockResolvedValueOnce({
          ok: true,
          status: 200,
          code: 0,
          token: 'tok-rotated',
          mustChangePassword: false,
        }),
      };

      const creds = resolveE2eCredentials({});
      const session = await loginAndEnsurePasswordRotated(client, creds);

      expect(session).toEqual({
        token: 'tok-rotated',
        passwordUsed: DEFAULT_ROTATED_E2E_PASSWORD,
        rotated: true,
      });
      expect(client.login).toHaveBeenNthCalledWith(1, 'admin', DEFAULT_ROTATED_E2E_PASSWORD);
      expect(client.login).toHaveBeenNthCalledWith(2, 'admin', 'admin123');
      expect(client.changePassword).toHaveBeenCalledWith(
        'tok-initial',
        'admin123',
        DEFAULT_ROTATED_E2E_PASSWORD
      );
    });

    it('signs in directly on subsequent runs without calling change-password', async () => {
      const client: AuthApiClient = {
        login: vi.fn().mockResolvedValueOnce({
          ok: true,
          status: 200,
          code: 0,
          token: 'tok-existing',
          mustChangePassword: false,
        }),
        changePassword: vi.fn(),
      };

      const creds = resolveE2eCredentials({});
      const session = await loginAndEnsurePasswordRotated(client, creds);

      expect(session).toEqual({
        token: 'tok-existing',
        passwordUsed: DEFAULT_ROTATED_E2E_PASSWORD,
        rotated: false,
      });
      expect(client.login).toHaveBeenCalledTimes(1);
      expect(client.changePassword).not.toHaveBeenCalled();
    });

    it('recovers when a concurrent worker rotates the default password between login attempts', async () => {
      const client: AuthApiClient = {
        login: vi
          .fn()
          .mockResolvedValueOnce({ ok: false, status: 401, code: 401, message: 'stale' })
          .mockResolvedValueOnce({ ok: false, status: 401, code: 401, message: 'already rotated' })
          .mockResolvedValueOnce({
            ok: true,
            status: 200,
            code: 0,
            token: 'tok-after-race',
            mustChangePassword: false,
          }),
        changePassword: vi.fn(),
      };

      const session = await loginAndEnsurePasswordRotated(client, resolveE2eCredentials({}));

      expect(session).toEqual({
        token: 'tok-after-race',
        passwordUsed: DEFAULT_ROTATED_E2E_PASSWORD,
        rotated: false,
      });
      expect(client.login).toHaveBeenCalledTimes(3);
    });

    it('rotates an explicitly flagged non-default account when E2E_ROTATED_PASSWORD is supplied', async () => {
      const client: AuthApiClient = {
        login: vi.fn().mockResolvedValueOnce({
          ok: true,
          status: 200,
          code: 0,
          token: 'tok-temp',
          mustChangePassword: true,
        }),
        changePassword: vi.fn().mockResolvedValueOnce({
          ok: true,
          status: 200,
          code: 0,
          token: 'tok-final',
          mustChangePassword: false,
        }),
      };

      const creds = resolveE2eCredentials({
        E2E_USERNAME: 'ops',
        E2E_PASSWORD: 'TempPassword1',
        E2E_ROTATED_PASSWORD: 'FinalPassword2',
      });
      const session = await loginAndEnsurePasswordRotated(client, creds);

      expect(session).toEqual({
        token: 'tok-final',
        passwordUsed: 'FinalPassword2',
        rotated: true,
      });
      expect(client.changePassword).toHaveBeenCalledWith(
        'tok-temp',
        'TempPassword1',
        'FinalPassword2'
      );
    });

    it('fails fast with an actionable error when custom account fails or lacks rotated target', async () => {
      const wrongCredsClient: AuthApiClient = {
        login: vi.fn().mockResolvedValueOnce({
          ok: false,
          status: 401,
          code: 401,
          message: '账号或密码不正确',
        }),
        changePassword: vi.fn(),
      };
      await expect(
        loginAndEnsurePasswordRotated(
          wrongCredsClient,
          resolveE2eCredentials({ E2E_USERNAME: 'qa', E2E_PASSWORD: 'WrongPassword1' })
        )
      ).rejects.toThrow("E2E login failed for 'qa'");
      expect(wrongCredsClient.login).toHaveBeenCalledTimes(1);

      const flaggedClient: AuthApiClient = {
        login: vi.fn().mockResolvedValueOnce({
          ok: true,
          status: 200,
          code: 0,
          token: 'tok-locked',
          mustChangePassword: true,
        }),
        changePassword: vi.fn(),
      };
      await expect(
        loginAndEnsurePasswordRotated(
          flaggedClient,
          resolveE2eCredentials({ E2E_USERNAME: 'qa', E2E_PASSWORD: 'TempPassword1' })
        )
      ).rejects.toThrow('E2E_ROTATED_PASSWORD');
    });
  });
});
