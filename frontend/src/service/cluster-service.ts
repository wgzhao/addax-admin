import Requests from '@/utils/requests';

export interface WorkerNode {
  instanceId: string;
  host: string;
  role: 'MASTER/WORKER' | 'WORKER';
  running: number;
  availableSlots: number;
  concurrentLimit: number;
  weight: number;
  sourceRunning: Record<string, number>;
  lastSeen: string | null;
  online: boolean;
  /** Admin-only observability fields; omitted for non-admin callers. */
  secretKeyFingerprint?: string | null;
  secretCipherVersion?: number;
}

export interface ClusterStatus {
  nodes: WorkerNode[];
  masterInstanceId: string;
  totalNodes: number;
  timestamp: string;
}

export interface SecretBucketStats {
  totalWithSecret: number;
  currentKeyCount: number;
  previousKeyCount: number;
  otherKeyCount: number;
  legacyV1Count: number;
  plaintextCount: number;
  invalidFormatCount: number;
}

export interface AutoMigrationFailure {
  resourceType: string;
  resourceId: string;
  resourceName: string;
  errorCode: string;
  ciphertextVersion?: string | null;
  ciphertextKeyFp?: string | null;
  message: string;
}

export interface AutoMigrationSummary {
  executedAt: string;
  executed: boolean;
  blockedReason?: string | null;
  succeededCount: number;
  failedCount: number;
  failures: AutoMigrationFailure[];
}

export interface EncryptionStatus {
  activeKeyFingerprint: string;
  previousKeyConfigured: boolean;
  previousKeyFingerprint?: string | null;
  autoMigrateEnabled: boolean;
  sources: SecretBucketStats;
  targets: SecretBucketStats;
  alertChannels: SecretBucketStats;
  legacyPluginSecretTableCount: number;
  lastAutoMigration?: AutoMigrationSummary | null;
  commands: {
    host: string;
    docker: string;
  };
}

class ClusterService {
  prefix = '/cluster';

  getNodes(): Promise<ClusterStatus> {
    return Requests.get(`${this.prefix}/nodes`) as unknown as Promise<ClusterStatus>;
  }

  getEncryptionStatus(): Promise<EncryptionStatus> {
    return Requests.get('/system/encryption-status') as unknown as Promise<EncryptionStatus>;
  }
}

export const clusterService = new ClusterService();
