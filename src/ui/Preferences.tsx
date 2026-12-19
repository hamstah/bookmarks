import React, {useEffect, useState} from 'react';
import {Alert, DeviceEventEmitter, PermissionsAndroid, Platform, Pressable, ScrollView, Text, ToastAndroid, View} from 'react-native';
import {BookmarkPlus, ChevronDown, ChevronUp, Cloud, Download, FileArchive, ListChecks, Monitor, RefreshCw, Sparkles, Upload, type LucideIcon} from 'lucide-react-native';
import {providerLabel, settingsEdit, syncButton, syncLabel, type Draft} from './settingsState';
import {UpdateButton} from './UpdateButton';
import {api, type Settings} from '../api';
import Native from '../specs/NativeBookmarks';
import {Button, colors as c, Field, Header, Hint, Label, Loading, message, Panel, s, Toggle, useTask} from './common';

function Section({icon: Icon, title, status, children}: React.PropsWithChildren<{icon: LucideIcon; title: string; status: string}>) {
  const [expanded, setExpanded] = useState(false);
  const Toggle = expanded ? ChevronUp : ChevronDown;
  return <Panel>
    <Pressable accessibilityRole="button" accessibilityState={{expanded}} style={s.row} onPress={() => setExpanded(!expanded)}>
      <Icon color={c.accent} size={23} />
      <View style={s.fill}>
        <Text style={{fontFamily: 'Display', fontSize: 17, color: c.ink}}>{title}</Text>
        <Text numberOfLines={1} adjustsFontSizeToFit style={[s.small, {color: c.muted}]}>{status}</Text>
      </View>
      <Toggle color={c.muted} size={20} />
    </Pressable>
    {expanded && <View style={{gap: 16, paddingTop: 16, borderTopWidth: 1, borderTopColor: c.line}}>{children}</View>}
  </Panel>;
}
function confirm(title: string, body: string, action: string, onPress: () => void) {
  Alert.alert(title, body, [{text: 'Cancel', style: 'cancel'}, {text: action, onPress}]);
}
const credential = {autoCapitalize: 'none', autoCorrect: false, autoComplete: 'off', importantForAutofill: 'no'} as const;
const modes = [
  {id: 'off', label: 'Excerpts'}, {id: 'local', label: 'Gemma'}, {id: 'remote', label: 'Text API'},
] as const;
type Props = {revision: number; refresh: () => void; back: () => void; startImport: () => void};

function WebAccess({web, busy, perform}: {
  web: Settings['web']; busy: boolean; perform: (task: () => Promise<void>) => void;
}) {
  const [hostname, setHostname] = useState(web.hostname);
  const [password, setPassword] = useState('');
  const running = web.state === 'running';
  const paused = web.state === 'paused';
  const active = running || paused || web.state === 'starting' || web.state === 'stopping';
  const status = {
    off: 'Off', starting: 'Starting…', running: web.url, stopping: 'Stopping…', error: 'Couldn’t start',
    paused: web.confirmToken ? `Paused · ${web.wifiAddress}` : 'Paused · Waiting for Wi-Fi',
  };
  function start() {
    perform(async () => {
      const {PERMISSIONS, RESULTS} = PermissionsAndroid;
      if (Number(Platform.Version) >= 37 && await PermissionsAndroid.request(PERMISSIONS.ACCESS_LOCAL_NETWORK) !== RESULTS.GRANTED) {
        throw new Error('Allow local network access in Android Settings.');
      }
      if (await PermissionsAndroid.request(PERMISSIONS.POST_NOTIFICATIONS) !== RESULTS.GRANTED) {
        throw new Error('Allow notifications so you can stop web access from the notification.');
      }
      await api.startWeb(hostname, password);
      setHostname(hostname.trim().toLowerCase().replace(/\.local$/, ''));
      setPassword('');
    });
  }
  return <Section title="Web access" icon={Monitor} status={status[web.state]}>
    {active ? <>
      {paused && <Button key={web.confirmToken} label="Share on this Wi-Fi" kind="primary" disabled={busy || !web.confirmToken}
        onPress={() => perform(() => api.action(`confirmWeb:${web.confirmToken}`))} />}
      <Button label="Stop web access" kind="danger" disabled={busy || web.state === 'stopping'}
        onPress={() => perform(() => api.action('stopWeb'))} />
      {running && <>
        <Text selectable style={[s.copy, {color: c.accent}]}>{web.url}</Text>
        <Text selectable style={[s.small, {color: c.sand}]}>{web.ipUrl}</Text>
        <Hint>Before accepting the certificate, compare its SHA-256 fingerprint with this one.</Hint>
        <Text selectable style={{fontFamily: 'Mono', fontSize: 13, color: c.ink}}>{web.fingerprint}</Text>
        <Button label="Reserve a sign-in" disabled={busy} onPress={() => perform(async () => {
          const code = await Native.reserveWebLogin();
          Alert.alert(code, 'If sign-in is rate limited, enter this code with your password in the browser. Valid for one attempt within 5 minutes.');
        })} />
      </>}
    </> : <>
      {!!web.error && <Text style={[s.small, {color: c.danger}]}>{web.error}</Text>}
      <Field label="Hostname (.local)" {...credential} editable={!busy} value={hostname} maxLength={69}
        onChangeText={setHostname} />
      <Field label="Web password" {...credential} secureTextEntry editable={!busy} maxLength={128}
        placeholder={web.hasPassword ? 'Saved · type to replace' : 'At least 12 characters'}
        value={password} onChangeText={setPassword} />
      <Hint>{`Use trusted Wi-Fi. Anyone with this password can read and edit your library.${web.chromePaired ? ' Changing or forgetting it also unpairs Chrome.' : ''}`}</Hint>
      <Button label="Start web access" kind="primary" onPress={start}
        disabled={busy || !hostname.trim() || (password ? password.length < 12 : !web.hasPassword)} />
      {web.hasPassword && <Button label="Forget web password" kind="danger" disabled={busy}
        onPress={() => perform(() => api.action('forgetWebPassword'))} />}
    </>}
    <View style={{gap: 8, paddingTop: 12, borderTopWidth: 1, borderTopColor: c.line}}>
      <Label>{web.chromePaired ? 'Chrome extension · Paired' : 'Chrome extension'}</Label>
      {running ? <>
        <Hint>Open the address in Chrome first. No sign-in needed. Enter the one-time code in the extension within 5 minutes. Pairing again replaces the previous browser.</Hint>
        <Text selectable accessibilityLiveRegion="polite" numberOfLines={1} adjustsFontSizeToFit
          style={{fontFamily: 'Mono', fontSize: 24, color: web.chromeCode ? c.accent : c.muted}}>
          {web.chromeCode || 'No active code'}
        </Text>
      </> : <Hint>{web.chromePaired ? 'Start web access to save links over Wi-Fi.' : 'Start web access to pair Chrome.'}</Hint>}
      {(running || web.chromePaired) && <View style={s.wrap}>
        {running && <Button label="Generate code" disabled={busy} onPress={() => perform(() => api.action('pairChrome'))} />}
        <Button label="Revoke" kind="danger" disabled={busy || (!web.chromePaired && !web.chromeCode)}
          onPress={() => confirm('Revoke Chrome access?', 'This unpairs Chrome and cancels any unused code.', 'Revoke', () => perform(() => api.action('revokeChrome')))} />
      </View>}
    </View>
  </Section>;
}

export function Preferences({revision, refresh, back, startImport}: Props) {
  const [settings, setSettings] = useState<Settings>();
  const [error, setError] = useState('');
  const [draft, setDraft] = useState<Draft>({});
  const {busy, run} = useTask();
  useEffect(() => {
    let active = true;
    let cooldown: number | undefined;
    let pending: number | undefined;
    let loading = false;
    let dirty = false;
    function requestRefresh() {
      dirty = true;
      if (!loading && pending === undefined) pending = setTimeout(load, 300);
    }
    function load() {
      clearTimeout(pending);
      pending = undefined;
      if (loading) return requestRefresh();
      loading = true;
      dirty = false;
      api.settings().then(value => {
        if (!active) return;
        setSettings(value);
        setError('');
        clearTimeout(cooldown);
        let delay = value.syncAfter - Date.now();
        const codeDelay = value.web.chromeCodeMs;
        if (codeDelay) delay = delay > 0 ? Math.min(delay, codeDelay) : codeDelay;
        if (delay > 0) cooldown = setTimeout(load, delay);
      }, e => { if (active) setError(message(e)); }).finally(() => {
        loading = false;
        if (active && dirty) requestRefresh();
      });
    }
    const listener = DeviceEventEmitter.addListener('transfersChanged', requestRefresh);
    load();
    return () => { active = false; clearTimeout(cooldown); clearTimeout(pending); listener.remove(); };
  }, [revision]);
  if (!settings) return <><Header title="Settings" back={back} /><Loading retry={refresh} error={error} /></>;
  const edit = settingsEdit(settings, draft);
  const sync = syncButton(settings);
  const {dropboxConnected, xConnected, xAuto, hasModel, hasApiKey, hasGoKey, processing} = settings;
  const {ai, model, endpoint, useGo} = {...settings, ...draft};
  const xClientId = draft.xClientId ?? settings.xClientId;
  const localName = settings.localName;
  function leave() {
    if (busy) return;
    if (!edit.dirty) return back();
    const section = edit.providerChanged ? 'Summaries & tags' : 'X bookmarks';
    Alert.alert('Unsaved changes', edit.issue || `Save your changes to ${section}${edit.providerChanged && edit.patch.xClientId !== undefined ? ' and X bookmarks' : ''}?`, [
      {text: 'Keep editing', style: 'cancel'},
      {text: 'Discard edits', style: 'destructive', onPress: back},
      ...(!edit.issue ? [{text: 'Save', onPress: () => save(true)}] : []),
    ]);
  }
  function perform(task: () => Promise<void>, success = '') {
    void run(async () => {
      try {
        await task();
        if (success) ToastAndroid.show(success, ToastAndroid.SHORT);
      }
      finally { refresh(); }
    });
  }
  function action(name: string, success?: string) { perform(() => api.action(name), success); }
  function captureMissing() {
    perform(async () => {
      const count = await api.captureMissing();
      ToastAndroid.show(count ? `${count} queued` : 'Nothing to queue', ToastAndroid.SHORT);
    });
  }
  function save(close = false) {
    if (edit.issue) return Alert.alert('Summaries & tags', edit.issue);
    const apply = () => perform(async () => {
      await api.configure(edit.patch);
      if (close) return back();
      setSettings(await api.settings());
      setDraft({});
    }, 'Settings saved.');
    if (edit.confirmCloud) {
      confirm('Analyze the library?', 'Selected cloud providers receive eligible titles and text from existing and future bookmarks. Only Go receives matching tag choices. API charges may apply.', 'Enable', apply);
    } else apply();
  }
  function clearKey(go: boolean) {
    confirm('Remove saved key?', `This also turns off ${go ? 'Go classification' : 'remote summaries'}.`, 'Remove', () => {
      perform(async () => {
        await api.configure(go ? {goKey: '', useGo: false} : {apiKey: '', ai: settings?.ai === 'remote' ? 'off' : settings?.ai});
        setDraft(previous => {
          const next = {...previous};
          if (go) { delete next.goKey; delete next.useGo; }
          else { delete next.apiKey; delete next.ai; }
          return next;
        });
      }, 'Key removed.');
    });
  }
  return <>
    <Header title="Settings" back={leave}>
      <Button label="Save" kind="primary" disabled={busy || !edit.dirty} onPress={() => save()} />
    </Header>
    <ScrollView keyboardShouldPersistTaps="handled" contentContainerStyle={[s.page, {gap: 14}]}>
      <Section title="Processing" icon={ListChecks} status={processing.browser
        ? `Browser capture required · ${processing.browser}`
        : processing.total
          ? `${processing.queued} queued · ${processing.active} active · ${processing.failed ? `${processing.failed} failed` : `${processing.retry} delayed`}`
          : 'No bookmarks waiting'}>
        <Text style={[s.small, {color: c.ink}]}>{processing.total} {processing.total === 1 ? 'bookmark' : 'bookmarks'} remaining</Text>
        <Hint>{`Offline copies: ${processing.extract} · Summaries & tags: ${processing.enrich}`}</Hint>
        {!!processing.browser && <>
          <Label>Browser capture required · {processing.browser}</Label>
          <Button label="Capture next" disabled={busy} kind="primary" onPress={() => run(() => api.captureInBrowser())} />
          {processing.browserJobs.map(job => <View key={job.queue} style={{gap: 8}}>
            {!!job.title && job.title !== job.url && <Text numberOfLines={2} style={[s.copy, {color: c.ink}]}>{job.title}</Text>}
            <Text selectable numberOfLines={2} style={[s.small, {color: c.muted}]}>{job.url}</Text>
            <View style={s.wrap}>
              <Button label="Capture" disabled={busy} onPress={() => run(() => api.captureInBrowser(job.id))} />
              <Button label="Skip job" disabled={busy} onPress={() => perform(() => api.resolveJob(job, 'skip'))} />
              <Hint>HTTP 403</Hint>
            </View>
          </View>)}
        </>}
        {processing.failures.map(job => <View key={job.queue} style={{gap: 8, paddingTop: 12, borderTopWidth: 1, borderTopColor: c.line}}>
          <Label>{job.kind === 'extract' ? 'Offline copy' : 'Summary & tags'} · Attempt {job.attempts}</Label>
          {!!job.title && job.title !== job.url && <Text numberOfLines={2} style={[s.copy, {color: c.ink}]}>{job.title}</Text>}
          <Text selectable numberOfLines={2} style={[s.small, {color: c.muted}]}>{job.url}</Text>
          <Text selectable style={[s.small, {color: c.danger}]}>{job.message}</Text>
          <Hint>{`Retry after ${new Date(job.retryAt).toLocaleString()}`}</Hint>
          <View style={s.wrap}>
            <Button label="Retry" disabled={busy} onPress={() => perform(() => api.resolveJob(job, 'retry'))} />
            <Button label="Skip job" disabled={busy} onPress={() => perform(() => api.resolveJob(job, 'skip'))} />
            {job.kind === 'extract' && <Button label="Capture in browser" disabled={busy}
              onPress={() => run(() => api.captureInBrowser(job.id))} />}
            <Button label="Open" disabled={busy} onPress={() => run(() => api.open(job.url))} />
          </View>
        </View>)}
        {processing.failed > processing.failures.length && <Hint>{`${processing.failed - processing.failures.length} more failed jobs`}</Hint>}
        {!!processing.nextRetry && !processing.failed && <Hint>{`Next retry after ${new Date(processing.nextRetry).toLocaleString()}`}</Hint>}
        <Button label="Save missing offline copies" disabled={busy} icon={Download} onPress={captureMissing} />
        <Button label="Retry all failed jobs" disabled={busy || !processing.failed} icon={RefreshCw} onPress={() => action('retry')} />
      </Section>
      {!!error && <Loading error={error} retry={refresh} />}
      {!!settings.error && <Panel>
        <Label>Needs attention</Label>
        <Text selectable style={[s.small, {color: c.danger}]}>{settings.error}</Text>
      </Panel>}
      <Section title="Dropbox" status={syncLabel(settings)} icon={Cloud}>
        <Hint>Dropbox sets the folder under Apps using the registered app name. Bookmarks go in v1/items and images in v1/media. Dropbox can read your notes and media. Sync is not a backup.</Hint>
        {dropboxConnected ? <>
          <Text style={[s.small, {color: settings.syncError ? c.danger : c.muted}]}>
            {settings.syncError || (settings.syncLast
              ? `Last sync: ${settings.syncDownloaded} files down · ${settings.syncUploaded} up`
              : 'No completed sync yet.')}
          </Text>
          <Button label={sync.label} kind="primary" disabled={busy || sync.disabled} icon={RefreshCw} onPress={() => action('sync')} />
          <Button label="Disconnect Dropbox" disabled={busy} kind="danger" onPress={() => confirm('Disconnect Dropbox?', 'Local and remote files will remain in place. Changes will stop syncing.', 'Disconnect', () => action('disconnectDropbox'))} />
        </> : settings.dropboxKey ? <Button label="Connect Dropbox" kind="primary" disabled={busy} onPress={() => action('connectDropbox')} />
          : <Hint>To enable sign-in, build the app with the DROPBOX_APP_KEY Gradle property set to your Dropbox App Folder key.</Hint>}
      </Section>
      <WebAccess web={settings.web} busy={busy} perform={perform} />
      <Button label="Import bookmarks & notes" icon={Download} disabled={busy || edit.dirty} onPress={startImport} />
      <Section title="Backup & restore" status="Portable ZIP files" icon={FileArchive}>
        <Hint>Export bookmarks, notes and available media. The ZIP is not encrypted. Store it privately. It does not contain account tokens or AI keys.</Hint>
        <Button label="Export ZIP" disabled={busy} icon={Upload} onPress={() => action('export', 'Backup exported.')} />
        <Button label="Restore from ZIP" disabled={busy} icon={Download} onPress={() => confirm('Restore a backup?', 'Import a trusted Bookmarks ZIP into this library. Changes may sync to Dropbox. Export the current library first for safekeeping.', 'Choose ZIP', () => action('restore', 'Backup imported.'))} />
      </Section>
      <Section title="X bookmarks" status={xConnected ? xAuto ? 'Daily import on' : 'Connected · Manual import' : 'Not connected'} icon={BookmarkPlus}>
        <Hint>One-way import saves post references, not private copies of posts or images. Sharing from X works without connecting.</Hint>
        <Hint>X may charge per result. At $0.001 per owned bookmark read, 100 reads cost $0.10. Check current rates and set a spending cap in your developer console first.</Hint>
        {xConnected ? <>
          <Button label="Import recent" disabled={busy} icon={Download} kind="primary" onPress={() => confirm('Import up to 100 results?', 'X may bill for returned posts, including ones you’ve already saved. This is not a full history.', 'Import', () => action('importX', 'Import requested.'))} />
          <Toggle title="Daily import" disabled={busy} value={xAuto} change={value => {
            const apply = () => perform(() => api.configure({xAuto: value}));
            if (!value) apply();
            else confirm('Enable daily import?', 'Up to 20 results a day. At the example rate, 600 reads in 30 days cost $0.60, before any other charges.', 'Enable', apply);
          }} />
          <Button label="Disconnect X" disabled={busy} kind="danger" onPress={() => confirm('Disconnect X?', 'Previously imported bookmarks will stay in your library.', 'Disconnect', () => action('disconnectX'))} />
        </> : <>
          <Hint>Use an X Native App with OAuth 2.0. Register this exact callback URL:</Hint>
          <Text selectable style={[s.small, {color: c.accent}]}>dev.hamstah.bookmarks://oauth/x</Text>
          <Field label="Client ID" {...credential} editable={!busy} value={xClientId} onChangeText={value => setDraft({...draft, xClientId: value})} />
          <Button label="Connect X" kind="primary" disabled={busy || !xClientId.trim()} onPress={() => perform(async () => {
            await api.configure({xClientId: xClientId.trim()});
            setSettings(await api.settings());
            setDraft(previous => ({...previous, xClientId: undefined}));
            await api.action('connectX');
          })} />
        </>}
      </Section>
      <Section title="Summaries & tags" icon={Sparkles} status={providerLabel(settings)}>
        <Label>{edit.providerChanged ? 'Unsaved · tap Save to apply' : 'Summary provider'}</Label>
        <View style={s.wrap}>{modes.map(mode => <Button key={mode.id} disabled={busy || (mode.id === 'local' && !hasModel)} label={mode.id === 'local' ? localName : mode.label}
          kind={ai === mode.id ? 'primary' : 'light'}
          onPress={() => setDraft({...draft, ai: mode.id})} />)}</View>
        <Hint>{ai === 'local' && hasModel ? 'Automatically summarize and suggest tags offline when you add a bookmark. Only approved tags are applied.' :
          hasModel ? `To use the installed model, select ${localName} and tap Save.` :
          'Download or import a local model. Installation does not change your provider.'}</Hint>
        <Label>On-device model</Label>
        <Text style={[s.small, {color: settings.modelError ? c.danger : c.sand}]}>
          {settings.modelStatus || settings.modelError || (hasModel ? 'Installed on this device' : 'Not installed · 2.48 GB · unmetered only')}
        </Text>
        <Button icon={Download} disabled={busy} label={settings.modelStatus ? 'Cancel download' : hasModel && localName === 'Gemma' ? 'Download again' : 'Download Gemma'}
          onPress={() => settings.modelStatus ? action('cancelGemma') :
            confirm('Download Gemma 4 E2B?', `2.48 GB from Hugging Face over an unmetered connection.${hasModel ? ' The installed model will be replaced after verification.' : ' To enable it, select Gemma and tap Save after installation.'}`, 'Download', () => action('downloadGemma'))} />
        <Button label={hasModel ? 'Replace from file' : 'Choose .litertlm file'} disabled={busy || !!settings.modelStatus} onPress={() => action('pickModel', 'Model installed.')} />
        {ai === 'remote' && <>
          <Hint>The chosen provider receives eligible page text and titles, not your tags or notes. Only use an endpoint you trust. API charges may apply.</Hint>
          <Field label="HTTPS chat/completions URL" {...credential} keyboardType="url" editable={!busy} value={endpoint} onChangeText={value => setDraft({...draft, endpoint: value, apiKey: undefined})} />
          <Field label="Model" {...credential} editable={!busy} value={model} onChangeText={value => setDraft({...draft, model: value})} />
          <Field label="Text API key" {...credential} editable={!busy} secureTextEntry value={draft.apiKey ?? ''}
            placeholder={hasApiKey && edit.patch.endpoint === undefined ? 'Key saved · type to replace' : 'Enter a key'}
            onChangeText={value => setDraft({...draft, apiKey: value.trim() || undefined})} />
        </>}
        {hasApiKey && <Button label="Remove text API key" kind="danger" disabled={busy} onPress={() => clearKey(false)} />}
        <Label>Existing tags</Label>
        <Toggle title="OpenCode Go · Jev" disabled={busy} value={useGo} change={value => setDraft({...draft, useGo: value})} />
        <Hint>Optional and independent of summaries. Send eligible text and existing tag choices to Go for yes/no decisions.</Hint>
        {useGo && <Field label="Go API key" {...credential} editable={!busy} secureTextEntry value={draft.goKey ?? ''}
          placeholder={hasGoKey ? 'Key saved · type to replace' : 'Enter a key'} onChangeText={value => setDraft({...draft, goKey: value.trim() || undefined})} />}
        {hasGoKey && <Button label="Remove Go key" kind="danger" disabled={busy} onPress={() => clearKey(true)} />}
      </Section>
      <UpdateButton disabled={busy || edit.dirty} />
    </ScrollView>
  </>;
}
