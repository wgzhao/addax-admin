import { describe, expect, it } from 'vitest';
import { resolveSafeRedirect } from '@/utils/auth-redirect';

describe('resolveSafeRedirect', () => {
  it('keeps same-origin absolute paths including query params', () => {
    expect(resolveSafeRedirect('/table?q=orders&page=2')).toBe('/table?q=orders&page=2');
    expect(resolveSafeRedirect('/account')).toBe('/account');
  });

  it('rejects off-site or non-relative redirect targets', () => {
    expect(resolveSafeRedirect('//evil.example.test/steal')).toBe('/');
    expect(resolveSafeRedirect('https://evil.example.test')).toBe('/');
    expect(resolveSafeRedirect('table')).toBe('/');
    expect(resolveSafeRedirect(undefined)).toBe('/');
  });

  it('rejects auth entry routes to prevent redirect loops', () => {
    expect(resolveSafeRedirect('/login')).toBe('/');
    expect(resolveSafeRedirect('/login?redirect=/table')).toBe('/');
    expect(resolveSafeRedirect('/force-change-password')).toBe('/');
    expect(resolveSafeRedirect('/force-change-password?redirect=/table')).toBe('/');
  });
});
