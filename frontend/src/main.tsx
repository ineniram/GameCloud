import React, { type FormEvent, type ReactNode, useEffect, useId, useState } from 'react';
import { createRoot } from 'react-dom/client';
import { Activity, ArrowLeft, ArrowRight, BookOpen, Box, Check, ChevronRight, CircleAlert, Cloud,
  Bell, ChartNoAxesCombined, Copy, HardDrive, LayoutGrid, Play, Plus, RotateCw, Server as ServerIcon, Square, Terminal, Trash2, Users } from 'lucide-react';
import { api, type Action, type Backup, type BackupInventory, type Options, type PlayerActivity, type ActivityPolicy, type UsageReport, type UsageTotals, type Server, type Session, type State, type WorldOverview } from './api';
import './styles.css';

const stateLabels: Record<State, string> = {
  CREATED: 'Created', PROVISIONING: 'Provisioning', STARTING: 'Starting', RUNNING: 'Running',
  STOPPING: 'Stopping', STOPPED: 'Stopped', FAILED: 'Failed', DELETING: 'Deleting', DELETED: 'Deleted',
};

const active = new Set<State>(['PROVISIONING', 'STARTING', 'STOPPING', 'DELETING']);
const message = (error: unknown) => error instanceof Error ? error.message : 'An unexpected error occurred.';
const gib = (mib: number) => mib / 1024 + ' GiB';
const date = (value: string) => new Date(value).toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' });

function useResource<T>(load: () => Promise<T>, interval = 0) {
  const [value, setValue] = useState<T>();
  const [error, setError] = useState('');
  const [revision, refresh] = useState(0);

  useEffect(() => {
    let disposed = false;
    let timer: ReturnType<typeof setTimeout>;
    async function request() {
      try {
        const data = await load();
        if (!disposed) {
          setValue(data);
          setError('');
        }
      } catch (err) {
        if (!disposed) setError(message(err));
      } finally {
        if (!disposed && interval) timer = setTimeout(request, interval);
      }
    }
    void request();
    return () => {
      disposed = true;
      clearTimeout(timer);
    };
  }, [load, interval, revision]);

  return { value, error, refresh: () => refresh(previous => previous + 1) };
}

function Badge({ state }: { state: State }) {
  return <span className={'badge state-' + state.toLowerCase()}><i />{stateLabels[state]}</span>;
}

function Notice({ children, retry }: { children: ReactNode; retry?: () => void }) {
  return <div className="notice" role="alert"><CircleAlert size={17} /><span>{children}</span>
    {retry && <button className="button quiet" onClick={retry}>Retry</button>}</div>;
}

function ScrollableTable({ label, children, className = '' }: {
  label: string;
  children: ReactNode;
  className?: string;
}) {
  const hint = useId();
  return <>
    <p id={hint} className="table-scroll-hint">Scroll sideways to see all columns.</p>
    <div className={'table-scroll ' + className} role="region" aria-label={label}
      aria-describedby={hint} tabIndex={0}>
      <table>{children}</table>
    </div>
  </>;
}

function Shell({ children, page, session }: { children: ReactNode; page: string; session: Session }) {
  const [logoutError, setLogoutError] = useState('');
  async function logout() {
    try {
      await api.logout();
      window.location.assign('/');
    } catch (error) {
      setLogoutError(message(error));
    }
  }
  return <div className="shell">
    <aside className="rail">
      <a className="brand" href="/"><span className="brand-icon"><Cloud size={21} strokeWidth={2.5} /></span>
        <span>GameCloud<small>SERVER CONSOLE</small></span></a>
      <nav aria-label="Main navigation">
        <a className={['overview', 'detail', 'monitoring'].includes(page) ? 'selected' : ''} href="/"><LayoutGrid size={18} /> Servers</a>
        <a className={page === 'create' ? 'selected' : ''} href="/servers/new"><Plus size={19} /> Create server</a>
        <a className={page === 'backups' ? 'selected' : ''} href="/backups"><HardDrive size={18} /> Backups</a>
        <a className={page === 'usage' ? 'selected' : ''} href="/usage"><ChartNoAxesCombined size={18} /> Usage</a>
        <a className={page === 'alerts' ? 'selected' : ''} href="/alerts"><Bell size={18} /> Alerts</a>
      </nav>
      <div className="rail-bottom">
        <a href="/swagger-ui/index.html"><BookOpen size={17} /> API reference</a>
        <div className="environment"><span /> {session.username}</div>
        <button className="button quiet" onClick={() => void logout()}>Sign out</button>
        {logoutError && <Notice>{logoutError}</Notice>}
      </div>
    </aside>
    <div className="workspace">
      <header className="topbar"><span>GameCloud</span><ChevronRight size={14} /><strong>{page === 'create' ? 'Create server' : page === 'backups' ? 'Backups' : page === 'usage' ? 'Usage' : page === 'alerts' ? 'Alerts' : page === 'monitoring' ? 'Monitoring' : 'Servers'}</strong></header>
      <main>{children}</main>
    </div>
  </div>;
}

function Overview() {
  const inventory = useResource(api.list, 2500);
  const options = useResource(api.options);
  const servers = inventory.value;
  const stats = [
    { label: 'Total servers', value: servers?.length, icon: ServerIcon },
    { label: 'Running', value: servers?.filter(server => server.state === 'RUNNING').length, icon: Activity },
    { label: 'In progress', value: servers?.filter(server => active.has(server.state)).length, icon: RotateCw },
    { label: 'Local capacity', value: options.value ? String(options.value.capacity) : undefined, icon: HardDrive },
  ];

  return <>
    <div className="page-heading">
      <div><h1>Game servers</h1><p>Provision and manage your Minecraft Java servers.</p></div>
      <a className="button primary" href="/servers/new"><Plus size={17} /> Create server</a>
    </div>
    {inventory.error && <Notice retry={inventory.refresh}>{inventory.error}</Notice>}
    {options.error && <Notice retry={options.refresh}>{options.error}</Notice>}
    <section className="stats" aria-label="Server overview">
      {stats.map(({ label, value, icon: Icon }) => <div className="stat" key={label}>
        <div><span>{label}</span><strong>{value ?? '—'}</strong></div><Icon size={18} />
      </div>)}
    </section>
    <section className="panel">
      <div className="panel-heading"><h2>Server inventory</h2><span>{servers ? servers.length + ' configured' : ''}</span></div>
      {!servers && !inventory.error && <div className="empty" role="status">Loading servers…</div>}
      {!servers && inventory.error && <div className="empty">Server inventory is unavailable.</div>}
      {servers?.length === 0 && <div className="empty">
        <div className="empty-icon"><ServerIcon size={28} /></div>
        <h3>No servers yet</h3><p>Create a Minecraft server to allocate its own<br className="desktop" /> world volume and local connection port.</p>
        <a className="button secondary" href="/servers/new"><Plus size={16} /> Create your first server</a>
      </div>}
      {!!servers?.length && <ScrollableTable label="Server inventory table">
        <thead><tr><th>Server</th><th>Status</th><th>Hosting</th><th>Version</th><th>Memory</th><th>Players</th><th>Details</th></tr></thead>
        <tbody>{servers.map(server => <tr key={server.id}>
          <td><a className="server-name" href={'/servers/' + server.id}><Box size={18} />{server.name}</a></td>
          <td><Badge state={server.state} /></td><td>{server.hosting === "AWS" ? "AWS" : "Docker"}</td><td>{server.version}</td><td>{gib(server.memoryMib)}</td>
          <td>{server.maxPlayers} max</td>
          <td><a className="icon-button" href={'/servers/' + server.id} aria-label={'View ' + server.name}><ArrowRight size={17} /></a></td>
        </tr>)}</tbody>
      </ScrollableTable>}
    </section>
  </>;
}

function Create() {
  const options = useResource(api.options);
  return <>
    <a className="back" href="/"><ArrowLeft size={16} /> All servers</a>
    <div className="page-heading"><div><h1>Create server</h1><p>Configure a Minecraft Java Edition server.</p></div></div>
    {options.error && <Notice retry={options.refresh}>{options.error}</Notice>}
    {!options.value && !options.error && <div role="status">Loading supported settings…</div>}
    {options.value && <CreateForm options={options.value} />}
  </>;
}

function CreateForm({ options }: { options: Options }) {
  const [error, setError] = useState('');
  const [saving, setSaving] = useState(false);
  const inventory = useResource(api.backups);
  const requestedBackup = new URLSearchParams(window.location.search).get('restore');
  const preferred = inventory.value?.backups.find(item => item.id === requestedBackup && item.state === 'READY');
  const [restoreId, chooseRestore] = useState(requestedBackup ?? '');
  const [version, selectVersion] = useState(options.versions[0]);
  const [hosting, setHosting] = useState<'LOCAL' | 'AWS'>('LOCAL');
  const [hardwareType, setHardwareType] = useState(options.cloud?.hardware[0]?.instanceType ?? '');
  const hardware = options.cloud?.hardware.find(item => item.instanceType === hardwareType);
  const cloud = hosting === 'AWS' ? options.cloud : null;
  useEffect(() => {
    if (preferred && (preferred.hosting !== 'AWS' || options.cloud)
        && options.versions.includes(preferred.minecraftVersion)) {
      setHosting(preferred.hosting);
      selectVersion(preferred.minecraftVersion);
    }
  }, [preferred, options]);
  const compatible = (inventory.value?.backups ?? []).filter(backup =>
    backup.state === 'READY' && backup.hosting === hosting && backup.minecraftVersion === version);
  const memorySizes = options.memoryMib.filter(memory => !cloud || hardware && memory <= hardware.maxHeapMib);

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (saving) return;
    const form = new FormData(event.currentTarget);
    setSaving(true);
    setError('');
    try {
      const server = await api.create({
        name: String(form.get('name')), version: String(form.get('version')),
        memoryMib: Number(form.get('memory')), maxPlayers: Number(form.get('players')),
        eulaAccepted: form.get('eula') === 'on',
        hosting,
        ...(restoreId && compatible.some(backup => backup.id === restoreId) ? { restoreBackupId: restoreId } : {}),
        ...(cloud ? {
          region: String(form.get('region')), instanceType: hardwareType,
          players: String(form.get('allowlist')).split(',').map(player => player.trim()),
          costAccepted: form.get('cost') === 'on',
        } : {}),
      });
      window.location.assign('/servers/' + server.id);
    } catch (err) {
      setError(message(err));
      setSaving(false);
    }
  }

  return <form onSubmit={submit} className="panel form-panel">
    <div className="panel-heading"><h2>Server configuration</h2><span>Minecraft Java Edition</span></div>
    <div className="form-content">
      {error && <Notice>{error}</Notice>}
      <label>Server name<input name="name" placeholder="Survival world" maxLength={48} pattern={String.raw`[A-Za-z0-9][A-Za-z0-9 _.\-]{0,47}`} required /></label>
      {options.cloud && <label className="hosting-field">Hosting<select value={hosting}
        onChange={event => { setHosting(event.target.value as 'LOCAL' | 'AWS'); chooseRestore(''); }}>
        <option value="LOCAL">Local Docker</option><option value="AWS">AWS EC2</option>
      </select></label>}
      {cloud && <>
        <div className="form-grid">
          <label>AWS region<select name="region"><option>{cloud.region}</option></select></label>
          <label>Instance type<select value={hardwareType} onChange={event => setHardwareType(event.target.value)}>
            {cloud.hardware.map(item => <option key={item.instanceType}>{item.instanceType}</option>)}
          </select></label>
        </div>
        <label>Minecraft player allowlist
          <input name="allowlist" placeholder="PlayerOne, PlayerTwo" maxLength={340} required />
        </label>
        <p className="form-help">Estimated compute ${hardware?.computeUsdPerHour.toFixed(3)} USD/hour.
          Public IPv4, storage and data transfer are separate. Lease limit {cloud.lifetimeMinutes} minutes.</p>
        <label className="check"><input name="cost" type="checkbox" required />
          <span>I understand that starting this AWS server incurs charges and that its world is deleted at lease expiry.</span>
        </label>
      </>}
      <div className="form-grid">
        <label>Minecraft version<select name="version" value={version} onChange={event => { selectVersion(event.target.value); chooseRestore(''); }}>{options.versions.map(version => <option key={version}>{version}</option>)}</select></label>
        <label>Memory<select key={hosting + hardwareType} name="memory" defaultValue={memorySizes.includes(2048) ? 2048 : 1024}>{memorySizes.map(memory => <option key={memory} value={memory}>{gib(memory)}</option>)}</select></label>
        <label>Maximum players<input name="players" type="number" min={1} max={options.maxPlayers} defaultValue={8} required /></label>
      </div>
      {inventory.error && <Notice retry={inventory.refresh}>{inventory.error}</Notice>}
      <label>Starting world<select value={restoreId && !compatible.some(item => item.id === restoreId) ? 'unavailable' : restoreId}
        onChange={event => chooseRestore(event.target.value)}>
        <option value="">Generate a new world</option>
        {restoreId && !compatible.some(item => item.id === restoreId) && <option value="unavailable" disabled>Selected backup unavailable</option>}
        {compatible.map(item => <option key={item.id} value={item.id}>{date(item.createdAt)} · {bytes(item.sizeBytes)} · {item.id.slice(0, 8)}</option>)}
      </select></label>
      {requestedBackup && restoreId && inventory.value && !compatible.some(item => item.id === restoreId) &&
        <p className="form-help">The selected backup is unavailable for this hosting and version. Choose a compatible backup or select a new world.</p>}
      <label className="check"><input name="eula" type="checkbox" required /><span>I accept the <a href="https://www.minecraft.net/eula" target="_blank" rel="noreferrer">Minecraft EULA</a>.</span></label>
      <div className="form-actions"><a className="button secondary" href="/">Cancel</a>
        <button className="button primary" disabled={saving || !!(restoreId && !compatible.some(item => item.id === restoreId))}><Plus size={16} />{saving ? 'Creating…' : 'Create server'}</button></div>
    </div>
  </form>;
}

function Detail({ id }: { id: string }) {
  const get = React.useCallback(() => api.get(id), [id]);
  const getStatus = React.useCallback(() => api.status(id), [id]);
  const getLogs = React.useCallback(() => api.logs(id), [id]);
  const getWorld = React.useCallback(() => api.world(id), [id]);
  const world = useResource(getWorld, 3000);
  const record = useResource(get, 2500);
  const status = useResource(getStatus, 2500);
  const logs = useResource(getLogs, 4000);
  const [pending, setPending] = useState<Action>();
  const [error, setError] = useState('');
  const [copied, setCopied] = useState(false);
  const server = record.value;
  const address = !status.error && server?.state === 'RUNNING' ? status.value?.connectionAddress : null;

  async function act(action: Action) {
    if (server?.hosting === 'AWS' && (action === 'start' || action === 'resume' || action === 'restart')
        && !window.confirm('This will run a billable AWS EC2 instance. Continue?')) return;
    if (action === 'delete' && !window.confirm('Back up this world and delete its server? The backup remains available in Backups. An expired cloud lease may terminate before a backup completes.')) return;
    setPending(action);
    setError('');
    try {
      await api.act(id, action);
      record.refresh();
      status.refresh();
      logs.refresh();
      world.refresh();
    } catch (err) {
      setError(message(err));
    } finally {
      setPending(undefined);
    }
  }

  async function copy() {
    if (!address) return;
    try {
      await navigator.clipboard.writeText(address);
      setCopied(true);
      window.setTimeout(() => setCopied(false), 1800);
    } catch {
      setError('Clipboard access failed. You can select and copy the address manually.');
    }
  }

  const actions = server?.state === 'RUNNING' ? ['stop', 'restart', 'delete'] as const
    : server?.state === 'STOPPED' ? ['resume', 'delete'] as const
    : server && ['CREATED', 'FAILED'].includes(server.state) ? ['start', 'delete'] as const : [];
  const restore = world.value?.restore;
  const worldBusy = restore?.state === 'APPLYING' || restore?.state === 'QUEUED' && server?.hosting === 'LOCAL';
  const icons = { start: Play, resume: Play, stop: Square, restart: RotateCw, delete: Trash2 };

  return <>
    <a className="back" href="/"><ArrowLeft size={16} /> All servers</a>
    {record.error && <Notice retry={record.refresh}>{record.error}</Notice>}
    {!server && !record.error && <p role="status">Loading server…</p>}
    {server && <>
      <div className="page-heading">
        <div><div className="title-line"><h1>{server.name}</h1><Badge state={server.state} /></div><p>Minecraft Java Edition · {server.version}</p></div>
        <div className="actions">{actions.map(action => {
          const Icon = icons[action];
          return <button className={'button ' + ((action === 'start' || action === 'resume') ? 'primary' : action === 'delete' ? 'danger' : 'secondary')}
            key={action} disabled={!!pending || worldBusy || (action === 'start' || action === 'resume') && restore?.state === 'FAILED'} onClick={() => void act(action)}><Icon size={16} />
            {pending === action ? 'Submitting…' : action[0].toUpperCase() + action.slice(1)}</button>;
        })}</div>
      </div>
      {error && <Notice>{error}</Notice>}
      {server.failure && <Notice>{server.failure}</Notice>}
      <div className="monitor-link"><a className="button secondary" href={'/servers/' + id + '/monitoring'}>
        <ChartNoAxesCombined size={16} /> Infrastructure monitoring</a></div>
      {server.pendingOperation === 'HIBERNATE' &&
        <p className="idle-banner" role="status">Idle shutdown in progress. GameCloud is checking admission and verifying a world backup.</p>}
      <div className="details-grid">
        <section className="panel"><div className="panel-heading"><h2><Box size={17} /> Configuration</h2></div>
          <dl><div><dt>Hosting</dt><dd>{server.hosting === 'AWS' ? 'AWS EC2' : 'Local Docker'}</dd></div>
            {server.region && <div><dt>Region and instance</dt><dd>{server.region} · {server.instanceType}</dd></div>}
            {server.expiresAt && <div><dt>Lease expires</dt><dd>{date(server.expiresAt)}</dd></div>}
            {server.players && <div><dt>Allowed players</dt><dd>{server.players.replaceAll(',', ', ')}</dd></div>}
            <div><dt>Minecraft version</dt><dd>{server.version}</dd></div>
            <div><dt><HardDrive size={15} /> Heap memory</dt><dd>{gib(server.memoryMib)}</dd></div>
            <div><dt><Users size={15} /> Max players</dt><dd>{server.maxPlayers}</dd></div>
            <div><dt>Created</dt><dd>{date(server.createdAt)}</dd></div></dl></section>
        <section className="panel"><div className="panel-heading"><h2><Activity size={17} /> Runtime</h2></div>
          <div className="runtime">{status.error && <Notice retry={status.refresh}>{status.error}</Notice>}
            <span className="field-caption">Connection address</span>
            <div className="address"><code>{address ?? 'Available when Minecraft is ready'}</code>
              {address && <button className="icon-button" aria-label={copied ? 'Copied' : 'Copy address'} onClick={() => void copy()}>{copied ? <Check size={17} /> : <Copy size={17} />}</button>}</div>
          </div>
          <dl><div><dt>{server.hosting === 'AWS' ? 'EC2 state' : 'Container state'}</dt><dd>{status.error ? 'Unavailable' : status.value?.runtime.containerState ?? 'Checking…'}</dd></div>
            <div><dt>Health</dt><dd>{status.error ? 'Unavailable' : status.value?.runtime.health ?? '—'}</dd></div></dl></section>
      </div>
      {server.state !== 'DELETED' && <PlayerPanel server={server} />}
      {world.error && <Notice retry={world.refresh}>{world.error}</Notice>}
      {server.state !== 'DELETED' && <WorldPanel server={server} overview={world.value} refresh={world.refresh} />}
      <section className="panel log-panel"><div className="panel-heading"><h2><Terminal size={17} /> {server.hosting === 'AWS' ? 'EC2 console output' : 'Server logs'}</h2>
        <button className="button quiet" onClick={logs.refresh}><RotateCw size={14} /> Refresh</button></div>
        {logs.error && <Notice retry={logs.refresh}>{logs.error}</Notice>}
        <pre tabIndex={0}>{logs.value?.text || (logs.value ? 'No server output yet.' : logs.error ? 'Logs unavailable.' : 'Loading logs…')}</pre>
      </section>
      <ServerHistory id={id} />
    </>}
  </>;
}

function bytes(value: number) {
  if (value < 1024) return value + ' B';
  if (value < 1024 ** 2) return (value / 1024).toFixed(1) + ' KiB';
  if (value < 1024 ** 3) return (value / 1024 ** 2).toFixed(1) + ' MiB';
  return (value / 1024 ** 3).toFixed(2) + ' GiB';
}

const backupLabel: Record<Backup['state'], string> = {
  QUEUED: 'Queued', CREATING: 'Backing up', READY: 'Verified', FAILED: 'Failed',
  DELETING: 'Deleting', DELETED: 'Deleted',
};

function BackupHistory({ items, remove, showSource }: {
  items: Backup[]; remove: (id: string) => void; showSource: boolean;
}) {
  if (!items.length) return <p className="world-empty">No backups yet.</p>;
  return <ScrollableTable label="Backup history table">
    <thead><tr><th>Created</th><th>World</th><th>Size</th><th>Status</th><th>Actions</th></tr></thead>
    <tbody>{items.map(item => <tr key={item.id}>
      <td>{date(item.createdAt)}{showSource && <small>Server {item.serverId.slice(0, 8)}</small>}</td>
      <td>{item.minecraftVersion} · {item.hosting === 'AWS' ? 'AWS' : 'Docker'}<small>{item.kind.toLowerCase()}</small></td>
      <td>{item.sizeBytes ? bytes(item.sizeBytes) : '—'}</td>
      <td><span className={'badge ' + (item.state === 'READY' ? 'state-running' :
        item.state === 'FAILED' ? 'state-failed' : 'state-starting')}><i />{backupLabel[item.state]}</span>
        {item.failure && <small className="backup-error">{item.failure}</small>}</td>
      <td><div className="backup-actions">
        {item.state === 'READY' && <a className="button secondary" href={'/servers/new?restore=' + item.id}>Restore to new</a>}
        {(item.state === 'READY' || item.state === 'FAILED') &&
          <button type="button" className="icon-button" aria-label={'Delete backup from ' + date(item.createdAt)}
            onClick={() => remove(item.id)}><Trash2 size={15} /></button>}
      </div></td>
    </tr>)}</tbody>
  </ScrollableTable>;
}

function Usage({ inventory }: { inventory: BackupInventory }) {
  return <span>{bytes(inventory.storedBytes)} of {bytes(inventory.maxBytes)} · {inventory.count}/{inventory.maxBackups} slots</span>;
}

function Backups() {
  const inventory = useResource(api.backups, 3000);
  const [error, setError] = useState('');
  async function remove(id: string) {
    if (!window.confirm('Permanently remove this recovery point from GameCloud?')) return;
    setError('');
    try { await api.deleteBackup(id); inventory.refresh(); }
    catch (err) { setError(message(err)); }
  }
  return <>
    <div className="page-heading"><div><h1>World backups</h1><p>Recover verified worlds from your Minecraft servers.</p></div></div>
    {(error || inventory.error) && <Notice retry={inventory.refresh}>{error || inventory.error}</Notice>}
    <section className="panel">
      <div className="panel-heading"><h2>Backup history</h2>{inventory.value && <Usage inventory={inventory.value} />}</div>
      {inventory.value ? <BackupHistory items={inventory.value.backups} remove={id => void remove(id)} showSource />
        : !inventory.error && <p className="world-empty" role="status">Loading backups…</p>}
    </section>
  </>;
}

function WorldPanel({ server, overview, refresh }: { server: Server; overview?: WorldOverview; refresh: () => void }) {
  const inventory = useResource(api.backups, 4000);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [selected, select] = useState('');
  const backups = inventory.value?.backups ?? [];
  const history = backups.filter(item => item.serverId === server.id);
  const compatible = backups.filter(item => item.state === 'READY' && item.hosting === server.hosting
    && item.minecraftVersion === server.version);
  const backupAlerts = useResource(api.alerts, 10000);
  const incident = backupAlerts.value?.find(item => item.serverId === server.id && !item.resolvedAt
    && (item.kind === 'BACKUP_FAILED' || item.kind === 'STALE_BACKUP'));
  const pending = history.some(item => item.state === 'QUEUED' || item.state === 'CREATING');
  const restore = overview?.restore;
  const restoring = restore?.state === 'APPLYING' || restore?.state === 'QUEUED';
  const canBackUp = (server.state === 'RUNNING' || server.state === 'STOPPED' && server.hosting === 'LOCAL')
    && !pending && !restoring;
  const canRestore = (server.state === 'STOPPED' || server.state === 'CREATED'
    || server.state === 'FAILED' && server.hosting === 'AWS' && restore?.state === 'FAILED') && !pending && !restoring;

  async function perform(operation: () => Promise<unknown>) {
    setBusy(true);
    setError('');
    try {
      await operation();
      refresh();
      inventory.refresh();
    } catch (err) {
      setError(message(err));
    } finally {
      setBusy(false);
    }
  }

  return <section className="panel world-panel">
    <div className="panel-heading"><h2><HardDrive size={17} /> World recovery</h2>
      <button className="button secondary" disabled={busy || !canBackUp}
        onClick={() => void perform(() => api.backup(server.id))}>Create backup</button></div>
    <div className="world-content">
      {(error || inventory.error) && <Notice retry={inventory.refresh}>{error || inventory.error}</Notice>}
      {restore?.failure && <Notice>{restore.failure}</Notice>}
      <div className="world-meta">
        <span>Last verified backup <strong>{overview?.lastSuccessful ? date(overview.lastSuccessful.createdAt) : '—'}</strong></span>
        {inventory.value && <Usage inventory={inventory.value} />}
        {incident && <span className={'badge ' + (incident.kind === 'BACKUP_FAILED' ? 'state-failed' : 'state-starting')}>
          <i />{incident.kind === 'BACKUP_FAILED' ? 'Backup failed' : 'Backup is stale'}</span>}
      </div>
      {server.hosting === 'AWS' && <p className="form-help">Emergency lease expiry can end the server before its next backup. Progress after the last verified backup may be lost.</p>}
      {restore && <p className="form-help" role="status">Restoration {restore.state.toLowerCase()}
        {restore.state === 'QUEUED' && server.hosting === 'AWS' ? ' · applies during the next start' : ''}</p>}
      {overview && <div className="world-controls">
        <form key={overview.schedule.minutes ?? 'off'} onSubmit={event => {
          event.preventDefault();
          const value = String(new FormData(event.currentTarget).get('minutes')).trim();
          void perform(() => api.schedule(server.id, value ? Number(value) : null));
        }}>
          <label>Automatic backup (minutes)<input name="minutes" type="number" min={5} max={1440}
            placeholder="Off" defaultValue={overview.schedule.minutes ?? ''} /></label>
          <button className="button secondary" disabled={busy}>Save interval</button>
        </form>
        {canRestore && !!compatible.length && <form onSubmit={event => {
          event.preventDefault();
          const replaces = server.state !== 'CREATED';
          if (!selected || replaces && !window.confirm('Replace this stopped server’s current world with the selected backup?')) return;
          void perform(() => api.restore(server.id, selected, replaces));
        }}>
          <label>Restore point<select value={selected} onChange={event => select(event.target.value)} required>
            <option value="">Select backup</option>
            {compatible.map(item => <option key={item.id} value={item.id}>{date(item.createdAt)} · {item.id.slice(0, 8)}</option>)}
          </select></label>
          <button className="button secondary" disabled={busy || !selected}>Restore world</button>
        </form>}
      </div>}
    </div>
    {inventory.value && <BackupHistory items={history} showSource={false} remove={id => {
      if (window.confirm('Permanently remove this recovery point from GameCloud?')) void perform(() => api.deleteBackup(id));
    }} />}
  </section>;
}

function duration(seconds: number) {
  const value = Math.max(0, Math.floor(seconds));
  const hours = Math.floor(value / 3600);
  const minutes = Math.floor(value / 60) % 60;
  return hours ? hours + 'h ' + minutes + 'm' : minutes ? minutes + 'm ' + value % 60 + 's' : value + 's';
}

const monitoringLabels: Record<PlayerActivity['health'], string> = {
  OFFLINE: 'Offline', STARTING: 'Starting', SHUTTING_DOWN: 'Shutting down', EMPTY: 'No players connected', ACTIVE: 'Players connected',
  UNREACHABLE: 'Unreachable', STALE: 'Stale observation', UNKNOWN: 'Awaiting observation',
};

function PlayerPanel({ server }: { server: Server }) {
  const read = React.useCallback(() => api.activity(server.id), [server.id]);
  const activity = useResource(read, 3000);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const current = activity.value;
  const canEdit = !busy && server.pendingOperation !== 'HIBERNATE';
  const countdown = current?.estimatedShutdownAt
    ? duration((new Date(current.estimatedShutdownAt).getTime() - Date.now()) / 1000) : '—';

  async function change(operation: () => Promise<PlayerActivity>) {
    setBusy(true); setError('');
    try { await operation(); activity.refresh(); }
    catch (err) { setError(message(err)); }
    finally { setBusy(false); }
  }

  return <section className="panel ops-panel">
    <div className="panel-heading"><h2><Activity size={17} /> Player activity</h2>
      <span>{current && monitoringLabels[current.health]}</span></div>
    <div className="world-content">
      {(error || activity.error) && <Notice retry={activity.refresh}>{error || activity.error}</Notice>}
      {!current && !activity.error && <p className="form-help" role="status">Checking Minecraft activity…</p>}
      {current && <>
        <div className="ops-metrics">
          <div><span>Players</span><strong>{current.online == null ? '—' : current.online + ' / ' + current.capacity}</strong></div>
          <div><span>Uptime</span><strong>{server.state === 'RUNNING' ? duration(current.uptimeSeconds) : '—'}</strong></div>
          <div><span>Idle time</span><strong>{current.idleSeconds == null ? '—' : duration(current.idleSeconds)}</strong></div>
          <div><span>Idle shutdown in</span><strong>{countdown}</strong></div>
        </div>
        <p className="form-help">Last observed {current.lastObservedAt ? date(current.lastObservedAt) : '—'} · Last player activity {current.lastActiveAt ? date(current.lastActiveAt) : '—'} · {current.consecutiveFailures} consecutive failures</p>
        {current.admissionClosed && <p className="form-help" role="status">Player admission is temporarily closed.</p>}
        {current.suspendedUntil && new Date(current.suspendedUntil).getTime() > Date.now() &&
          <p className="form-help">Idle shutdown paused until {date(current.suspendedUntil)}.</p>}
        <form className="idle-policy" key={[current.enabled, current.idleMinutes, current.action].join(':')} onSubmit={event => {
          event.preventDefault();
          const data = new FormData(event.currentTarget);
          const config: ActivityPolicy = { enabled: data.get('enabled') === 'on',
            minutes: Number(data.get('minutes')), action: data.get('action') === 'TERMINATE' ? 'TERMINATE' : 'STOP' };
          void change(() => api.policy(server.id, config));
        }}>
          <label className="check"><input name="enabled" type="checkbox" defaultChecked={current.enabled} disabled={!canEdit} /> Automatic idle shutdown</label>
          <label>Idle timeout (minutes)<input name="minutes" type="number" min={1} max={120} required
            defaultValue={current.idleMinutes} disabled={!canEdit} /></label>
          {server.hosting === 'AWS' && <label>Cloud action<select name="action" defaultValue={current.action} disabled={!canEdit}>
            <option value="STOP">Stop instance</option><option value="TERMINATE">Terminate instance and restore on resume</option></select></label>}
          <button className="button secondary" disabled={!canEdit}>Save policy</button>
        </form>
        {current.enabled && <div className="idle-buttons">
          <button className="button secondary" disabled={!canEdit || !current.estimatedShutdownAt}
            onClick={() => void change(() => api.suspend(server.id, null))}>Reset countdown</button>
          <button className="button secondary" disabled={!canEdit}
            onClick={() => void change(() => api.suspend(server.id, 30))}>Pause for 30 min</button>
          {current.suspendedUntil && <button className="button quiet" disabled={!canEdit}
            onClick={() => void change(() => api.suspend(server.id, 0))}>End pause</button>}
        </div>}
      </>}
    </div>
  </section>;
}

const money = (usd: number) => '$' + usd.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 5 });
function UsageMetrics({ totals }: { totals: UsageTotals }) {
  return <div className="ops-metrics">
    <div><span>Observed compute</span><strong>{duration(totals.computeMs / 1000)}</strong></div>
    <div><span>Observed active</span><strong>{duration(totals.activeMs / 1000)}</strong></div>
    <div><span>Observed idle</span><strong>{duration(totals.idleMs / 1000)}</strong></div>
    <div><span>Idle shutdowns</span><strong>{totals.automaticShutdowns}</strong></div>
  </div>;
}

function UsageContent({ report, summary = false }: { report: UsageReport; summary?: boolean }) {
  const totals = report.totals;
  return <div className="world-content">
    <UsageMetrics totals={totals} />
    <p className="form-help">{duration(totals.unclassifiedMs / 1000)} of compute could not be classified as active or idle.</p>
    {totals.baselineMs > 0 && <p className="form-help">{totals.runtimeReductionPercent.toFixed(1)}% less observed compute
      across {duration(totals.baselineMs / 1000)} of equivalent always-on runtime.</p>}
    {report.servers.length ? <>
      <div className="usage-comparison">
        {report.servers.map(item => <div key={item.serverId} className="usage-row">
          <div><a href={'/servers/' + item.serverId}>{item.name}</a>
            <small>{item.instanceType ?? 'Local Docker'} · {gib(item.memoryMib)} · {date(item.from)} to {date(item.to)}</small></div>
          <div className="usage-bar" role="img" aria-label={duration(item.totals.computeMs / 1000) + ' observed out of '
            + duration(item.totals.baselineMs / 1000) + ' always-on baseline'}>
            <div style={{ width: Math.max(0, 100 - item.totals.runtimeReductionPercent) + '%' }} /></div>
          <span>{item.totals.runtimeReductionPercent.toFixed(1)}% less runtime{item.computeUsdPerHour != null &&
            ' · ' + money(item.computeUsdPerHour) + '/hour assumed'}</span>
        </div>)}
      </div>
      <p className="form-help">Blue shows observed runtime. The full bar represents the same hardware running continuously over that server’s comparison window.</p>
    </> : <p className="form-help">Usage appears after Minecraft infrastructure has been observed running.</p>}
    {report.servers.some(item => item.hosting === 'AWS') && <>
      <div className="ops-metrics cost-metrics">
        <div><span>Estimated compute</span><strong>{money(totals.estimatedComputeUsd)}</strong></div>
        <div><span>Estimated always-on</span><strong>{money(totals.estimatedAlwaysOnUsd)}</strong></div>
        <div><span>Estimated compute avoided</span><strong>{money(totals.estimatedAvoidedUsd)}</strong></div>
      </div>
      <p className="form-help">Estimates only. Public IPv4 {money(totals.estimatedIpv4Usd)} at {money(report.ipv4UsdPerHour)}/hour.
        Current cloud backup storage {bytes(report.cloudStoredBytes)} is estimated at {money(report.estimatedMonthlyStorageUsd)}/month.
        EBS, version history, transfer and taxes are excluded.</p>
    </>}
    {!summary && report.sessions.length > 0 && <ScrollableTable label="Compute session table" className="usage-history">
      <thead><tr><th>Provisioned</th><th>Configuration</th><th>Compute</th><th>Ended</th><th>Reason</th></tr></thead>
      <tbody>{report.sessions.map(item => <tr key={item.id}>
        <td>{date(item.provisionedAt)}</td><td>{item.instanceType ?? 'Docker'} · {gib(item.memoryMib)}</td>
        <td>{item.computeAt && item.lastComputeAt
          ? duration((Date.parse(item.lastComputeAt) - Date.parse(item.computeAt)) / 1000) : '—'}</td>
        <td>{item.endedAt ? date(item.endedAt) : '—'}</td><td>{item.reason?.toLowerCase().replaceAll('_', ' ') ?? 'Open'}</td>
      </tr>)}</tbody>
    </ScrollableTable>}
  </div>;
}

function UsagePage() {
  const report = useResource(api.usage, 10000);
  return <>
    <div className="page-heading"><div><h1>Compute usage</h1><p>Observed runtime and same-hardware always-on estimates.</p></div></div>
    {report.error && <Notice retry={report.refresh}>{report.error}</Notice>}
    <section className="panel"><div className="panel-heading"><h2>Account comparison</h2></div>
      {report.value ? <UsageContent report={report.value} /> : !report.error && <p className="world-empty">Loading usage…</p>}
    </section>
  </>;
}

function ServerHistory({ id }: { id: string }) {
  const fetchUsage = React.useCallback(() => api.serverUsage(id), [id]);
  const fetchTimeline = React.useCallback(() => api.timeline(id), [id]);
  const usage = useResource(fetchUsage, 10000);
  const timeline = useResource(fetchTimeline, 8000);
  return <>
    <section className="panel ops-panel"><div className="panel-heading"><h2>Compute history</h2></div>
      {usage.error && <Notice retry={usage.refresh}>{usage.error}</Notice>}
      {usage.value && <UsageContent report={usage.value} />}
    </section>
    <section className="panel ops-panel"><div className="panel-heading"><h2>Activity timeline</h2></div>
      {timeline.error && <Notice retry={timeline.refresh}>{timeline.error}</Notice>}
      {timeline.value?.length ? <ol className="timeline">{timeline.value.map((event, index) =>
        <li key={event.at + event.kind + index}><span>{event.description}</span><time dateTime={event.at}>{date(event.at)}</time></li>)}</ol>
        : <p className="world-empty">{timeline.value ? 'No recorded activity.' : 'Loading activity…'}</p>}
    </section>
  </>;
}

function AlertsPage() {
  const alerts = useResource(api.alerts, 6000);
  return <>
    <div className="page-heading"><div><h1>Operational alerts</h1><p>Monitoring, backup, lifecycle, and quota incidents.</p></div></div>
    {alerts.error && <Notice retry={alerts.refresh}>{alerts.error}</Notice>}
    <section className="panel"><div className="panel-heading"><h2>Notifications</h2>
      {alerts.value && <span>{alerts.value.filter(item => !item.resolvedAt).length} open</span>}</div>
      {alerts.value?.length ? <ol className="timeline alert-list">{alerts.value.map(item =>
        <li key={item.id}><div><span className={'badge ' + (item.severity === 'ERROR' ? 'state-failed' : 'state-starting')}>
          <i />{item.severity === 'ERROR' ? 'Error' : item.severity === 'INFO' ? 'Info' : 'Warning'}</span>
          <span className="alert-state">{item.resolvedAt ? 'Resolved ' + date(item.resolvedAt) : 'Open'}</span>
          <p>{item.description}</p>{item.serverId && <a href={'/servers/' + item.serverId}>View server</a>}</div>
          <time dateTime={item.openedAt}>{date(item.openedAt)}</time></li>)}</ol>
        : <p className="world-empty">{alerts.value ? 'No incidents recorded.' : 'Loading alerts…'}</p>}
    </section>
  </>;
}

function InfrastructureMonitoring({ id }: { id: string }) {
  const getServer = React.useCallback(() => api.get(id), [id]);
  const getMonitor = React.useCallback(() => api.monitor(id), [id]);
  const getActivity = React.useCallback(() => api.activity(id), [id]);
  const server = useResource(getServer, 8000);
  const monitor = useResource(getMonitor, 8000);
  const activity = useResource(getActivity, 8000);
  const [error, setError] = useState('');
  const [saving, setSaving] = useState(false);
  const view = monitor.value;
  const recovery = view?.recovery;
  const resource = view?.resource;
  const history = view?.history ?? [];
  const finished = history.filter(entry => entry.finishedAt).slice(0, 8);
  const elapsed = (entry: typeof history[number]) => entry.finishedAt
    ? Math.max(0, (Date.parse(entry.finishedAt) - Date.parse(entry.startedAt)) / 1000) : null;
  const longest = Math.max(1, ...finished.map(entry => elapsed(entry) ?? 0));
  const label = (value: string) => value.toLowerCase().replaceAll('_', ' ');

  async function save(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault();
    setSaving(true); setError('');
    const data = new FormData(event.currentTarget);
    try {
      await api.configureRecovery(id, data.get('enabled') === 'on', Number(data.get('attempts')));
      monitor.refresh();
    } catch (err) { setError(message(err)); }
    finally { setSaving(false); }
  }

  return <>
    <a href={'/servers/' + id} className="back-link">← Server details</a>
    <div className="page-heading"><div><h1>Infrastructure monitoring</h1>
      <p>{server.value?.name ?? 'Minecraft server'}</p></div></div>
    {error && <Notice>{error}</Notice>}
    {(server.error || monitor.error || activity.error) &&
      <Notice retry={() => {
        server.refresh();
        monitor.refresh();
        activity.refresh();
      }}>{server.error || monitor.error || activity.error}</Notice>}
    <section className="panel ops-panel">
      <div className="panel-heading"><h2><Activity size={17} /> Runtime health</h2>
        <span>{activity.value ? monitoringLabels[activity.value.health] : 'Awaiting observation'}</span></div>
      <div className="world-content">
        <div className="ops-metrics">
          <div><span>Container CPU</span><strong>{resource ? resource.cpuPercent.toFixed(1) + '%' : 'Unavailable'}</strong></div>
          <div><span>Container memory</span><strong>{resource ? bytes(resource.memoryBytes) : 'Unavailable'}</strong>
            {resource && <span>Limit {bytes(resource.memoryLimitBytes)}</span>}</div>
          <div><span>Last verified backup</span><strong>{view?.lastBackupAt ? date(view.lastBackupAt) : '—'}</strong></div>
        </div>
        {resource && <meter className="resource-meter" aria-label="Container memory utilization"
          min={0} max={resource.memoryLimitBytes} value={resource.memoryBytes} />}
        {resource && <p className="form-help">Docker reports CPU across allocated cores. A fully used core is 100%.</p>}
        {view && <p className="form-help">Deployment notifications {view.externalAlertsEnabled ? 'enabled' : 'disabled'}.
          Webhook credentials are configured by the deployment operator.</p>}
      </div>
    </section>
    {recovery && <section className="panel ops-panel">
      <div className="panel-heading"><h2><RotateCw size={17} /> Automatic recovery</h2>
        <span>{recovery.recovering ? 'Recovery in progress' : recovery.policy.candidate ? 'Failure awaiting recovery' : 'Idle'}</span></div>
      <div className="world-content">
        <p className="form-help">{recovery.recoveryPointWarning}</p>
        <p className="form-help">{recovery.policy.attempts} of {recovery.policy.maxAttempts} attempts used
          {recovery.policy.nextAt && ' · Eligible ' + date(recovery.policy.nextAt)}
          {recovery.policy.lastAttemptAt && ' · Last attempt ' + date(recovery.policy.lastAttemptAt)}</p>
        <form className="idle-policy" onSubmit={save} key={String(recovery.policy.enabled) + recovery.policy.maxAttempts}>
          <label className="check"><input type="checkbox" name="enabled" defaultChecked={recovery.policy.enabled} />
            Recover confirmed infrastructure failures</label>
          <label>Attempt limit<input type="number" name="attempts" min={1} max={3} required defaultValue={recovery.policy.maxAttempts} /></label>
          <button className="button secondary" disabled={saving || server.value?.state === 'DELETED'}>Save recovery policy</button>
        </form>
      </div>
    </section>}
    <section className="panel ops-panel">
      <div className="panel-heading"><h2>Operation history</h2>{view && <span>{history.length} recorded</span>}</div>
      {!!finished.length && <div className="world-content usage-comparison" aria-label="Recent completed operation durations">
        {finished.map(entry => <div className="usage-row" key={entry.id}>
          <span>{label(entry.kind)}</span>
          <div className="usage-bar"><div style={{width: ((elapsed(entry) ?? 0) / longest * 100) + '%'}} /></div>
          <span>{elapsed(entry)?.toFixed(1)} s · {label(entry.status)}</span>
        </div>)}
      </div>}
      {history.length ? <ScrollableTable label="Operation history table" className="history-scroll">
        <thead><tr><th>Operation</th><th>Started</th><th>Completed</th><th>Outcome</th><th>Retries</th></tr></thead>
        <tbody>{history.map(entry => <tr key={entry.id}>
          <td>{label(entry.kind)}<small>{entry.id.slice(0,8)}</small></td><td>{date(entry.startedAt)}</td>
          <td>{entry.finishedAt ? date(entry.finishedAt) : '—'}</td>
          <td><span className={'badge ' + (entry.status === 'FAILED' ? 'state-failed' :
            entry.status === 'SUCCEEDED' ? 'state-running' : 'state-starting')}><i />{label(entry.status)}</span>
            {entry.failureCategory && <small>{label(entry.failureCategory)}</small>}</td>
          <td>{entry.retries}{entry.recoveries > 0 && <small>{entry.recoveries} abandoned claims recovered</small>}
            {entry.retryAt && <small>Next {date(entry.retryAt)}</small>}</td>
        </tr>)}</tbody>
      </ScrollableTable> : <p className="world-empty">{view ? 'No operations recorded yet.' : 'Loading operation history…'}</p>}
    </section>
  </>;
}

function SignIn() {
  const options = useResource(api.csrf);
  const [registering, setRegistering] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const input = new FormData(event.currentTarget);
    const username = String(input.get('username'));
    const password = String(input.get('password'));
    setBusy(true);
    setError('');
    try {
      if (registering) await api.register(username, password);
      await api.login(username, password);
      window.location.reload();
    } catch (err) {
      setError(message(err));
      setBusy(false);
    }
  }

  return <main className="auth-page">
    <div className="brand"><span className="brand-icon"><Cloud size={21} /></span>GameCloud</div>
    <form className="panel" onSubmit={submit}>
      <div className="panel-heading"><h2>{registering ? 'Create account' : 'Sign in'}</h2></div>
      <div className="form-content">
        {error && <Notice>{error}</Notice>}
        {options.error && <Notice retry={options.refresh}>{options.error}</Notice>}
        <label>Username<input name="username" required autoComplete="username" maxLength={32} /></label>
        <label>Password<input name="password" required type="password" minLength={registering ? 12 : undefined}
          maxLength={72} autoComplete={registering ? 'new-password' : 'current-password'} /></label>
        <div className="form-actions">
          {options.value?.registrationEnabled && <button className="button quiet" type="button" disabled={busy}
            onClick={() => { setRegistering(!registering); setError(''); }}>
            {registering ? 'Back to sign in' : 'Create account'}</button>}
          <button className="button primary" disabled={busy || !options.value}>
            {busy ? 'Submitting…' : registering ? 'Register' : 'Sign in'}</button>
        </div>
      </div>
    </form>
  </main>;
}

function App() {
  const session = useResource(api.session, 30000);
  if (session.error) return <main><Notice retry={session.refresh}>{session.error}</Notice></main>;
  if (session.value === undefined) return <main role="status">Loading GameCloud…</main>;
  if (!session.value) return <SignIn />;
  const path = window.location.pathname;
  const monitorPath = path.match(/^\/servers\/([^/]+)\/monitoring$/);
  if (monitorPath) return <Shell session={session.value} page="monitoring"><InfrastructureMonitoring id={monitorPath[1]} /></Shell>;
  if (path === '/alerts') return <Shell session={session.value} page="alerts"><AlertsPage /></Shell>;
  if (path === '/usage') return <Shell session={session.value} page="usage"><UsagePage /></Shell>;
  if (path === '/backups') return <Shell session={session.value} page="backups"><Backups /></Shell>;
  if (path === '/servers/new') return <Shell session={session.value} page="create"><Create /></Shell>;
  const detail = /^\/servers\/([0-9a-f-]{36})$/i.exec(path);
  if (detail) return <Shell session={session.value} page="detail"><Detail id={detail[1]} /></Shell>;
  if (path === '/') return <Shell session={session.value} page="overview"><Overview /></Shell>;
  return <Shell session={session.value} page="overview"><h1>Page not found</h1><a className="back" href="/">Back to servers</a></Shell>;
}

createRoot(document.getElementById('root')!).render(<App />);
