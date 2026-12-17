<template>
  <div class="force-password-container">
    <section class="force-password-card" aria-label="强制修改初始密码">
      <div class="brand-lockup">
        <img :src="APP_LOGO" class="brand-mark" alt="" width="36" height="36" />
        <div class="brand-copy">
          <div class="brand-name">{{ APP_NAME }}</div>
          <div class="brand-sub">{{ APP_SUBTITLE }}</div>
        </div>
      </div>

      <div class="panel-head">
        <h1>修改初始密码</h1>
        <p>
          当前账号
          <strong>{{ authStore.currentUserName || '当前用户' }}</strong>
          需要完成密码修改后才能继续访问系统。
        </p>
      </div>

      <v-alert
        type="warning"
        variant="tonal"
        density="comfortable"
        class="security-alert"
        data-testid="force-password-alert"
      >
        检测到当前账号仍在使用默认初始密码或被要求重置密码。请先设置新的登录密码（至少 6
        位，且不能与当前密码或默认密码相同）。
      </v-alert>

      <v-form
        ref="formRef"
        v-model="formValid"
        class="password-form"
        @submit.prevent="submitPassword"
      >
        <v-text-field
          v-model="currentPassword"
          :type="showCurrentPassword ? 'text' : 'password'"
          :readonly="submitting"
          :rules="[requiredRule]"
          autocomplete="current-password"
          autocorrect="off"
          autocapitalize="none"
          spellcheck="false"
          enterkeyhint="next"
          label="当前密码"
          prepend-inner-icon="mdi-lock-outline"
          variant="outlined"
          density="comfortable"
          color="primary"
          data-testid="force-current-password"
        >
          <template #append-inner>
            <button
              type="button"
              class="password-toggle"
              :aria-pressed="showCurrentPassword"
              :aria-label="showCurrentPassword ? '隐藏当前密码' : '显示当前密码'"
              @click="showCurrentPassword = !showCurrentPassword"
            >
              <v-icon size="18">{{
                showCurrentPassword ? 'mdi-eye-off-outline' : 'mdi-eye-outline'
              }}</v-icon>
            </button>
          </template>
        </v-text-field>

        <v-text-field
          v-model="newPassword"
          :type="showNewPassword ? 'text' : 'password'"
          :readonly="submitting"
          :rules="[requiredRule, minLengthRule, diffFromCurrentRule]"
          autocomplete="new-password"
          autocorrect="off"
          autocapitalize="none"
          spellcheck="false"
          enterkeyhint="next"
          label="新密码"
          prepend-inner-icon="mdi-lock-reset"
          variant="outlined"
          density="comfortable"
          color="primary"
          data-testid="force-new-password"
        >
          <template #append-inner>
            <button
              type="button"
              class="password-toggle"
              :aria-pressed="showNewPassword"
              :aria-label="showNewPassword ? '隐藏新密码' : '显示新密码'"
              @click="showNewPassword = !showNewPassword"
            >
              <v-icon size="18">{{
                showNewPassword ? 'mdi-eye-off-outline' : 'mdi-eye-outline'
              }}</v-icon>
            </button>
          </template>
        </v-text-field>

        <v-text-field
          v-model="confirmPassword"
          :type="showConfirmPassword ? 'text' : 'password'"
          :readonly="submitting"
          :rules="[requiredRule, matchRule]"
          autocomplete="new-password"
          autocorrect="off"
          autocapitalize="none"
          spellcheck="false"
          enterkeyhint="done"
          label="确认新密码"
          prepend-inner-icon="mdi-lock-check-outline"
          variant="outlined"
          density="comfortable"
          color="primary"
          data-testid="force-confirm-password"
        >
          <template #append-inner>
            <button
              type="button"
              class="password-toggle"
              :aria-pressed="showConfirmPassword"
              :aria-label="showConfirmPassword ? '隐藏确认密码' : '显示确认密码'"
              @click="showConfirmPassword = !showConfirmPassword"
            >
              <v-icon size="18">{{
                showConfirmPassword ? 'mdi-eye-off-outline' : 'mdi-eye-outline'
              }}</v-icon>
            </button>
          </template>
        </v-text-field>

        <v-btn
          :disabled="submitting"
          :loading="submitting"
          block
          color="primary"
          size="large"
          type="submit"
          variant="flat"
          class="submit-btn"
          data-testid="force-password-submit"
        >
          确认修改并进入系统
        </v-btn>

        <v-btn
          :disabled="submitting"
          block
          variant="text"
          class="logout-btn"
          prepend-icon="mdi-logout"
          data-testid="force-password-logout"
          @click="handleLogout"
        >
          退出登录
        </v-btn>
      </v-form>
    </section>
  </div>
</template>

<script setup lang="ts">
  import { ref } from 'vue';
  import { useRoute, useRouter } from 'vue-router';
  import { useAuthStore } from '@/stores/auth';
  import { authService } from '@/service/auth-service';
  import { notify } from '@/stores/notifier';
  import { APP_LOGO, APP_NAME, APP_SUBTITLE } from '@/config/branding';
  import { resolveSafeRedirect } from '@/utils/auth-redirect';

  type ValidatableForm = { validate: () => Promise<{ valid: boolean }>; $el?: HTMLElement };

  const route = useRoute();
  const router = useRouter();
  const authStore = useAuthStore();

  const formRef = ref<ValidatableForm | null>(null);
  const formValid = ref(false);
  const submitting = ref(false);
  const currentPassword = ref('');
  const newPassword = ref('');
  const confirmPassword = ref('');
  const showCurrentPassword = ref(false);
  const showNewPassword = ref(false);
  const showConfirmPassword = ref(false);

  const requiredRule = (value: string) => !!value || '此项为必填项';
  const minLengthRule = (value: string) => (value || '').length >= 6 || '密码长度至少为 6 位';
  const diffFromCurrentRule = (value: string) =>
    !currentPassword.value || value !== currentPassword.value || '新密码不能与当前密码相同';
  const matchRule = (value: string) => value === newPassword.value || '两次密码输入不一致';

  const submitPassword = async () => {
    if (submitting.value) return;
    const result = await formRef.value?.validate();
    if (result && !result.valid) {
      const firstInvalid = formRef.value?.$el?.querySelector<HTMLElement>(
        '[aria-invalid="true"], .v-input--error input'
      );
      firstInvalid?.focus();
      return;
    }
    if (newPassword.value !== confirmPassword.value) {
      notify('两次密码输入不一致', 'warning');
      return;
    }
    submitting.value = true;
    try {
      const res = await authService.changePassword(currentPassword.value, newPassword.value);
      if (res?.code !== 0) {
        const message = res?.code === 403 ? '当前密码不正确' : res?.message || '修改密码失败';
        notify(message, 'error');
        return;
      }
      if (res.token) {
        authStore.setToken(res.token);
        authStore.setMustChangePassword(false);
        await authStore.loadCurrentUser();
        notify('密码修改成功，正在进入系统', 'success');
        await router.replace(resolveSafeRedirect(route.query.redirect));
      } else {
        authStore.logout();
        notify('密码修改成功，请使用新密码重新登录', 'success');
        await router.replace('/login');
      }
    } catch (error: any) {
      notify(error?.message || '修改密码失败', 'error');
    } finally {
      submitting.value = false;
    }
  };

  const handleLogout = async () => {
    try {
      await authService.logout();
    } catch {
      // Logout must always clear local state even if the server cannot be reached.
    } finally {
      authStore.logout();
      await router.replace('/login');
    }
  };
</script>

<style scoped>
  .force-password-container {
    min-height: 100vh;
    display: flex;
    align-items: center;
    justify-content: center;
    padding: 32px 16px;
    background:
      radial-gradient(circle at 18% 18%, rgba(var(--v-theme-primary), 0.14), transparent 42%),
      radial-gradient(circle at 82% 82%, rgba(var(--v-theme-warning), 0.1), transparent 46%),
      rgb(var(--v-theme-background));
  }

  .force-password-card {
    width: min(460px, 100%);
    padding: 36px 32px 28px;
    border-radius: 16px;
    border: 1px solid var(--ds-border-default);
    background: rgb(var(--v-theme-surface));
    box-shadow: 0 18px 48px rgba(2, 6, 23, 0.08);
  }

  .brand-lockup {
    display: inline-flex;
    align-items: center;
    gap: 10px;
    margin-bottom: 20px;
  }

  .brand-mark {
    width: 36px;
    height: 36px;
    border-radius: 10px;
  }

  .brand-name {
    font-size: 16px;
    font-weight: 700;
    color: rgb(var(--v-theme-on-surface));
  }

  .brand-sub {
    margin-top: 2px;
    font-size: 12px;
    color: var(--ds-text-3);
  }

  .panel-head h1 {
    margin: 0;
    font-size: 22px;
    font-weight: 600;
    color: rgb(var(--v-theme-on-surface));
  }

  .panel-head p {
    margin: 8px 0 16px;
    font-size: 13px;
    line-height: 1.6;
    color: var(--ds-text-2);
  }

  .security-alert {
    margin-bottom: 20px;
    font-size: 13px;
  }

  .password-form {
    display: flex;
    flex-direction: column;
    gap: 6px;
  }

  .password-toggle {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    padding: 4px;
    border: none;
    border-radius: var(--ds-radius-sm);
    background: transparent;
    color: var(--ds-text-2);
    cursor: pointer;
  }

  .password-toggle:hover {
    color: rgb(var(--v-theme-on-surface));
  }

  .submit-btn {
    margin-top: 12px;
    height: 46px;
    font-weight: 600;
    letter-spacing: 0;
  }

  .logout-btn {
    margin-top: 6px;
    color: var(--ds-text-2);
  }
</style>
