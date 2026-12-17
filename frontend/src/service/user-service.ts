import Requests from '@/utils/requests';

export interface SourceGrant {
  sourceId: number;
  sourceName: string;
  accessLevel: 'VIEW' | 'OPERATE';
}

export interface AccountUser {
  username: string;
  displayName?: string | null;
  email?: string | null;
  remark?: string | null;
  enabled: boolean;
  authorities: string[];
  grants?: SourceGrant[];
  createdAt?: string | null;
  lastLoginAt?: string | null;
  passwordChangedAt?: string | null;
  mustChangePassword?: boolean;
}

interface CreateUserPayload {
  username: string;
  password: string;
  enabled?: boolean;
  authority?: string;
  displayName?: string;
  email?: string;
  remark?: string;
}

interface UpdateUserPayload {
  password?: string;
  authority?: string;
  displayName?: string;
  email?: string;
  remark?: string;
}

class UserService {
  prefix = '/users';

  me(): Promise<AccountUser> {
    return Requests.get(`${this.prefix}/me`) as unknown as Promise<AccountUser>;
  }

  // Self-service: descriptive fields only. The endpoint ignores anything else by design.
  updateMe(payload: {
    displayName?: string;
    email?: string;
    remark?: string;
  }): Promise<AccountUser> {
    return Requests.put(`${this.prefix}/me`, payload) as unknown as Promise<AccountUser>;
  }

  grants(username: string): Promise<SourceGrant[]> {
    return Requests.get(
      `${this.prefix}/${encodeURIComponent(username)}/grants`
    ) as unknown as Promise<SourceGrant[]>;
  }

  replaceGrants(
    username: string,
    grants: Array<{ sourceId: number; accessLevel: 'VIEW' | 'OPERATE' }>
  ): Promise<SourceGrant[]> {
    return Requests.put(
      `${this.prefix}/${encodeURIComponent(username)}/grants`,
      grants
    ) as unknown as Promise<SourceGrant[]>;
  }

  list(): Promise<AccountUser[]> {
    return Requests.get(this.prefix) as unknown as Promise<AccountUser[]>;
  }

  create(payload: CreateUserPayload): Promise<AccountUser> {
    return Requests.post(this.prefix, payload) as unknown as Promise<AccountUser>;
  }

  update(username: string, payload: UpdateUserPayload): Promise<AccountUser> {
    return Requests.put(
      `${this.prefix}/${encodeURIComponent(username)}`,
      payload
    ) as unknown as Promise<AccountUser>;
  }

  delete(username: string): Promise<void> {
    return Requests.delete(
      `${this.prefix}/${encodeURIComponent(username)}`
    ) as unknown as Promise<void>;
  }

  enable(username: string): Promise<AccountUser> {
    return Requests.post(
      `${this.prefix}/${encodeURIComponent(username)}/enable`
    ) as unknown as Promise<AccountUser>;
  }

  disable(username: string): Promise<AccountUser> {
    return Requests.post(
      `${this.prefix}/${encodeURIComponent(username)}/disable`
    ) as unknown as Promise<AccountUser>;
  }
}

export default new UserService();
