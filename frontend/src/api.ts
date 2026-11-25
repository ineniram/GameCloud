export type State = 'CREATED' | 'PROVISIONING' | 'STARTING' | 'RUNNING' | 'STOPPING' |
  'STOPPED' | 'FAILED' | 'DELETING' | 'DELETED';
export type Action = 'start' | 'resume' | 'stop' | 'restart' | 'delete';

export interface Server {
  id: string;
  name: string;
  version: string;
  memoryMib: number;
  maxPlayers: number;
  state: State;
  pendingOperation: 'START' | 'STOP' | 'RESTART' | 'DELETE' | 'HIBERNATE' | 'RECOVER' | null;
  infrastructureId: string | null;
  failure: string | null;
  createdAt: string;
  updatedAt: string;
  hosting: 'LOCAL' | 'AWS';
  region: string | null;
  instanceType: string | null;
  players: string;
  expiresAt: string | null;
}

export interface Status {
  server: Server;
  runtime: { containerState: string; health: string | null; ready: boolean };
  connectionAddress: string | null;
}

export interface Options {
  versions: string[];
  memoryMib: number[];
  maxPlayers: number;
  capacity: number;
  cloud: { region: string; lifetimeMinutes: number; hardware: Hardware[] } | null;
}

export interface Hardware {
  instanceType: string;
  maxHeapMib: number;
  computeUsdPerHour: number;
}

export interface Session { id: string; username: string }
export interface Csrf { headerName: string; token: string; registrationEnabled: boolean }

export interface Backup {
  id: string;
  serverId: string;
  minecraftVersion: string;
  hosting: 'LOCAL' | 'AWS';
  kind: 'MANUAL' | 'SCHEDULED' | 'SHUTDOWN';
  state: 'QUEUED' | 'CREATING' | 'READY' | 'FAILED' | 'DELETING' | 'DELETED';
  sizeBytes: number;
  createdAt: string;
  failure: string | null;
}

export interface BackupInventory {
  backups: Backup[];
  storedBytes: number;
  maxBytes: number;
  count: number;
  maxBackups: number;
}

export interface WorldOverview {
  schedule: { minutes: number | null; next: string | null };
  restore: { backupId: string; state: 'QUEUED' | 'APPLYING' | 'READY' | 'FAILED'; failure: string | null } | null;
  lastSuccessful: Backup | null;
}

export interface ActivityPolicy { enabled: boolean; minutes: number; action: 'STOP' | 'TERMINATE' }
export interface PlayerActivity {
  enabled: boolean;
  idleMinutes: number;
  action: 'STOP' | 'TERMINATE';
  suspendedUntil: string | null;
  health: 'OFFLINE' | 'STARTING' | 'SHUTTING_DOWN' | 'EMPTY' | 'ACTIVE' | 'UNREACHABLE' | 'STALE' | 'UNKNOWN';
  online: number | null;
  capacity: number | null;
  lastObservedAt: string | null;
  lastActiveAt: string | null;
  uptimeSeconds: number;
  consecutiveFailures: number;
  idleSeconds: number | null;
  estimatedShutdownAt: string | null;
  admissionClosed: boolean;
}

export interface ActivityEvent { serverId: string; kind: string; description: string; at: string }
export interface OperationalAlert {
  id: string; serverId: string | null; kind: string; severity: 'INFO' | 'WARNING' | 'ERROR';
  description: string; openedAt: string; resolvedAt: string | null;
}
export interface UsageTotals {
  computeMs: number; activeMs: number; idleMs: number; unclassifiedMs: number; baselineMs: number;
  automaticShutdowns: number; runtimeReductionPercent: number; estimatedComputeUsd: number;
  estimatedAlwaysOnUsd: number; estimatedAvoidedUsd: number; estimatedIpv4Usd: number;
}
export interface UsageComparison {
  serverId: string; name: string; hosting: 'LOCAL' | 'AWS'; instanceType: string | null;
  memoryMib: number; from: string; to: string; computeUsdPerHour: number | null; totals: UsageTotals;
}
export interface UsageSession {
  id: string; serverId: string; hosting: 'LOCAL' | 'AWS'; instanceType: string | null; memoryMib: number;
  generation: number; provisionedAt: string; computeAt: string | null; lastComputeAt: string | null;
  endedAt: string | null; activeMs: number; idleMs: number; reason: string | null;
}
export interface UsageReport {
  totals: UsageTotals; servers: UsageComparison[]; sessions: UsageSession[];
  cloudStoredBytes: number; estimatedMonthlyStorageUsd: number; ipv4UsdPerHour: number; storageUsdPerGbMonth: number;
}

export interface MonitorEntry {
  id: string; kind: string; status: 'RUNNING' | 'RETRYING' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED';
  startedAt: string; finishedAt: string | null; retries: number; recoveries: number;
  failureCategory: string | null; retryAt: string | null;
}
export interface RecoveryView {
  policy: { enabled: boolean; maxAttempts: number; attempts: number; candidate: boolean; failures: number;
    nextAt: string | null; lastAttemptAt: string | null; lastBackupId: string | null };
  recovering: boolean;
  recoveryPointWarning: string;
}
export interface Monitor {
  history: MonitorEntry[];
  recovery: RecoveryView;
  resource: { cpuPercent: number; memoryBytes: number; memoryLimitBytes: number } | null;
  lastBackupId: string | null;
  lastBackupAt: string | null;
  externalAlertsEnabled: boolean;
}

export interface ServerSpec {
  name: string;
  version: string;
  memoryMib: number;
  maxPlayers: number;
  eulaAccepted: boolean;
  hosting?: 'LOCAL' | 'AWS';
  region?: string;
  instanceType?: string;
  players?: string[];
  costAccepted?: boolean;
  restoreBackupId?: string;
}

class HttpError extends Error {
  constructor(public status: number, message: string) { super(message); }
}

const csrf = () => request<Csrf>('/auth/csrf');

async function request<T>(path: string, method = 'GET', body?: unknown): Promise<T> {
  const token = method === 'GET' ? undefined : await csrf();
  const response = await fetch('/api' + path, {
    method,
    headers: {
      Accept: 'application/json, application/problem+json',
      ...(token ? { 'X-GameCloud-Request': 'dashboard', [token.headerName]: token.token } : {}),
      ...(body === undefined ? {} : { 'Content-Type': 'application/json' }),
    },
    body: body === undefined ? undefined : JSON.stringify(body),
    signal: AbortSignal.timeout(15000),
  });
  const data = await response.json().catch(() => null);
  if (!response.ok) {
    throw new HttpError(response.status, data?.detail || 'GameCloud could not complete the request (HTTP ' + response.status + ').');
  }
  return data as T;
}

export const api = {
  csrf,
  session: async () => {
    try {
      return await request<Session>('/auth/me');
    } catch (error) {
      if (error instanceof HttpError && error.status === 401) return null;
      throw error;
    }
  },
  register: (username: string, password: string) => request<void>('/auth/register', 'POST', { username, password }),
  login: (username: string, password: string) => request<Session>('/auth/login', 'POST', { username, password }),
  logout: () => request<void>('/auth/logout', 'POST'),
  monitor: (id: string) => request<Monitor>('/servers/' + id + '/monitoring'),
  configureRecovery: (id: string, enabled: boolean, maxAttempts: number) =>
    request<RecoveryView>('/servers/' + id + '/monitoring/recovery', 'PUT', { enabled, maxAttempts }),
  activity: (id: string) => request<PlayerActivity>('/servers/' + id + '/activity'),
  policy: (id: string, body: ActivityPolicy) => request<PlayerActivity>('/servers/' + id + '/activity/policy', 'PUT', body),
  suspend: (id: string, minutes: number | null) => request<PlayerActivity>('/servers/' + id + '/activity/suspend', 'POST', { minutes }),
  timeline: (id: string) => request<ActivityEvent[]>('/servers/' + id + '/activity/timeline'),
  usage: () => request<UsageReport>('/usage'),
  serverUsage: (id: string) => request<UsageReport>('/servers/' + id + '/usage'),
  alerts: () => request<OperationalAlert[]>('/alerts'),
  backups: () => request<BackupInventory>('/backups'),
  world: (id: string) => request<WorldOverview>('/servers/' + id + '/world'),
  backup: (id: string) => request<Backup>('/servers/' + id + '/backups', 'POST'),
  deleteBackup: (id: string) => request<Backup>('/backups/' + id, 'DELETE'),
  schedule: (id: string, minutes: number | null) =>
    request<WorldOverview>('/servers/' + id + '/world/schedule', 'PUT', { minutes }),
  restore: (id: string, backupId: string, replaceWorld: boolean) =>
    request<NonNullable<WorldOverview['restore']>>('/servers/' + id + '/world/restore',
      'POST', { backupId, replaceWorld }),
  options: () => request<Options>('/options'),
  list: () => request<Server[]>('/servers'),
  get: (id: string) => request<Server>('/servers/' + id),
  status: (id: string) => request<Status>('/servers/' + id + '/status'),
  logs: (id: string) => request<{ text: string }>('/servers/' + id + '/logs'),
  create: (spec: ServerSpec) => request<Server>('/servers', 'POST', spec),
  act: (id: string, action: Action) => action === 'delete'
    ? request<Server>('/servers/' + id, 'DELETE')
    : request<Server>('/servers/' + id + '/' + action, 'POST'),
};
