import Requests from '@/utils/requests';
import User from '@/types/user';

export interface LoginResponse {
  code: number;
  message: string;
  data: string | null;
  mustChangePassword?: boolean;
}

export interface ChangePasswordResponse {
  code: number;
  message: string;
  data: string | null;
  token?: string | null;
  mustChangePassword?: boolean;
}

class AuthService {
  login(user: User): Promise<LoginResponse> {
    return Requests.post<LoginResponse>('/auth/login', {
      username: user.username,
      password: user.password,
    });
  }

  logout() {
    return Requests.post('/auth/logout');
  }

  register(user: User) {
    return Requests.post('/auth/register', {
      username: user.username,
      password: user.password,
    });
  }

  changePassword(currentPassword: string, newPassword: string): Promise<ChangePasswordResponse> {
    return Requests.post<ChangePasswordResponse>('/auth/change-password', {
      currentPassword,
      newPassword,
    });
  }
}

export const authService = new AuthService();

export default new AuthService();
