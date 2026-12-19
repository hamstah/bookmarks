import type {Settings} from '../api';

export type Draft = Partial<Pick<Settings, 'ai' | 'endpoint' | 'model' | 'useGo' | 'xClientId'>> & {
  apiKey?: string;
  goKey?: string;
};

// Only compare fields the user can actually apply. Installing a model and authorizing
// an account are independent operations, not provider edits.
export function settingsEdit(saved: Settings, draft: Draft) {
  const {ai, useGo} = {...saved, ...draft};
  const patch: Draft = {};
  if (ai !== saved.ai) patch.ai = ai;
  if (useGo !== saved.useGo) patch.useGo = useGo;
  if (ai === 'remote') {
    const endpoint = (draft.endpoint ?? saved.endpoint).trim();
    const model = (draft.model ?? saved.model).trim();
    if (endpoint !== saved.endpoint) patch.endpoint = endpoint;
    if (model !== saved.model) patch.model = model;
    if (draft.apiKey?.trim()) patch.apiKey = draft.apiKey.trim();
  }
  if (useGo && draft.goKey?.trim()) patch.goKey = draft.goKey.trim();
  const providerChanged = Object.keys(patch).length !== 0;
  if (!saved.xConnected && draft.xClientId !== undefined && draft.xClientId.trim() !== saved.xClientId) {
    patch.xClientId = draft.xClientId.trim();
  }
  let issue = '';
  if (providerChanged) {
    if (ai === 'local' && !saved.hasModel) issue = 'Install Gemma before enabling on-device summaries.';
    else if (ai === 'remote' && (!/^https:\/\/[^\s]+$/i.test(patch.endpoint ?? saved.endpoint) || !(patch.model ?? saved.model))) {
      issue = 'Enter an HTTPS endpoint and a model name.';
    } else if (ai === 'remote' && !patch.apiKey && (!saved.hasApiKey || patch.endpoint !== undefined)) {
      issue = 'Enter a text API key for this endpoint.';
    } else if (useGo && !saved.hasGoKey && !patch.goKey) issue = 'Enter an OpenCode Go key.';
  }
  return {patch, issue, providerChanged, dirty: providerChanged || patch.xClientId !== undefined,
    confirmCloud: providerChanged && (ai === 'remote' || useGo)};
}

export function syncButton(settings: Settings) {
  return {
    label: settings.syncRunning ? 'Syncing…' : settings.syncError ? 'Retry sync' : 'Sync now',
    disabled: settings.syncRunning || settings.syncAfter > Date.now(),
  };
}

export function syncLabel(settings: Settings) {
  if (!settings.dropboxConnected) return 'Not connected';
  const pending = settings.syncPending ? `${settings.syncPending} pending` : '';
  const status = settings.syncAfter > Date.now() ? `Retry at ${new Date(settings.syncAfter).toLocaleTimeString()}`
    : settings.syncStatus || (settings.syncError ? 'Sync failed' : '');
  if (pending) return status ? `${pending} · ${status}` : `${pending} · Auto-sync`;
  if (status) return status;
  if (!settings.syncLast) return 'Connected';
  const date = new Date(settings.syncLast);
  const day = date.toDateString() === new Date().toDateString() ? '' : date.toLocaleDateString() + ' ';
  return `Synced ${day}${date.toLocaleTimeString()}`;
}

export function providerLabel(saved: Settings) {
  const summary = saved.ai === 'local' ? (saved.hasModel ? `${saved.localName} active` : 'Local model missing')
    : saved.ai === 'remote' ? 'Text API active' : 'Excerpts only';
  const installed = saved.ai !== 'local' && saved.hasModel ? ` · ${saved.localName} installed, off` : '';
  return summary + installed + (saved.useGo ? ' · Go tags on' : '');
}
