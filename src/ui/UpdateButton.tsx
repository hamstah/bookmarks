import React, {useRef, useState} from 'react';
import {ActivityIndicator, Image, Modal, PermissionsAndroid, Platform, Pressable, Text, View} from 'react-native';
import * as Updates from 'expo-updates';
import Native from '../specs/NativeBookmarks';
import {Button, colors as c, s} from './common';
import {checkUpdates, type Release} from './updateCheck';

const messages = {
  checking: 'Checking your computer for updates…',
  downloading: 'Downloading and verifying the update…',
  applying: 'Restarting Bookmarks…',
  current: 'No newer compatible update is available.',
  ready: 'Code and assets verified. Restart Bookmarks to apply the update.',
  apkReady: 'The APK matches this app’s signing certificate. Android will ask you to confirm installation. Play Protect may also ask to scan it.',
  permission: 'Allow local network access in Android Settings to check for updates.',
  installPermission: 'Allow installs from Bookmarks, then return here and tap Install again.',
  unavailable: 'Could not verify an update. Check that the update server is running on the same Wi-Fi network.',
  reloadFailed: 'Close and reopen Bookmarks to apply the downloaded update.',
  disabled: 'Wi-Fi updates require a signed release with an update certificate.',
};
type Phase = keyof typeof messages | 'apk';

export function UpdateButton({disabled}: {disabled: boolean}) {
  const {isUpdatePending} = Updates.useUpdates();
  const [visible, show] = useState(false);
  const [phase, setPhase] = useState<Phase>('checking');
  const [release, setRelease] = useState<Release>();
  const running = useRef(false);
  const busy = phase === 'checking' || phase === 'downloading' || phase === 'applying';
  const install = phase === 'apkReady' || phase === 'installPermission';
  const reload = phase === 'ready' || phase === 'reloadFailed';
  const label = install ? 'Install' : reload ? 'Restart' : phase === 'apk' ? 'Download' : 'Check again';

  async function run(check = false) {
    if (running.current) return;
    running.current = true;
    try {
      if (!Updates.isEnabled) return setPhase('disabled');
      if (!check && reload) {
        setPhase('applying');
        await Updates.reloadAsync();
      } else if (!check && install) {
        if (await Native.installApk()) show(false);
        else setPhase('installPermission');
      } else if (!check && phase === 'apk' && release) {
        setPhase('downloading');
        await Native.downloadApk(JSON.stringify(release));
        setPhase('apkReady');
      } else {
        setPhase('checking');
        if (Number(Platform.Version) >= 37 &&
            await PermissionsAndroid.request(PermissionsAndroid.PERMISSIONS.ACCESS_LOCAL_NETWORK) !== PermissionsAndroid.RESULTS.GRANTED) {
          return setPhase('permission');
        }
        const apk = await checkUpdates(Updates, async () => JSON.parse(await Native.checkApk()),
          () => setPhase('downloading'));
        if (apk === 'ready') return setPhase('ready');
        if (!apk) return setPhase('current');
        setRelease(apk);
        setPhase('apk');
      }
    } catch {
      setPhase(reload ? 'reloadFailed' : 'unavailable');
    } finally { running.current = false; }
  }

  return <>
    <Pressable accessibilityRole="button" accessibilityLabel="Check for updates" disabled={disabled}
      accessibilityState={{disabled}} onPress={() => {
        show(true);
        if (isUpdatePending) setPhase('ready');
        else if (!reload && !install) void run(true);
      }} style={({pressed}) => [s.row, {minHeight: 48, borderWidth: 1, borderColor: c.accent,
        justifyContent: 'center', opacity: disabled ? 0.45 : pressed ? 0.7 : 1}]}>
      <Image source={require('../../assets/update.png')} style={{height: 22, width: 22, tintColor: c.accent}} />
      <Text style={[s.caps, {fontSize: 13, color: c.accent}]}>Check for updates</Text>
    </Pressable>
    <Modal visible={visible} transparent onRequestClose={() => show(false)}>
      <View style={[s.fill, {justifyContent: 'center', padding: 20, backgroundColor: '#000000CA'}]}>
        <View style={[s.panel, {backgroundColor: c.card, borderColor: c.line}]}>
          <View style={s.row}>
            <Text style={[s.sub, s.fill, {color: c.ink}]}>Wi-Fi updates</Text>
            <ActivityIndicator animating={busy} color={c.accent} />
          </View>
          <Text style={[s.caps, {color: c.sand}]}>{Native.installedVersion()} · {Updates.runtimeVersion} · {Updates.isEmbeddedLaunch ? 'Built in' : Updates.updateId?.slice(0, 8)}</Text>
          <Text accessibilityLiveRegion="polite" style={[s.copy, {minHeight: 96, color: c.ink}]}>
            {phase === 'apk' ? `Full app update ${release?.versionName} (${release?.versionCode}) · ${((release?.size ?? 0) / 1048576).toFixed(1)} MiB. Download and verify before installing.` : messages[phase]}
          </Text>
          <View style={s.row}>
            <View style={s.fill}><Button label="Done" onPress={() => show(false)} disabled={phase === 'applying'} /></View>
            <View style={s.fill}><Button label={label} kind="primary" disabled={busy || phase === 'disabled'} onPress={() => void run()} /></View>
          </View>
        </View>
      </View>
    </Modal>
  </>;
}
