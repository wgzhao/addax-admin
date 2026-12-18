// Helpers for the reader/writer plugin config fields and credential-free UI contract:
// pretty-print stored JSON, parse/validate edited text, and detect disallowed sensitive keys
// matching backend AuditSanitizer.isSensitiveKey.

/** Request-only sentinel sent to retain a stored password; never shown in UI or responses. */
export const PASS_SENTINEL = '**UNCHANGED**';

export const toJsonText = (value: unknown): string => {
  if (value === null || value === undefined || value === '') return '';
  if (typeof value === 'string') {
    try {
      return JSON.stringify(JSON.parse(value), null, 2);
    } catch {
      return value;
    }
  }
  try {
    return JSON.stringify(value, null, 2);
  } catch {
    return '';
  }
};

export const parseJsonObjectOrNull = (
  value: string,
  fieldName: string
): Record<string, unknown> | null => {
  const raw = value.trim();
  if (!raw) return null;
  let parsed: unknown;
  try {
    parsed = JSON.parse(raw);
  } catch {
    throw new Error(`${fieldName} 不是合法 JSON`);
  }
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
    throw new Error(`${fieldName} 必须为 JSON 对象`);
  }
  return parsed as Record<string, unknown>;
};

export const isSensitivePluginKey = (key: string): boolean => {
  if (!key) return false;
  const normalized = key.replace(/[_-]/g, '').toLowerCase();
  if (normalized === 'hasstoredpassword') return false;
  return (
    normalized === 'pass' ||
    normalized === 'pwd' ||
    normalized === 'passwd' ||
    normalized.endsWith('token') ||
    normalized.endsWith('password') ||
    normalized.endsWith('passwd') ||
    normalized.endsWith('secret') ||
    normalized.endsWith('secretkey') ||
    normalized.endsWith('credential') ||
    normalized.endsWith('privatekey') ||
    normalized.endsWith('accesskey') ||
    normalized === 'authorization' ||
    normalized === 'cookie'
  );
};

export const findSensitivePluginKeyPaths = (value: unknown, rootName = ''): string[] => {
  const paths: string[] = [];
  const walk = (node: unknown, prefix: string) => {
    if (node === null || node === undefined || typeof node !== 'object') return;
    if (Array.isArray(node)) {
      node.forEach((item, index) => walk(item, `${prefix}[${index}]`));
      return;
    }
    for (const [key, child] of Object.entries(node as Record<string, unknown>)) {
      const nextPath = prefix ? `${prefix}.${key}` : key;
      if (isSensitivePluginKey(key)) {
        paths.push(nextPath);
      } else {
        walk(child, nextPath);
      }
    }
  };
  walk(value, rootName);
  return paths;
};

export const findSensitivePluginKeyPathsFromText = (text: string, rootName = ''): string[] => {
  const raw = (text || '').trim();
  if (!raw) return [];
  try {
    const parsed = JSON.parse(raw);
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return [];
    return findSensitivePluginKeyPaths(parsed, rootName);
  } catch {
    return [];
  }
};

// Vuetify rule: empty is fine, otherwise the value must parse as a JSON object
export const jsonObjectOrEmpty = (v: unknown) => {
  if (v === null || v === undefined || v === '') return true;
  try {
    const parsed = JSON.parse(String(v));
    return (!!parsed && typeof parsed === 'object' && !Array.isArray(parsed)) || '必须为 JSON 对象';
  } catch {
    return '请输入合法 JSON';
  }
};

export const noSensitivePluginKeysRule = (rootName: string) => (v: unknown) => {
  if (v === null || v === undefined || v === '') return true;
  const paths = findSensitivePluginKeyPathsFromText(String(v), rootName);
  if (paths.length === 0) return true;
  return `禁止包含敏感凭据键 [${paths.join(', ')}]：密码等敏感凭据只能填在采集源或目标端配置中`;
};

/** Canonicalizes a plain object recursively by sorting keys so Map equality ignores key order. */
export const canonicalizeJsonValue = (value: unknown): unknown => {
  if (value === null || value === undefined || typeof value !== 'object') return value;
  if (Array.isArray(value)) return value.map(canonicalizeJsonValue);
  const sorted: Record<string, unknown> = {};
  for (const key of Object.keys(value as Record<string, unknown>).sort()) {
    sorted[key] = canonicalizeJsonValue((value as Record<string, unknown>)[key]);
  }
  return sorted;
};
