<template>
  <v-form ref="form" fast-fail class="add-source-form" @submit.prevent="save">
    <v-card class="add-source-card source-editor-card">
      <div class="ds-dialog-head source-dialog-head">
        <span class="ds-dialog-icon"><v-icon size="20">mdi-database-cog-outline</v-icon></span>
        <div class="ds-dialog-heading">
          <h2 class="ds-dialog-title">{{ dialogTitle }}</h2>
        </div>
        <v-btn icon="mdi-close" variant="text" size="small" aria-label="关闭" @click="close" />
      </div>

      <v-divider />

      <v-card-text class="ds-dialog-body add-source-body">
        <div class="dialog-grid">
          <section id="section-basic" class="source-section">
            <header class="section-head">
              <span class="source-section__icon">
                <v-icon size="16">mdi-card-account-details-outline</v-icon>
              </span>
              <div class="section-heading">
                <h3>基本信息</h3>
                <p>标识、调度日历与运行并发</p>
              </div>
            </header>

            <div class="field-grid">
              <div class="field">
                <label class="field-label" for="src-name">采集名称</label>
                <v-text-field
                  id="src-name"
                  v-model="sourceItem.name"
                  placeholder="例如：巨源资讯"
                  :rules="[requiredRule]"
                  variant="outlined"
                  density="compact"
                  hide-details="auto"
                />
              </div>

              <div class="field">
                <label class="field-label" for="src-start">采集时间</label>
                <v-text-field
                  id="src-start"
                  v-model="sourceItem.startAt"
                  placeholder="HH:mm 或 HH:mm:ss"
                  :rules="[timeFormatRule]"
                  :error-messages="timeError"
                  variant="outlined"
                  density="compact"
                  hide-details="auto"
                />
                <p class="field-help">留空时使用系统默认调度时间</p>
              </div>

              <div class="field">
                <label class="field-label" for="src-calendar">采集日历</label>
                <v-select
                  id="src-calendar"
                  v-model="sourceItem.calendar"
                  :items="calendarOptions"
                  item-title="label"
                  item-value="value"
                  variant="outlined"
                  density="compact"
                  hide-details="auto"
                  placeholder="自然日"
                />
                <p class="field-help">决定哪些日期触发采集，默认自然日</p>
              </div>

              <div class="field">
                <label class="field-label" for="src-concurrency">最大并发数</label>
                <v-text-field
                  id="src-concurrency"
                  v-model.number="sourceItem.maxConcurrency"
                  type="number"
                  min="1"
                  placeholder="默认 10"
                  variant="outlined"
                  density="compact"
                  hide-details="auto"
                />
                <p class="field-help">留空则使用系统默认值</p>
              </div>

              <div class="field">
                <span class="field-label">启用状态</span>
                <div class="switch-row">
                  <v-switch
                    v-model="sourceItem.enabled"
                    color="primary"
                    hide-details
                    density="compact"
                    inset
                    :label="sourceItem.enabled ? '已启用调度' : '已禁用调度'"
                  />
                </div>
                <p class="field-help">禁用后不再参与调度，历史配置保留</p>
              </div>
            </div>
          </section>

          <section id="section-quality" class="source-section source-section--wide">
            <header class="section-head">
              <span class="source-section__icon">
                <v-icon size="16">mdi-chart-box-outline</v-icon>
              </span>
              <div class="section-heading">
                <h3>数据质量阈值</h3>
                <p>数据洞察按采集源判定异常；留空使用平台默认（2% / 40% / 40% / 2 天）</p>
              </div>
            </header>

            <div class="field-grid">
              <div class="field">
                <label class="field-label" for="src-low-rate">低变化率阈值(%)</label>
                <v-text-field
                  id="src-low-rate"
                  v-model.number="sourceItem.insightConfig.lowRate"
                  type="number"
                  min="0"
                  placeholder="默认 2"
                  :rules="[rateRule]"
                  variant="outlined"
                  density="compact"
                  hide-details="auto"
                />
                <p class="field-help">变化率大于 0 且低于该值视为低变化</p>
              </div>

              <div class="field">
                <label class="field-label" for="src-high-rate">高变化率阈值(%)</label>
                <v-text-field
                  id="src-high-rate"
                  v-model.number="sourceItem.insightConfig.highRate"
                  type="number"
                  min="0"
                  placeholder="默认 40"
                  :rules="[rateRule]"
                  variant="outlined"
                  density="compact"
                  hide-details="auto"
                />
                <p class="field-help">变化率高于该值视为高变化</p>
              </div>

              <div class="field">
                <label class="field-label" for="src-time-rate">耗时变动率阈值(%)</label>
                <v-text-field
                  id="src-time-rate"
                  v-model.number="sourceItem.insightConfig.timeRate"
                  type="number"
                  min="0"
                  placeholder="默认 40"
                  :rules="[rateRule]"
                  variant="outlined"
                  density="compact"
                  hide-details="auto"
                />
                <p class="field-help">采集耗时变动超过该值视为异常</p>
              </div>

              <div class="field">
                <label class="field-label" for="src-min-days">最少有记录天数</label>
                <v-text-field
                  id="src-min-days"
                  v-model.number="sourceItem.insightConfig.minDays"
                  type="number"
                  min="1"
                  placeholder="默认 2"
                  :rules="[minDaysRule]"
                  variant="outlined"
                  density="compact"
                  hide-details="auto"
                />
                <p class="field-help">窗口内至少多少天有记录才参与趋势判定</p>
              </div>
            </div>
          </section>

          <section id="section-connection" class="source-section source-section--connection">
            <header class="section-head">
              <span class="source-section__icon">
                <v-icon size="16">mdi-lan-connect</v-icon>
              </span>
              <div class="section-heading">
                <h3>连接信息</h3>
                <p>数据库地址与访问凭据</p>
              </div>
              <v-btn
                class="connection-test"
                variant="tonal"
                size="small"
                prepend-icon="mdi-lan-connect"
                :loading="testingConnection"
                :aria-busy="testingConnection"
                :disabled="
                  mode === 'detail' ||
                  requiresPasswordReentry ||
                  authPairMismatch ||
                  (isJdbc && !sourceItem.url)
                "
                @click="testConnect"
              >
                测试连接
              </v-btn>
            </header>

            <div class="field-grid">
              <div class="field span-2">
                <label class="field-label" for="src-type">连接类型</label>
                <v-select
                  id="src-type"
                  v-model="connectType"
                  :items="connectTypeOptions"
                  item-title="label"
                  item-value="value"
                  :disabled="mode !== 'add'"
                  variant="outlined"
                  density="compact"
                  hide-details="auto"
                />
              </div>

              <div v-if="isJdbc" class="field span-2">
                <label class="field-label" for="src-url">JDBC 连接地址</label>
                <v-text-field
                  id="src-url"
                  v-model="sourceItem.url"
                  placeholder="jdbc:hive2://host:port"
                  :rules="[requiredRule]"
                  variant="outlined"
                  density="compact"
                  hide-details="auto"
                />
                <p class="field-hint">账号和密码请填写在下方的独立字段，不要写进连接串</p>
              </div>

              <template v-else-if="isMongo">
                <div class="field span-2">
                  <label class="field-label" for="src-mongo-address">MongoDB 地址</label>
                  <v-text-field
                    id="src-mongo-address"
                    v-model="mongoAddress"
                    placeholder="host1:27017,host2:27017"
                    :rules="[requiredRule]"
                    variant="outlined"
                    density="compact"
                    hide-details="auto"
                  />
                  <p class="field-hint">不支持 mongodb+srv://，请填写具体的 host:port</p>
                </div>
                <div class="field">
                  <label class="field-label" for="src-mongo-db">数据库</label>
                  <v-text-field
                    id="src-mongo-db"
                    v-model="mongoDatabase"
                    placeholder="orders"
                    :rules="[requiredRule]"
                    variant="outlined"
                    density="compact"
                    hide-details="auto"
                  />
                </div>
                <div class="field">
                  <label class="field-label" for="src-mongo-authdb">认证库 authDb</label>
                  <v-text-field
                    id="src-mongo-authdb"
                    v-model="mongoAuthDb"
                    placeholder="admin"
                    variant="outlined"
                    density="compact"
                    hide-details="auto"
                  />
                </div>
                <div class="field span-2">
                  <label class="field-label" for="src-mongo-options">高级选项 (JSON)</label>
                  <v-textarea
                    id="src-mongo-options"
                    v-model="mongoOptions"
                    placeholder='{"tls":"true"}'
                    variant="outlined"
                    density="compact"
                    rows="2"
                    hide-details="auto"
                  />
                </div>
              </template>

              <template v-else>
                <div class="field span-2">
                  <label class="field-label" for="src-es-endpoints">Elasticsearch 地址</label>
                  <v-text-field
                    id="src-es-endpoints"
                    v-model="esEndpoints"
                    placeholder="http://es1:9200,http://es2:9200"
                    :rules="[requiredRule]"
                    variant="outlined"
                    density="compact"
                    hide-details="auto"
                  />
                  <p class="field-hint">
                    一个或多个 http(s)://host:port，逗号分隔；采集任务使用第一个地址
                  </p>
                </div>
                <div class="field span-2">
                  <label class="field-label" for="src-es-options">高级选项 (JSON)</label>
                  <v-textarea
                    id="src-es-options"
                    v-model="esOptions"
                    placeholder='{"insecureSkipVerify":"true"}'
                    variant="outlined"
                    density="compact"
                    rows="2"
                    hide-details="auto"
                  />
                  <p class="field-hint">
                    支持
                    insecureSkipVerify、connectTimeoutMs、readTimeoutMs、scroll、batchSize、searchType、multiThread、compression、discovery
                  </p>
                </div>
              </template>

              <v-alert
                v-if="readerPluginMissing"
                type="warning"
                variant="tonal"
                density="compact"
                class="span-2"
              >
                Addax 未安装 {{ readerPluginMissing }} 插件，任务运行会失败；请先把插件放入 Addax 的
                plugin/reader 目录。
              </v-alert>

              <div class="field">
                <label class="field-label" for="src-user">用户名</label>
                <v-text-field
                  id="src-user"
                  v-model="sourceItem.username"
                  :error-messages="authPairMismatch && !hasUsername ? [AUTH_PAIR_MESSAGE] : []"
                  variant="outlined"
                  density="compact"
                  autocomplete="off"
                  hide-details="auto"
                />
              </div>

              <div class="field">
                <div class="field-label-row">
                  <label class="field-label" for="src-pass">密码</label>
                  <v-btn
                    v-if="mode === 'edit' && hasNewPassword"
                    size="x-small"
                    variant="text"
                    color="primary"
                    class="password-revert-btn"
                    @click="revertPasswordEdit"
                  >
                    撤销修改
                  </v-btn>
                </div>
                <v-text-field
                  id="src-pass"
                  v-model="sourceItem.pass"
                  :type="hasNewPassword && showPassword ? 'text' : 'password'"
                  :placeholder="passwordPlaceholder"
                  :error-messages="passwordErrorMessages"
                  variant="outlined"
                  density="compact"
                  autocomplete="new-password"
                  :append-inner-icon="
                    hasNewPassword
                      ? showPassword
                        ? 'mdi-eye-off-outline'
                        : 'mdi-eye-outline'
                      : undefined
                  "
                  hide-details="auto"
                  @click:append-inner="togglePasswordVisibility"
                />
                <p class="password-security-hint">出于安全考虑不回显已保存密码</p>
              </div>
            </div>

            <div class="connection-support">
              <div
                v-if="connectionState"
                class="connection-result"
                :class="connectionState.ok ? 'connection-result--ok' : 'connection-result--fail'"
                role="status"
                aria-live="polite"
              >
                <v-icon size="16">
                  {{ connectionState.ok ? 'mdi-check-circle-outline' : 'mdi-alert-circle-outline' }}
                </v-icon>
                <span>{{ connectionState.text }}</span>
                <v-btn
                  v-if="!connectionState.ok && !requiresPasswordReentry && !authPairMismatch"
                  size="x-small"
                  variant="text"
                  @click="testConnect"
                >
                  重试
                </v-btn>
              </div>
              <div
                class="credential-test-hint"
                :class="{
                  'credential-test-hint--warn': requiresPasswordReentry || authPairMismatch,
                }"
              >
                <v-icon size="15">
                  {{
                    requiresPasswordReentry || authPairMismatch
                      ? 'mdi-alert-circle-outline'
                      : 'mdi-shield-key-outline'
                  }}
                </v-icon>
                <span>{{ testCredentialHint }}</span>
              </div>
            </div>
          </section>

          <section id="section-remark" class="source-section source-section--wide">
            <header class="section-head">
              <span class="source-section__icon">
                <v-icon size="16">mdi-text-box-outline</v-icon>
              </span>
              <div class="section-heading">
                <h3>备注</h3>
                <p>记录用途、负责人或维护注意事项</p>
              </div>
            </header>
            <v-textarea
              v-model="sourceItem.remark"
              placeholder="补充该采集源的用途、负责人或注意事项"
              auto-grow
              rows="2"
              variant="outlined"
              density="compact"
              hide-details
            />
          </section>
        </div>
      </v-card-text>

      <v-card-actions class="ds-dialog-actions">
        <v-spacer />
        <v-btn variant="text" @click="close">取消</v-btn>
        <v-btn
          v-if="mode === 'add' || mode === 'edit'"
          type="submit"
          color="primary"
          variant="flat"
          :disabled="submitDisabled"
        >
          {{ submitLabel }}
        </v-btn>
      </v-card-actions>
    </v-card>
  </v-form>
</template>

<script setup lang="ts">
  import { ref, computed, watch, onMounted } from 'vue';
  import { notify } from '@/stores/notifier';
  import sourceService from '@/service/source-service';
  import {
    EsConnectConfig,
    EtlSource,
    MongoConnectConfig,
    SourceTypeDescriptor,
  } from '@/types/database';
  import { PASS_SENTINEL } from '@/utils/json-plugin';

  const PASSWORD_REENTRY_MESSAGE = '地址或账号已变更，请重新输入密码后才能保存或测试';
  const AUTH_PAIR_MESSAGE = '用户名与密码必须同时填写或同时留空';

  const props = defineProps({
    sid: Number,
    mode: String,
    cloneData: Object,
  });

  const form = ref<any>(null);
  const showPassword = ref(false);
  const hasStoredPassword = ref(false);
  const initialManagedSignature = ref('');
  const testingConnection = ref(false);
  const connectionState = ref<{ ok: boolean; text: string } | null>(null);
  const dirty = ref(false);

  const connectType = ref<'RDBMS' | 'MONGODB' | 'ELASTICSEARCH'>('RDBMS');
  const connectTypeOptions = [
    { label: '关系型数据库 (JDBC)', value: 'RDBMS' },
    { label: 'MongoDB', value: 'MONGODB' },
    { label: 'Elasticsearch', value: 'ELASTICSEARCH' },
  ];
  const mongoAddress = ref('');
  const mongoDatabase = ref('');
  const mongoAuthDb = ref('admin');
  const mongoOptions = ref('{}');
  const esEndpoints = ref('');
  const esOptions = ref('{}');
  const sourceTypes = ref<SourceTypeDescriptor[]>([]);
  const isMongo = computed(() => connectType.value === 'MONGODB');
  const isEs = computed(() => connectType.value === 'ELASTICSEARCH');
  const isJdbc = computed(() => !isMongo.value && !isEs.value);
  const readerPluginMissing = computed(() => {
    if (isJdbc.value) return null;
    const descriptor = sourceTypes.value.find(type => type.type === connectType.value);
    if (descriptor?.readerPluginInstalled !== false) return null;
    return (
      descriptor?.capabilities?.readerPlugin ||
      (isMongo.value ? 'mongodbreader' : 'elasticsearchreader')
    );
  });

  const syncConnectForm = () => {
    if (sourceItem.value.dbType === 'mongodb') {
      connectType.value = 'MONGODB';
      const config = sourceItem.value.connectConfig as MongoConnectConfig | null | undefined;
      mongoAddress.value = (config?.address ?? []).join(',');
      mongoDatabase.value = config?.database ?? '';
      mongoAuthDb.value = config?.authDb ?? 'admin';
      mongoOptions.value = JSON.stringify(config?.options ?? {}, null, 2);
      return;
    }
    if (sourceItem.value.dbType === 'elasticsearch') {
      connectType.value = 'ELASTICSEARCH';
      const config = sourceItem.value.connectConfig as EsConnectConfig | null | undefined;
      esEndpoints.value = (config?.endpoints ?? []).join(',');
      esOptions.value = JSON.stringify(config?.options ?? {}, null, 2);
      return;
    }
    connectType.value = 'RDBMS';
  };

  const buildMongoConfig = (): MongoConnectConfig => {
    const address = mongoAddress.value
      .split(',')
      .map(item => item.trim())
      .filter(Boolean);
    if (address.length === 0) throw new Error('请填写 MongoDB 地址');
    if (!mongoDatabase.value.trim()) throw new Error('请填写 MongoDB 数据库');
    let options: Record<string, string> = {};
    try {
      options = JSON.parse(mongoOptions.value || '{}');
    } catch {
      throw new Error('MongoDB 高级选项不是合法 JSON');
    }
    return {
      address,
      database: mongoDatabase.value.trim(),
      authDb: mongoAuthDb.value.trim() || 'admin',
      options,
    };
  };

  const buildEsConfig = (): EsConnectConfig => {
    const endpoints = esEndpoints.value
      .split(',')
      .map(item => item.trim())
      .filter(Boolean);
    if (endpoints.length === 0) throw new Error('请填写 Elasticsearch 地址');
    let options: Record<string, string> = {};
    try {
      options = JSON.parse(esOptions.value || '{}');
    } catch {
      throw new Error('Elasticsearch 高级选项不是合法 JSON');
    }
    return { endpoints, options };
  };

  const applyConnectConfig = () => {
    if (isMongo.value) {
      const config = buildMongoConfig();
      sourceItem.value.dbType = 'mongodb';
      sourceItem.value.connectConfig = config;
      // Credential-free display URL; the backend canonicalizes it on save.
      sourceItem.value.url = `mongodb://${config.address.join(',')}/${config.database}`;
      return;
    }
    if (isEs.value) {
      const config = buildEsConfig();
      sourceItem.value.dbType = 'elasticsearch';
      sourceItem.value.connectConfig = config;
      // Credential-free display URL; the backend canonicalizes it on save.
      sourceItem.value.url = config.endpoints.join(',');
      return;
    }
    // Let the backend infer the concrete JDBC dialect from the URL.
    sourceItem.value.dbType = undefined;
    sourceItem.value.connectConfig = null;
  };

  const defaultSourceItem: EtlSource = {
    id: 0,
    name: '',
    url: '',
    username: '',
    pass: '',
    startAt: '',
    calendar: '',
    prerequisite: '',
    preScript: '',
    remark: '',
    enabled: true,
    maxConcurrency: 10,
    insightConfig: { lowRate: 2, highRate: 40, timeRate: 40, minDays: 2 },
  };

  const sourceItem = ref<EtlSource>({ ...defaultSourceItem });

  const dialogTitle = computed(() => {
    if (props.mode === 'edit') return '编辑采集源';
    if (props.mode === 'detail') return '采集源详情';
    return '新增采集源';
  });

  const hasNewPassword = computed(() =>
    Boolean(sourceItem.value.pass && sourceItem.value.pass.length > 0)
  );

  const currentManagedSignature = () => {
    const username = (sourceItem.value.username || '').trim();
    if (isMongo.value) {
      const address = mongoAddress.value
        .split(',')
        .map(item => item.trim())
        .filter(Boolean);
      const authDb = (mongoAuthDb.value || '').trim() || (mongoDatabase.value || '').trim();
      return JSON.stringify({ type: 'MONGODB', username, address, authDb });
    }
    if (isEs.value) {
      const endpoints = esEndpoints.value
        .split(',')
        .map(item => item.trim().replace(/\/$/, '').toLowerCase())
        .filter(Boolean);
      return JSON.stringify({ type: 'ELASTICSEARCH', username, endpoints });
    }
    return JSON.stringify({
      type: 'RDBMS',
      username,
      url: (sourceItem.value.url || '').trim(),
    });
  };

  const managedFieldsChanged = computed(
    () =>
      props.mode === 'edit' &&
      initialManagedSignature.value !== '' &&
      currentManagedSignature() !== initialManagedSignature.value
  );

  // Strict unlock condition: only typing a non-empty new password clears the guard.
  const requiresPasswordReentry = computed(
    () =>
      props.mode === 'edit' &&
      hasStoredPassword.value &&
      managedFieldsChanged.value &&
      !hasNewPassword.value
  );

  const hasUsername = computed(() => Boolean((sourceItem.value.username || '').trim()));

  // Matches backend MongoConnectConfig.validate / EsConnectConfig.validate: username and password
  // must either both be provided or both be blank. On edit with an unchanged stored password,
  // the stored password counts as present.
  const hasEffectivePassword = computed(
    () =>
      hasNewPassword.value ||
      (props.mode === 'edit' && hasStoredPassword.value && !requiresPasswordReentry.value)
  );

  const authPairMismatch = computed(
    () =>
      (isMongo.value || isEs.value) &&
      !requiresPasswordReentry.value &&
      hasUsername.value !== hasEffectivePassword.value
  );

  const passwordErrorMessages = computed(() => {
    if (requiresPasswordReentry.value) return [PASSWORD_REENTRY_MESSAGE];
    if (authPairMismatch.value && hasUsername.value) return [AUTH_PAIR_MESSAGE];
    return [];
  });

  const passwordPlaceholder = computed(() => {
    if (props.mode === 'edit') {
      return hasStoredPassword.value ? '已保存密码，留空表示不修改' : '未设置密码，留空则无需填写';
    }
    return '请输入密码（无密码可留空）';
  });

  const testCredentialHint = computed(() => {
    if (requiresPasswordReentry.value) {
      return PASSWORD_REENTRY_MESSAGE;
    }
    if (authPairMismatch.value) {
      return AUTH_PAIR_MESSAGE;
    }
    if (props.mode === 'edit') {
      if (hasNewPassword.value) {
        return '将使用当前输入的新密码测试连接，保存后生效';
      }
      if (hasStoredPassword.value) {
        return '将使用已保存的密码测试连接';
      }
      return '当前采集源未设置密码，将使用无密码方式测试连接';
    }
    return '连接测试使用当前表单值，密码不会在列表中显示。';
  });

  const togglePasswordVisibility = () => {
    if (!hasNewPassword.value) return;
    showPassword.value = !showPassword.value;
  };

  const revertPasswordEdit = () => {
    sourceItem.value.pass = '';
    showPassword.value = false;
  };

  watch(hasNewPassword, hasVal => {
    if (!hasVal) {
      showPassword.value = false;
    }
  });

  const submitDisabled = computed(
    () =>
      requiresPasswordReentry.value ||
      authPairMismatch.value ||
      (props.mode === 'edit' && !dirty.value)
  );

  const submitLabel = computed(() => (props.mode === 'edit' ? '保存修改' : '创建采集源'));

  // Why: the source form is long; leaving by Esc/backdrop must not silently drop edits
  const initialSnapshot = ref('');
  const currentFormSnapshot = () =>
    JSON.stringify({
      source: sourceItem.value,
      connectType: connectType.value,
      mongoAddress: mongoAddress.value,
      mongoDatabase: mongoDatabase.value,
      mongoAuthDb: mongoAuthDb.value,
      mongoOptions: mongoOptions.value,
      esEndpoints: esEndpoints.value,
      esOptions: esOptions.value,
    });
  const isDirty = () =>
    initialSnapshot.value !== '' && currentFormSnapshot() !== initialSnapshot.value;

  const markClean = () => {
    initialSnapshot.value = currentFormSnapshot();
    initialManagedSignature.value = currentManagedSignature();
    dirty.value = false;
  };

  watch(
    [
      sourceItem,
      connectType,
      mongoAddress,
      mongoDatabase,
      mongoAuthDb,
      mongoOptions,
      esEndpoints,
      esOptions,
    ],
    () => {
      dirty.value = isDirty();
    },
    { deep: true }
  );

  defineExpose({ isDirty });

  // 自然日不需要字典数据，所以是“空值即默认”，工作日/交易日各自对应一份日期字典。
  const calendarOptions = [
    { label: '自然日', value: '' },
    { label: '工作日（含调休）', value: 'WORK_DAY' },
    { label: '交易日', value: 'TRADE_DAY' },
  ];

  const emit = defineEmits(['closeDialog', 'save']);

  const timeFormatRule = (value: string) => {
    if (!value) return true;
    const timeRegex = /^([0-1][0-9]|2[0-3]):[0-5][0-9](:[0-5][0-9])?$/;
    return timeRegex.test(value) || '时间格式不正确，请使用 HH:mm 或 HH:mm:ss 格式（如：08:30）';
  };

  const rateRule = (value: unknown) => {
    if (value === '' || value == null) return true;
    const number = Number(value);
    return (Number.isFinite(number) && number >= 0) || '阈值必须是不小于 0 的数字';
  };

  const minDaysRule = (value: unknown) => {
    if (value === '' || value == null) return true;
    const number = Number(value);
    return (Number.isInteger(number) && number >= 1) || '最少天数必须是不小于 1 的整数';
  };

  const timeError = computed(() => {
    if (!sourceItem.value.startAt) return [];
    const timeRegex = /^([0-1][0-9]|2[0-3]):[0-5][0-9](:[0-5][0-9])?$/;
    if (!timeRegex.test(sourceItem.value.startAt)) {
      return ['时间格式不正确，请使用 HH:mm 或 HH:mm:ss 格式（如：08:30）'];
    }
    return [];
  });

  const formatTimeInput = (value: string) => {
    if (!value) return value;
    const timeWithoutSeconds = /^([0-1][0-9]|2[0-3]):[0-5][0-9]$/;
    if (timeWithoutSeconds.test(value)) {
      return value + ':00';
    }
    return value;
  };

  const requiredRule = (value: string) => !!value || '必填项';

  const save = async () => {
    if (props.mode !== 'add' && props.mode !== 'edit') return;

    const { valid } = await form.value.validate();
    if (!valid) {
      notify('请修正表单中的错误', 'error');
      await new Promise(resolve => setTimeout(resolve, 60));
      const firstInvalid = document.querySelector<HTMLElement>(
        '.add-source-body .v-input--error, .add-source-body .v-field--error'
      );
      firstInvalid?.scrollIntoView({ behavior: 'smooth', block: 'center' });
      firstInvalid?.querySelector<HTMLInputElement>('input, textarea')?.focus();
      return;
    }

    if (sourceItem.value.startAt && timeError.value.length > 0) {
      notify('请检查启动时间格式', 'error');
      return;
    }

    if (sourceItem.value.startAt) {
      sourceItem.value.startAt = formatTimeInput(sourceItem.value.startAt);
    }

    const quality = sourceItem.value.insightConfig ?? {};
    const numberOrDefault = (value: unknown, fallback: number) => {
      const parsed = Number(value);
      return value === '' || value == null || !Number.isFinite(parsed) ? fallback : parsed;
    };
    sourceItem.value.insightConfig = {
      lowRate: numberOrDefault(quality.lowRate, 2),
      highRate: numberOrDefault(quality.highRate, 40),
      timeRate: numberOrDefault(quality.timeRate, 40),
      minDays: Math.max(1, Math.floor(numberOrDefault(quality.minDays, 2))),
    };

    try {
      applyConnectConfig();
    } catch (error) {
      notify((error as Error).message, 'error');
      return;
    }

    if (requiresPasswordReentry.value) {
      notify(PASSWORD_REENTRY_MESSAGE, 'error');
      return;
    }
    if (authPairMismatch.value) {
      notify(AUTH_PAIR_MESSAGE, 'error');
      return;
    }

    const payload: EtlSource = {
      ...sourceItem.value,
      // On edit with blank password, send empty string (never clear stored password on backend).
      pass: props.mode === 'edit' && !hasNewPassword.value ? '' : sourceItem.value.pass,
    };

    sourceService
      .save(payload)
      .then(() => {
        showPassword.value = false;
        markClean();
        notify('保存成功', 'success');
        emit('save');
        emit('closeDialog');
      })
      .catch(error => {
        notify('保存失败: ' + error, 'error');
      });
  };

  const close = () => {
    showPassword.value = false;
    emit('closeDialog');
  };

  const testConnect = async () => {
    if (requiresPasswordReentry.value) {
      notify(PASSWORD_REENTRY_MESSAGE, 'warning');
      return;
    }
    if (authPairMismatch.value) {
      notify(AUTH_PAIR_MESSAGE, 'warning');
      return;
    }
    try {
      applyConnectConfig();
    } catch (error) {
      notify((error as Error).message, 'warning');
      return;
    }
    if (isJdbc.value && !sourceItem.value.url) {
      notify('请先填写 JDBC 连接地址', 'warning');
      return;
    }
    const usingStored = props.mode === 'edit' && !hasNewPassword.value && hasStoredPassword.value;
    const usingNewInEdit = props.mode === 'edit' && hasNewPassword.value;
    testingConnection.value = true;
    connectionState.value = null;
    try {
      const resp = await sourceService.testConnection({
        url: sourceItem.value.url,
        username: sourceItem.value.username,
        // Send PASS_SENTINEL only as an edit-mode request protocol value when reusing stored password.
        password: usingStored ? PASS_SENTINEL : sourceItem.value.pass,
        sourceId: sourceItem.value.id > 0 ? sourceItem.value.id : undefined,
        dbType: sourceItem.value.dbType,
        connectConfig: sourceItem.value.connectConfig,
      });
      if (resp) {
        const okText = usingNewInEdit
          ? '使用当前输入的新密码测试成功，保存后生效'
          : usingStored
            ? '已使用已保存的密码测试连接成功'
            : '连接成功，可以保存配置';
        connectionState.value = { ok: true, text: okText };
      } else {
        connectionState.value = { ok: false, text: '连接失败，请检查地址与账号密码' };
      }
    } catch (error: any) {
      connectionState.value = { ok: false, text: '连接失败：' + (error?.message || error) };
    } finally {
      testingConnection.value = false;
    }
  };

  watch(
    () => [
      sourceItem.value.url,
      sourceItem.value.username,
      sourceItem.value.pass,
      mongoAddress.value,
      mongoAuthDb.value,
      esEndpoints.value,
    ],
    () => {
      connectionState.value = null;
    }
  );

  const applyCloneData = () => {
    const cloneData = props.cloneData as Partial<EtlSource> | undefined;
    if (!cloneData) return;
    sourceItem.value = {
      ...defaultSourceItem,
      ...cloneData,
      calendar: cloneData.calendar ?? '',
      insightConfig: {
        ...defaultSourceItem.insightConfig,
        ...(cloneData.insightConfig ?? {}),
      },
      id: 0,
    };
    syncConnectForm();
  };

  const initializeForm = () => {
    showPassword.value = false;
    connectionState.value = null;
    if (props.mode === 'add') {
      hasStoredPassword.value = false;
      sourceItem.value = { ...defaultSourceItem, pass: '' };
      applyCloneData();
      // Cloned sources must always enter a fresh password and never carry over sentinel/stored flag.
      sourceItem.value.pass = '';
      markClean();
      return;
    }

    if (props.sid == null || props.sid === -1 || !Number.isFinite(props.sid)) {
      return;
    }

    if (props.sid > 0) {
      sourceService
        .get(Number(props.sid))
        .then(resp => {
          hasStoredPassword.value = Boolean(resp.hasStoredPassword);
          // null 表示自然日，转成空串才能命中下拉项；密码框始终初始为空，绝不绑定 sentinel
          sourceItem.value = {
            ...resp,
            pass: '',
            calendar: resp.calendar ?? '',
            insightConfig: {
              ...defaultSourceItem.insightConfig,
              ...(resp.insightConfig ?? {}),
            },
          };
          syncConnectForm();
          markClean();
        })
        .catch(error => {
          console.log(error);
          notify(`加载采集源失败: ${error}`, 'error');
        });
    }
  };

  watch(
    () => [props.sid, props.mode, props.cloneData],
    () => {
      initializeForm();
    },
    { immediate: true }
  );

  onMounted(async () => {
    if (!initialSnapshot.value) markClean();
    try {
      sourceTypes.value = await sourceService.fetchTypes();
    } catch (error) {
      // The endpoint is additive; an older backend simply exposes the JDBC form.
      console.log(error);
    }
  });
</script>

<style scoped>
  .add-source-card {
    background: var(--ds-surface-raised);
    border: 1px solid var(--ds-border-default);
    box-shadow: 0 24px 70px rgba(15, 23, 42, 0.22);
    overflow: hidden;
  }

  .source-dialog-head {
    position: relative;
    padding: 18px 20px 16px;
    background:
      linear-gradient(118deg, rgba(var(--v-theme-primary), 0.12), transparent 48%),
      rgba(var(--v-theme-surface-variant), 0.34);
  }

  .source-context {
    display: flex;
    align-items: center;
    gap: 8px;
    flex-wrap: wrap;
    margin-top: 9px;
    color: var(--ds-text-2);
    font-size: var(--ds-fs-caption);
  }

  .source-context__code {
    display: inline-flex;
    align-items: center;
    min-height: 22px;
    padding: 1px 7px;
    border: 1px solid rgba(var(--v-theme-primary), 0.2);
    border-radius: 6px;
    background: rgba(var(--v-theme-primary), 0.08);
    color: rgb(var(--v-theme-primary));
    font-family: 'SF Mono', 'Monaco', 'Inconsolata', 'Roboto Mono', 'Consolas', monospace;
    font-size: 11px;
    font-weight: 700;
    letter-spacing: 0.08em;
  }

  .source-context__divider {
    width: 1px;
    height: 12px;
    background: var(--ds-border-default);
  }

  .source-context__state,
  .source-context__item {
    display: inline-flex;
    align-items: center;
    gap: 5px;
  }

  .source-context__state {
    color: rgb(var(--v-theme-success));
    font-weight: 600;
  }

  .source-context__state--off {
    color: var(--ds-text-3);
  }

  .source-context__dot {
    width: 6px;
    height: 6px;
    border-radius: 50%;
    background: currentColor;
    box-shadow: 0 0 0 3px rgba(var(--v-theme-success), 0.12);
  }

  .source-context__state--off .source-context__dot {
    box-shadow: none;
  }

  .dialog-grid {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    align-items: stretch;
    gap: 16px;
  }

  .source-section {
    position: relative;
    display: flex;
    flex-direction: column;
    gap: 14px;
    min-width: 0;
    padding: 14px;
    border: 1px solid var(--ds-border-subtle);
    border-radius: var(--ds-radius-md);
    background:
      linear-gradient(180deg, rgba(var(--v-theme-primary), 0.025), transparent 42%),
      rgba(var(--v-theme-surface-variant), 0.3);
    animation: source-section-enter 0.26s ease-out both;
  }

  .source-section:nth-child(2) {
    animation-delay: 0.04s;
  }

  .source-section:nth-child(3) {
    animation-delay: 0.08s;
  }

  .source-section--wide {
    grid-column: 1 / -1;
  }

  .section-head {
    display: flex;
    align-items: center;
    gap: 9px;
    flex-wrap: wrap;
    padding-bottom: 11px;
    border-bottom: 1px solid var(--ds-border-subtle);
  }

  .source-section__icon {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    width: 28px;
    height: 28px;
    flex: none;
    border-radius: 8px;
    background: rgba(var(--v-theme-primary), 0.1);
    color: rgb(var(--v-theme-primary));
  }

  .section-heading {
    flex: 1 1 160px;
    min-width: 0;
  }

  .section-heading h3 {
    margin: 0;
    color: rgb(var(--v-theme-on-surface));
    font-size: var(--ds-fs-section);
    font-weight: 600;
    line-height: 1.35;
  }

  .section-heading p {
    margin: 1px 0 0;
    color: var(--ds-text-3);
    font-size: 11.5px;
    line-height: 1.4;
  }

  .connection-family {
    flex: none;
    font-family: 'SF Mono', 'Monaco', 'Inconsolata', 'Roboto Mono', 'Consolas', monospace;
    letter-spacing: 0;
  }

  .connection-test {
    margin-left: auto;
  }

  .field-grid {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 14px 16px;
  }

  .field {
    min-width: 0;
  }

  .field.span-2 {
    grid-column: 1 / -1;
  }

  .field-label {
    display: block;
    margin-bottom: 6px;
    color: rgb(var(--v-theme-on-surface));
    font-size: var(--ds-fs-caption);
    font-weight: 600;
    letter-spacing: 0;
  }

  .field-help {
    margin: 5px 0 0;
    color: var(--ds-text-3);
    font-size: 11px;
    line-height: 1.45;
  }

  .switch-row {
    display: flex;
    align-items: center;
    min-height: 40px;
    padding: 1px 10px;
    border: 1px solid var(--ds-border-subtle);
    border-radius: var(--ds-radius-sm);
    background: rgba(var(--v-theme-surface), 0.72);
  }

  .switch-row :deep(.v-switch) {
    margin-top: 0;
  }

  .connection-support {
    display: flex;
    flex-direction: column;
    gap: 8px;
    margin-top: auto;
  }

  .connection-result {
    display: flex;
    align-items: center;
    gap: 6px;
    padding: 9px 10px;
    border: 1px solid transparent;
    border-radius: var(--ds-radius-sm);
    font-size: var(--ds-fs-caption);
    line-height: 1.45;
  }

  .connection-result--ok {
    background: rgba(var(--v-theme-success), 0.08);
    border-color: rgba(var(--v-theme-success), 0.14);
    color: rgb(var(--v-theme-success));
  }

  .connection-result--fail {
    background: rgba(var(--v-theme-error), 0.08);
    border-color: rgba(var(--v-theme-error), 0.14);
    color: rgb(var(--v-theme-error));
  }

  .connection-footnote {
    display: flex;
    align-items: flex-start;
    gap: 6px;
    padding-top: 2px;
    color: var(--ds-text-3);
    font-size: 11px;
    line-height: 1.45;
  }

  .ds-dialog-actions__state {
    display: inline-flex;
    align-items: center;
    gap: 7px;
    color: var(--ds-text-3);
    font-size: var(--ds-fs-caption);
  }

  .ds-dialog-actions__dot {
    width: 6px;
    height: 6px;
    border-radius: 50%;
    background: rgba(var(--v-theme-on-surface), 0.28);
  }

  .ds-dialog-actions__state.is-dirty {
    color: rgb(var(--v-theme-warning));
    font-weight: 600;
  }

  .ds-dialog-actions__state.is-dirty .ds-dialog-actions__dot {
    background: rgb(var(--v-theme-warning));
    box-shadow: 0 0 0 3px rgba(var(--v-theme-warning), 0.12);
  }

  @keyframes source-section-enter {
    from {
      opacity: 0;
      transform: translateY(5px);
    }

    to {
      opacity: 1;
      transform: translateY(0);
    }
  }

  @media (max-width: 900px) {
    .dialog-grid {
      grid-template-columns: minmax(0, 1fr);
    }

    .source-section--wide {
      grid-column: auto;
    }
  }

  @media (max-width: 640px) {
    .source-dialog-head {
      padding: 16px 14px 14px;
    }

    .add-source-body {
      padding: 14px !important;
    }

    .source-context {
      gap: 6px 8px;
    }

    .source-context__item {
      flex-basis: 100%;
    }

    .source-section {
      padding: 13px;
    }

    .field-grid {
      grid-template-columns: minmax(0, 1fr);
    }

    .field.span-2 {
      grid-column: auto;
    }

    .connection-test {
      margin-left: 37px;
    }

    .ds-dialog-actions {
      flex-wrap: wrap;
      padding: 10px 14px;
      row-gap: 8px;
    }

    .ds-dialog-actions__state {
      flex: 1 0 100%;
    }
  }

  @media (prefers-reduced-motion: reduce) {
    .source-section {
      animation: none;
    }
  }

  /* The editor is a focused configuration workbench, not a collection of equal cards. */
  .source-editor-card {
    display: flex;
    flex-direction: column;
    height: 100%;
    min-height: 100%;
    border: 0;
    border-radius: 0;
    box-shadow: none;
  }

  .source-editor-card .source-dialog-head {
    flex: none;
    padding: 16px 22px 14px;
    background: var(--ds-surface-raised);
    border-bottom: 1px solid var(--ds-border-subtle);
  }

  .source-header-actions {
    display: flex;
    align-items: center;
    gap: 12px;
    margin-left: auto;
  }

  .source-header-mode {
    color: var(--ds-text-3);
    font-size: var(--ds-fs-caption);
  }

  .source-editor-card .add-source-body {
    flex: 1 1 auto;
    min-height: 0;
    padding: 0 !important;
    overflow: hidden;
  }

  .editor-layout {
    display: grid;
    grid-template-columns: 176px minmax(0, 1fr) 216px;
    height: 100%;
    min-height: 0;
  }

  .editor-nav,
  .editor-summary {
    min-width: 0;
    padding: 22px 16px;
    background: var(--ds-surface-variant);
  }

  .editor-nav {
    border-right: 1px solid var(--ds-border-subtle);
  }

  .editor-summary {
    border-left: 1px solid var(--ds-border-subtle);
  }

  .editor-nav__eyebrow,
  .editor-summary__eyebrow {
    margin-bottom: 12px;
    color: var(--ds-text-3);
    font-size: 11px;
    font-weight: 700;
    letter-spacing: 0.08em;
  }

  .editor-nav__item {
    display: flex;
    align-items: center;
    width: 100%;
    min-height: 38px;
    gap: 9px;
    padding: 8px 10px;
    border: 0;
    border-radius: var(--ds-radius-sm);
    background: transparent;
    color: var(--ds-text-2);
    cursor: pointer;
    font: inherit;
    font-size: var(--ds-fs-caption);
    text-align: left;
    transition:
      background var(--ds-duration-fast) var(--ds-ease),
      color var(--ds-duration-fast) var(--ds-ease);
  }

  .editor-nav__item:hover,
  .editor-nav__item.is-active {
    background: rgba(var(--v-theme-primary), 0.1);
    color: rgb(var(--v-theme-primary));
  }

  .editor-nav__item:focus-visible {
    background: rgba(var(--v-theme-primary), 0.1);
    color: rgb(var(--v-theme-primary));
    outline: 2px solid rgb(var(--v-theme-primary));
    outline-offset: -2px;
  }

  .editor-nav__item + .editor-nav__item {
    margin-top: 4px;
  }

  .editor-nav__soon {
    margin-left: auto;
    color: var(--ds-text-3);
    font-size: 10px;
  }

  .editor-nav__hint {
    margin-top: 24px;
    padding: 12px 10px;
    border-top: 1px solid var(--ds-border-default);
    color: var(--ds-text-3);
    font-size: 11px;
    line-height: 1.55;
  }

  .editor-main {
    min-width: 0;
    overflow: auto;
    scroll-behavior: smooth;
  }

  .editor-main .dialog-grid {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    align-items: start;
    gap: 18px;
    padding: 22px 24px 26px;
  }

  .editor-main .source-section {
    margin: 0 0 18px;
    padding: 18px;
    border: 1px solid var(--ds-border-subtle);
    border-radius: var(--ds-radius-md);
    background: var(--ds-surface-raised);
  }

  .editor-main .source-section:last-child {
    margin-bottom: 0;
  }

  .editor-main .source-section--wide {
    grid-column: 1 / -1;
  }

  .editor-main .source-section--deferred {
    background: var(--ds-surface-variant);
  }

  .editor-main .field-grid {
    gap: 16px 18px;
  }

  .connection-parts {
    display: flex;
    flex-wrap: wrap;
    gap: 6px 14px;
    margin-top: 8px;
    color: var(--ds-text-2);
    font-family: 'SF Mono', 'Monaco', 'Inconsolata', 'Roboto Mono', 'Consolas', monospace;
    font-size: 11px;
  }

  .connection-parts span {
    display: inline-flex;
    gap: 5px;
  }

  .connection-parts b {
    color: var(--ds-text-3);
    font-family: inherit;
    font-weight: 500;
  }

  .editor-summary__name {
    overflow-wrap: anywhere;
    color: rgb(var(--v-theme-on-surface));
    font-size: 17px;
    font-weight: 700;
    line-height: 1.35;
  }

  .editor-summary__status {
    display: inline-flex;
    align-items: center;
    gap: 7px;
    margin-top: 8px;
    color: var(--ds-status-success);
    font-size: var(--ds-fs-caption);
    font-weight: 600;
  }

  .editor-summary__status.is-off {
    color: var(--ds-text-3);
  }

  .status-dot {
    width: 7px;
    height: 7px;
    border-radius: 50%;
    background: currentColor;
  }

  .editor-summary__facts {
    margin: 24px 0 0;
  }

  .editor-summary__facts div {
    padding: 11px 0;
    border-top: 1px solid var(--ds-border-default);
  }

  .editor-summary__facts dt {
    color: var(--ds-text-3);
    font-size: 11px;
  }

  .editor-summary__facts dd {
    margin: 3px 0 0;
    color: rgb(var(--v-theme-on-surface));
    font-size: var(--ds-fs-caption);
    font-weight: 600;
  }

  .editor-summary__note {
    display: flex;
    align-items: flex-start;
    gap: 7px;
    margin-top: 22px;
    color: var(--ds-text-3);
    font-size: 11px;
    line-height: 1.5;
  }

  .source-editor-card .ds-dialog-actions {
    flex: none;
    min-height: 58px;
    padding: 10px 22px;
    background: var(--ds-surface-raised);
  }

  @media (max-width: 1100px) {
    .editor-layout {
      grid-template-columns: 156px minmax(0, 1fr);
    }

    .editor-summary {
      display: none;
    }
  }

  @media (max-width: 700px) {
    .source-editor-card {
      height: calc(100vh - 16px);
      max-height: calc(100vh - 16px);
    }

    .source-editor-card .source-dialog-head {
      padding: 14px;
    }

    .source-header-mode {
      display: none;
    }

    .editor-layout {
      display: block;
    }

    .editor-nav {
      display: flex;
      align-items: center;
      gap: 4px;
      padding: 8px 10px;
      overflow-x: auto;
      border-right: 0;
      border-bottom: 1px solid var(--ds-border-subtle);
    }

    .editor-nav__eyebrow,
    .editor-nav__hint,
    .editor-nav__soon {
      display: none;
    }

    .editor-nav__item,
    .editor-nav__item + .editor-nav__item {
      flex: 0 0 auto;
      width: auto;
      min-height: 34px;
      margin-top: 0;
      padding: 7px 9px;
    }

    .editor-main {
      height: calc(100% - 51px);
    }

    .editor-main .dialog-grid {
      display: block;
      padding: 14px;
    }

    .editor-main .source-section {
      padding: 14px;
    }

    .source-editor-card .ds-dialog-actions {
      padding: 9px 14px;
    }
  }

  /* Keep the editor surface quiet: the form is the only primary object in this dialog. */
  .source-editor-card .source-dialog-head {
    padding: 16px 22px 14px;
    background: var(--ds-surface-raised);
    border-bottom: 1px solid var(--ds-border-subtle);
  }

  .source-editor-card .add-source-body {
    flex: 1 1 auto;
    min-height: 0;
    padding: 0 !important;
    overflow: auto;
  }

  .source-editor-card .dialog-grid {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    align-items: start;
    gap: 18px;
    padding: 22px 24px 26px;
  }

  .source-editor-drawer :deep(.v-navigation-drawer__content) {
    overflow: hidden;
  }

  .source-editor-drawer .source-editor-card {
    width: 100%;
  }

  .source-editor-drawer .dialog-grid {
    grid-template-columns: minmax(0, 1fr);
  }

  .source-editor-drawer .source-section--wide {
    grid-column: auto;
  }

  .source-editor-card .source-section {
    margin: 0;
    padding: 18px;
    border: 1px solid var(--ds-border-subtle);
    border-radius: var(--ds-radius-md);
    background: var(--ds-surface-raised);
  }

  .source-editor-card .source-section--wide {
    grid-column: 1 / -1;
  }

  .source-editor-card .ds-dialog-actions {
    flex: none;
    min-height: 58px;
    padding: 10px 22px;
    background: var(--ds-surface-raised);
  }

  @media (max-width: 700px) {
    .source-editor-card .source-dialog-head {
      padding: 14px;
    }

    .source-editor-card .dialog-grid {
      display: block;
      padding: 14px;
    }

    .source-editor-card .source-section {
      margin-bottom: 14px;
      padding: 14px;
    }
  }

  .source-editor-card .section-heading p,
  .source-editor-card .field-help,
  .source-editor-card .field-hint,
  .source-editor-card .connection-footnote {
    display: none;
  }

  .source-editor-card .field-label-row {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
  }

  .source-editor-card .password-revert-btn {
    min-width: auto;
    height: 22px;
    padding: 0 4px;
  }

  .source-editor-card .password-security-hint {
    margin: 4px 0 0;
    font-size: 0.75rem;
    line-height: 1.4;
    color: var(--ds-text-muted);
  }

  .source-editor-card .credential-test-hint {
    display: flex;
    align-items: center;
    gap: 6px;
    margin-top: 6px;
    font-size: 0.78rem;
    line-height: 1.4;
    color: var(--ds-text-muted);
  }

  .source-editor-card .credential-test-hint--warn {
    color: rgb(var(--v-theme-error));
  }
</style>
