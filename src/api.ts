import Native from './specs/NativeBookmarks';

export type Item = {
  id: string;
  url: string;
  title: string;
  author: string;
  summary: string;
  text: string;
  notes: string;
  noteImages?: string[];
  noteImageUris?: Record<string, string>;
  tags: string[];
  suggestions: string[];
  dismissed: string[];
  images: string[];
  savedAt: number;
  unread?: boolean;
  note?: boolean;
  archived?: boolean;
  canCapture?: boolean;
  embed?: {src: string; title: string};
  version: string;
  snippet?: string;
  altText?: string;
  links?: string[];
  original?: Pick<Item, 'url' | 'title' | 'summary' | 'notes' | 'noteImages' | 'tags' | 'suggestions' | 'dismissed' | 'unread'>;
};

export function sameNoteImages(a: string[] = [], b: string[] = []) {
  return a === b || (a.length === b.length && a.every((hash, i) => hash === b[i]));
}

export type ImportOutcome = {saved: number; skipped: number; failed: number; failures: string[]};

type ImportRow = {index: number; title: string; url?: string};
export type ImportPreview = {
  token: string;
  folders: string[];
  items: ImportRow[];
  duplicates: ImportRow[];
  conflicts: number;
  failed: number;
  warnings: string[];
  failures: string[];
  notes: number;
  unread: number;
};

export type BulkAction = 'approve' | 'dismiss' | 'addTag' | 'removeTag' | 'unread' | 'read' | 'delete' | 'renameTag' | 'mergeTag' | 'deleteTag';
export type MergeTarget = {label: string; count: number; reason?: string};

export type SyncSnapshot = {pending: number; synced: Record<string, boolean>};

type ProcessingJob = {
  queue: string; kind: 'extract' | 'enrich'; id: string; title: string; url: string;
  message: string; attempts: number; retryAt: number;
};

export type Settings = {
  web: {
    hostname: string;
    hasPassword: boolean;
    chromePaired: boolean;
    chromeCode?: string;
    chromeCodeMs?: number;
    state: 'off' | 'starting' | 'running' | 'paused' | 'stopping' | 'error';
    confirmToken?: string;
    wifiAddress?: string;
    url: string;
    ipUrl: string;
    fingerprint: string;
    error: string;
  };
  dropboxKey: string;
  xClientId: string;
  ai: 'off' | 'local' | 'remote';
  endpoint: string;
  model: string;
  xAuto: boolean;
  useGo: boolean;
  dropboxConnected: boolean;
  syncStatus: string;
  syncRunning: boolean;
  syncPending: number;
  syncError: string;
  syncLast: number;
  syncAfter: number;
  syncUploaded: number;
  syncDownloaded: number;
  modelStatus: string;
  modelError: string;
  xConnected: boolean;
  hasApiKey: boolean;
  hasGoKey: boolean;
  hasModel: boolean;
  localName: string;
  processing: {
    total: number;
    queued: number;
    active: number;
    retry: number;
    nextRetry: number;
    failed: number;
    failures: ProcessingJob[];
    browser: number;
    browserJobs: ProcessingJob[];
    extract: number;
    enrich: number;
  };
  error: string;
};

export const api = {
  async list(query: string, cursor: string): Promise<{rows: Item[]; next: string}> {
    return JSON.parse(await Native.list(query, cursor));
  },
  async get(id: string): Promise<Item | null> {
    const item: Item | null = JSON.parse(await Native.get(id));
    if (item) {
      const {url, title, summary, notes, noteImages = [], tags, suggestions, dismissed, unread} = item;
      item.original = {url, title, summary, notes, noteImages, tags, suggestions, dismissed, unread};
    }
    return item;
  },
  save: (url: string, description = '', unread = false, notes = '', noteImages: string[] = []) =>
    Native.save(url, description, unread, notes, JSON.stringify(noteImages)),
  createNote: (title: string, body: string, unread: boolean, noteImages: string[] = []) =>
    Native.createNote(title, body, unread, JSON.stringify(noteImages)),
  async pickNoteImages(): Promise<Record<string, string>> {
    return JSON.parse(await Native.pickNoteImages());
  },
  async pasteNoteImages(): Promise<Record<string, string>> {
    return JSON.parse(await Native.pasteNoteImages());
  },
  capturePage: (id: string) => Native.capturePage(id),
  captureMissing: () => Native.captureMissing(),
  async tagList(): Promise<{label: string; count: number}[]> {
    return JSON.parse(await Native.tagList());
  },
  async mergeTargets(tag: string): Promise<MergeTarget[]> {
    return JSON.parse(await Native.mergeTargets(tag));
  },
  bulk: (action: BulkAction, items: Item[], tag = '', replacement = '') =>
    Native.bulk(action, JSON.stringify(items.map(({id, version}) => ({id, version}))), tag, replacement),
  takeImport: () => Native.takeImport(),
  async pickImport(): Promise<ImportPreview> {
    return JSON.parse(await Native.pickImport());
  },
  async previewImport(text: string): Promise<ImportPreview> {
    return JSON.parse(await Native.previewImport(text));
  },
  async importFolders(token: string, folders: string[]): Promise<ImportPreview> {
    return JSON.parse(await Native.importFolders(token, JSON.stringify(folders)));
  },
  async commitImport(token: string, folders: string[], selection: number[], tags: string[]): Promise<ImportOutcome> {
    return JSON.parse(await Native.commitImport(token, JSON.stringify(folders), JSON.stringify(selection), JSON.stringify(tags)));
  },
  cancelImport: (token: string) => Native.cancelImport(token),
  tagKey: (label: string) => Native.tagKey(label),
  async suggestTags({id, version, title, summary, tags, dismissed, original}: Item): Promise<string[]> {
    return JSON.parse(await Native.suggestTags(JSON.stringify({id, version, title, summary, tags, dismissed,
      original: original && {title: original.title, summary: original.summary, tags: original.tags, dismissed: original.dismissed},
    })));
  },
  edit: ({id, version, url, title, summary, notes, noteImages, tags, suggestions, dismissed, unread, original}: Item) =>
    Native.edit(JSON.stringify({id, version, url, title, summary, notes, tags, suggestions, dismissed, unread, original,
      noteImages: sameNoteImages(noteImages, original?.noteImages) ? undefined : noteImages,
    })),
  remove: (id: string) => Native.remove(id),
  open: (url: string) => Native.open(url),
  openPicture: (uri: string) => Native.openPicture(uri),
  share: (url: string) => Native.share(url),
  async syncSnapshot(ids: string): Promise<SyncSnapshot | null> {
    const snapshot = await Native.syncSnapshot(ids);
    return snapshot === null ? null : JSON.parse(snapshot);
  },
  async settings(): Promise<Settings> {
    return JSON.parse(await Native.settings());
  },
  startWeb: (hostname: string, password: string) => Native.startWeb(hostname, password),
  configure: (patch: Partial<Settings> & {apiKey?: string; goKey?: string}) =>
    Native.configure(JSON.stringify(patch)),
  action: (name: string) => Native.action(name),
  captureInBrowser: (id = '') => Native.captureInBrowser(id),
  resolveJob: ({queue, attempts}: ProcessingJob, action: 'retry' | 'skip') =>
    Native.resolveJob(queue, attempts, action),
  takeEdit: () => Native.takeEdit(),
};
