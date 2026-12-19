import {TurboModuleRegistry, type TurboModule} from 'react-native';

export interface Spec extends TurboModule {
  list(query: string, cursor: string): Promise<string>;
  get(id: string): Promise<string>;
  save(url: string, description: string, unread: boolean, notes: string, noteImages: string): Promise<string>;
  createNote(title: string, body: string, unread: boolean, noteImages: string): Promise<string>;
  pickNoteImages(): Promise<string>;
  pasteNoteImages(): Promise<string>;
  capturePage(id: string): Promise<void>;
  captureInBrowser(id: string): Promise<void>;
  captureMissing(): Promise<number>;
  tagList(): Promise<string>;
  mergeTargets(tag: string): Promise<string>;
  bulk(action: string, selection: string, tag: string, replacement: string): Promise<number>;
  takeImport(): Promise<string | null>;
  pickImport(): Promise<string>;
  previewImport(text: string): Promise<string>;
  importFolders(token: string, folders: string): Promise<string>;
  commitImport(token: string, folders: string, selection: string, tags: string): Promise<string>;
  cancelImport(token: string): Promise<void>;
  tagKey(label: string): string;
  suggestTags(draft: string): Promise<string>;
  edit(item: string): Promise<string>;
  remove(id: string): Promise<void>;
  open(url: string): Promise<void>;
  openPicture(uri: string): Promise<void>;
  share(url: string): Promise<void>;
  syncSnapshot(ids: string): Promise<string | null>;
  settings(): Promise<string>;
  startWeb(hostname: string, password: string): Promise<void>;
  reserveWebLogin(): Promise<string>;
  configure(patch: string): Promise<void>;
  action(name: string): Promise<void>;
  resolveJob(queue: string, attempts: number, action: string): Promise<void>;
  takeEdit(): Promise<string | null>;
  activateRuntime(paths: string): void;
  installedVersion(): string;
  checkApk(): Promise<string>;
  downloadApk(manifest: string): Promise<void>;
  installApk(): Promise<boolean>;
}

export default TurboModuleRegistry.getEnforcing<Spec>('Bookmarks');
