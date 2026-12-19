import React, {useCallback, useEffect, useRef, useState} from 'react';
import {
  ActivityIndicator, Alert, BackHandler, Pressable, StyleSheet, Switch, Text, TextInput,
  View, type TextInputProps,
} from 'react-native';
import {ArrowLeft, type LucideIcon} from 'lucide-react-native';

export const colors = {
  paper: '#0A0A0A', card: '#131311', ink: '#FFF4D4', sand: '#EDDCB5', muted: '#B7AF98',
  line: '#494638', accent: '#FF5000', tint: '#281A11', onAccent: '#0A0A0A', danger: '#FF9770',
};
const c = colors;
export const s = StyleSheet.create({
  fill: {flex: 1}, row: {flexDirection: 'row', alignItems: 'center', gap: 10},
  wrap: {flexDirection: 'row', flexWrap: 'wrap', alignItems: 'center', gap: 8},
  page: {padding: 20, paddingBottom: 44, gap: 22},
  group: {gap: 12}, panel: {borderWidth: 1, padding: 16, gap: 14},
  title: {fontFamily: 'GroteskBold', fontSize: 33, lineHeight: 38, letterSpacing: -1.35},
  sub: {fontFamily: 'GroteskBold', fontSize: 22, lineHeight: 27, letterSpacing: -0.65},
  caps: {fontFamily: 'Mono', fontSize: 12, letterSpacing: 0.8, textTransform: 'uppercase'},
  copy: {fontFamily: 'Grotesk', fontSize: 17, lineHeight: 25},
  small: {fontFamily: 'Grotesk', fontSize: 15, lineHeight: 21},
  input: {fontFamily: 'Grotesk', borderWidth: 1, paddingHorizontal: 14, paddingVertical: 11, fontSize: 17, minHeight: 50},
});

export function Label({children}: React.PropsWithChildren) {
  return <Text style={[s.caps, {color: c.accent}]}>{children}</Text>;
}
export function Hint({children}: React.PropsWithChildren) {
  return <Text selectable style={[s.small, {color: c.muted}]}>{children}</Text>;
}
export function Panel({children}: React.PropsWithChildren) {
  return <View style={[s.panel, {borderColor: c.line, backgroundColor: c.card}]}>{children}</View>;
}

type ButtonProps = {
  label: string; icon?: LucideIcon; onPress: () => void; disabled?: boolean; accessibilityLabel?: string;
  kind?: 'primary' | 'light' | 'danger' | 'icon';
};
export function Button({label, icon: Icon, onPress, kind = 'light', disabled, accessibilityLabel}: ButtonProps) {
  const color = kind === 'primary' ? c.onAccent : kind === 'danger' ? c.danger : c.accent;
  return <Pressable accessibilityRole="button" accessibilityLabel={accessibilityLabel ?? label} disabled={disabled}
    accessibilityState={{disabled: !!disabled}} onPress={onPress}
    style={({pressed}) => [s.row, {
      minHeight: 48, minWidth: 48, justifyContent: 'center',
      borderWidth: kind === 'icon' ? 0 : 1, borderColor: kind === 'danger' ? c.danger : c.accent,
      paddingHorizontal: kind === 'icon' ? 0 : 12, gap: 8, maxWidth: '100%',
      backgroundColor: kind === 'primary' ? c.accent : pressed ? c.tint : 'transparent',
      opacity: disabled ? 0.45 : pressed ? 0.7 : 1,
    }]}>
    {Icon && <Icon size={kind === 'icon' ? 23 : 19} color={color} />}
    {kind !== 'icon' && <Text style={[s.caps, {fontSize: 13, letterSpacing: 0.3, color, flexShrink: 1}]}>{label}</Text>}
  </Pressable>;
}

export function Toggle({title, value, disabled, change}: {title: string; value: boolean; disabled: boolean; change: (v: boolean) => void}) {
  return <View style={s.row}>
    <Text style={[s.copy, s.fill, {color: c.ink}]}>{title}</Text>
    <Switch accessibilityLabel={title} value={value} onValueChange={change} disabled={disabled}
      trackColor={{false: c.line, true: c.accent}} thumbColor={value ? c.onAccent : c.muted} />
  </View>;
}

export function Field({label, actions, ...props}: TextInputProps & {label: string; actions?: React.ReactNode}) {
  const [focused, focus] = useState(false);
  const caption = <Text style={[s.caps, {color: c.sand}]}>{label}</Text>;
  return <View style={{gap: 7}}>
    {actions ? <View style={[s.wrap, {justifyContent: 'space-between'}]}>{caption}{actions}</View> : caption}
    <TextInput accessibilityLabel={label} selectionColor={c.accent} placeholderTextColor={c.muted}
      onFocus={() => focus(true)} onBlur={() => focus(false)}
      style={[s.input, {color: c.ink, backgroundColor: c.paper, borderColor: focused ? c.accent : c.line},
        props.multiline && {textAlignVertical: 'top', minHeight: 84}]}
      {...props} />
  </View>;
}

export function Header({title, back, children}: React.PropsWithChildren<{title: string; back: () => void}>) {
  useEffect(() => {
    const sub = BackHandler.addEventListener('hardwareBackPress', () => { back(); return true; });
    return () => sub.remove();
  }, [back]);
  return <View style={[s.row, {paddingHorizontal: 12, paddingVertical: 8, gap: 6, borderBottomWidth: 1, borderColor: c.line}]}>
    <Button label="Back" icon={ArrowLeft} kind="icon" onPress={back} />
    <Text accessibilityRole="header" style={[s.fill, s.caps, {fontFamily: 'Display', fontSize: 17, color: c.sand}]}>{title}</Text>
    {children}
  </View>;
}

export function useTask() {
  const running = useRef(false);
  const [busy, setBusy] = useState(false);
  const run = useCallback(async (task: () => Promise<void>) => {
    if (running.current) return;
    running.current = true;
    setBusy(true);
    try { await task(); }
    catch (error) {
      if (!(error && typeof error === 'object' && 'code' in error && error.code === 'CANCELLED')) {
        Alert.alert('Couldn’t finish', message(error));
      }
    }
    finally { running.current = false; setBusy(false); }
  }, []);
  return {busy, run};
}
export function message(error: unknown) {
  return error instanceof Error ? error.message : String(error);
}

export function Loading({error, retry}: {error?: string; retry: () => void}) {
  return <View style={[s.page, {alignItems: 'center'}]}>
    {error ? <><Hint>{error}</Hint><Button label="Try again" onPress={retry} /></>
      : <ActivityIndicator color={c.accent} accessibilityLabel="Loading" />}
  </View>;
}

export const domain = (url: string) => url.replace(/^https?:\/\//i, '').split(/[/?#]/)[0] || url;
const dateFormatter = new Intl.DateTimeFormat(undefined, {day: 'numeric', month: 'short', year: 'numeric'});
export const savedDate = (time: number) => dateFormatter.format(time);
