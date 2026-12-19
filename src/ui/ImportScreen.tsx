import React, {memo, useCallback, useEffect, useRef, useState} from 'react';
import {ActivityIndicator, FlatList, Pressable, ScrollView, SectionList, Text, ToastAndroid, View} from 'react-native';
import {ChevronDown, ChevronUp, FileText, Folder, Square, SquareCheck, SquareMinus} from 'lucide-react-native';
import {api, type ImportOutcome, type ImportPreview} from '../api';
import {Button, colors as c, Field, Header, Hint, Label, message, Panel, s, useTask} from './common';
import {folderRows, toggleFolder} from './importFolders';

type Props = {initial: string; back: () => void; refresh: () => void};
type Checked = boolean | 'mixed';

function Details({title, lines}: {title: string; lines: string[]}) {
  if (!lines.length) return null;
  return <View style={s.group}>
    <Label>{title}</Label>
    {lines.map((line, index) => <Text key={index} selectable style={[s.small, {color: c.sand}]}>{line}</Text>)}
  </View>;
}

function Choice({checked, disabled, title, detail, toggle}: {
  checked: Checked; disabled: boolean; title: string; detail?: string; toggle?: () => void;
}) {
  const Icon = checked === 'mixed' ? SquareMinus : checked ? SquareCheck : Square;
  return <Pressable accessibilityRole="checkbox" accessibilityState={{checked, disabled}} disabled={disabled} onPress={toggle}
    style={({pressed}) => [s.row, {minHeight: 52, paddingVertical: 12, borderBottomWidth: 1,
      borderColor: c.line, backgroundColor: pressed ? c.tint : c.paper, opacity: disabled ? 0.72 : 1}]}>
    <Icon size={22} color={checked ? c.accent : c.muted} />
    <View style={[s.fill, {gap: 3}]}>
      <Text style={[s.copy, {color: checked ? c.ink : c.muted}]}>{title}</Text>
      {!!detail && <Text style={[s.small, {color: c.muted}]} numberOfLines={2}>{detail}</Text>}
    </View>
  </Pressable>;
}

const ItemChoice = memo(function ItemChoice({item, checked, busy, toggle}: {
  item: ImportPreview['items'][number]; checked: boolean; busy: boolean; toggle?: (index: number) => void;
}) {
  return <Choice checked={checked} disabled={busy || !toggle} title={item.title || item.url || 'Untitled note'}
    detail={!item.url ? 'Note' : item.title && item.title !== item.url ? item.url : undefined}
    toggle={toggle && (() => toggle(item.index))} />;
});

function SelectAll({all, disabled, onPress}: {all: boolean; disabled: boolean; onPress: () => void}) {
  return <View style={{width: 116}}>
    <Button label={all ? 'Clear all' : 'Select all'} disabled={disabled} onPress={onPress} />
  </View>;
}

function FolderPicker({paths, current, busy, apply, back}: {
  paths: string[]; current: string[]; busy: boolean; apply: (paths: string[]) => void; back: () => void;
}) {
  const [selected, setSelected] = useState(() => new Set(current));
  const all = selected.size === paths.length;
  return <>
    <Header title="Folders" back={back}>
      <SelectAll all={all} disabled={busy} onPress={() => setSelected(new Set(all ? [] : paths))} />
    </Header>
    <FlatList contentContainerStyle={{paddingHorizontal: 20}} data={folderRows(paths, selected)} keyExtractor={row => row.path}
      renderItem={({item}) => <Choice checked={item.checked} disabled={busy} title={item.path || 'Outside folders'}
        toggle={() => setSelected(toggleFolder(paths, selected, item.path, item.checked !== true))} />} />
    <View style={{padding: 16}}>
      <Button label="Apply folders" kind="primary" disabled={busy || !selected.size} onPress={() => apply([...selected])} />
    </View>
  </>;
}

export function ImportScreen({initial, back, refresh}: Props) {
  return <ImportSession key={initial} initial={initial} back={back} refresh={refresh} />;
}

function ImportSession({initial, back, refresh}: Props) {
  const [text, setText] = useState(initial);
  const [opening, setOpening] = useState(!!initial);
  const [preview, setPreview] = useState<ImportPreview>();
  const [folders, setFolders] = useState<string[]>([]);
  const [choosing, setChoosing] = useState(false);
  const [showDuplicates, setShowDuplicates] = useState(false);
  const [tags, setTags] = useState('');
  const [outcome, setOutcome] = useState<ImportOutcome>();
  const [excluded, setExcluded] = useState(new Set<number>());
  const {busy, run} = useTask();
  const mounted = useRef(false);
  const token = useRef<string | null>(null);

  const read = useCallback((load: () => Promise<ImportPreview>) => {
    void run(async () => {
      try {
        const next = await load();
        if (!mounted.current) {
          await api.cancelImport(next.token);
          return;
        }
        token.current = next.token;
        setFolders(next.folders);
        setShowDuplicates(false);
        setExcluded(new Set());
        setPreview(next);
      } finally {
        if (mounted.current) setOpening(false);
      }
    });
  }, [run]);

  useEffect(() => {
    mounted.current = true;
    if (initial) read(() => api.previewImport(initial));
    return () => {
      mounted.current = false;
      if (token.current) void api.cancelImport(token.current).catch(error => ToastAndroid.show(message(error), ToastAndroid.LONG));
    };
  }, [initial, read]);

  const toggle = useCallback((index: number) => {
    setExcluded(previous => {
      const next = new Set(previous);
      if (!next.delete(index)) next.add(index);
      return next;
    });
  }, []);
  function leave() {
    if (busy) return;
    if (choosing) setChoosing(false);
    else back();
  }
  function changeSource(current: ImportPreview) {
    void run(async () => {
      await api.cancelImport(current.token);
      token.current = null;
      setPreview(undefined);
      setTags('');
    });
  }
  function applyFolders(current: ImportPreview, paths: string[]) {
    void run(async () => {
      const next = await api.importFolders(current.token, paths);
      setPreview(next);
      setFolders(paths);
      setShowDuplicates(false);
      setChoosing(false);
    });
  }
  function save(current: ImportPreview) {
    void run(async () => {
      if (!mounted.current || token.current !== current.token) return;
      const selection: number[] = [];
      for (const {index} of current.items) if (!excluded.has(index)) selection.push(index);
      const common = tags.split(',').map(tag => tag.trim()).filter(Boolean);
      const result = await api.commitImport(current.token, folders, selection, common);
      token.current = null;
      setPreview(undefined);
      setOutcome(result);
      refresh();
    });
  }

  const progress = (busy || opening) && <ActivityIndicator color={c.accent} accessibilityLabel="Working" />;
  if (opening) return <Header title="Preparing preview" back={leave}>{progress}</Header>;
  if (preview && choosing) return <FolderPicker paths={preview.folders} current={folders} busy={busy} back={leave}
    apply={paths => applyFolders(preview, paths)} />;
  if (preview) {
    const {items, duplicates, conflicts, failed} = preview;
    const count = excluded.size ? items.reduce((n, item) => n + Number(!excluded.has(item.index)), 0) : items.length;
    const all = items.length > 0 && count === items.length;
    const Chevron = showDuplicates ? ChevronUp : ChevronDown;
    const sections = [{key: 'new', data: items}];
    if (duplicates.length) sections.push({key: 'duplicates', data: showDuplicates ? duplicates : []});
    function toggleAll() {
      const next = new Set(excluded);
      for (const {index} of items) {
        if (all) next.add(index); else next.delete(index);
      }
      setExcluded(next);
    }
    return <>
      <Header title="Import" back={leave}>
        {progress}
        {preview.folders.some(Boolean) && <Button label="Folders" icon={Folder} disabled={busy} onPress={() => setChoosing(true)} />}
      </Header>
      <View style={[s.row, {paddingHorizontal: 20, paddingVertical: 10}]}>
        <Text numberOfLines={1} adjustsFontSizeToFit accessibilityLabel={`${count} of ${items.length} selected`}
          style={[s.fill, s.caps, {color: c.accent}]}>{count} / {items.length}</Text>
        <Button label="Edit" disabled={busy} onPress={() => changeSource(preview)} />
        <SelectAll all={all} disabled={busy || !items.length} onPress={toggleAll} />
      </View>
      <SectionList sections={sections} keyExtractor={item => String(item.index)} contentContainerStyle={{paddingHorizontal: 20}}
        keyboardShouldPersistTaps="handled" keyboardDismissMode="on-drag" stickySectionHeadersEnabled={false}
        ListHeaderComponent={items.length > 0
          ? <Field label="Common tags" placeholder="work, reading" value={tags}
              onChangeText={setTags} autoCorrect={false} autoCapitalize="none" editable={!busy} />
          : <Hint>No new items</Hint>}
        renderSectionHeader={({section}) => section.key !== 'duplicates' ? null :
          <Pressable accessibilityRole="button" accessibilityState={{expanded: showDuplicates}}
            onPress={() => setShowDuplicates(open => !open)}
            style={({pressed}) => [s.row, {minHeight: 52, backgroundColor: pressed ? c.tint : c.paper}]}>
            <Text style={[s.fill, s.caps, {color: c.muted}]}>{duplicates.length} {duplicates.length === 1 ? 'duplicate' : 'duplicates'}</Text>
            <Chevron color={c.muted} size={20} />
          </Pressable>}
        renderItem={({item, section}) => section.key === 'duplicates'
          ? <ItemChoice item={item} checked={false} busy={busy} />
          : <ItemChoice item={item} checked={!excluded.has(item.index)} busy={busy} toggle={toggle} />}
        ListFooterComponent={<View style={[s.group, {paddingVertical: 18}]}>
          {conflicts + failed > 0 && <Hint>{conflicts} {conflicts === 1 ? 'conflict' : 'conflicts'} · {failed} failed</Hint>}
          {preview.notes + preview.unread > 0 && <Hint>{preview.notes} {preview.notes === 1 ? 'note' : 'notes'} · {preview.unread} read later</Hint>}
          <Details title="Warnings" lines={preview.warnings} />
          <Details title="Failures" lines={preview.failures} />
        </View>} />
      <View style={{padding: 16}}>
        <Button label={`Import ${count}`} kind="primary" disabled={busy || !count} onPress={() => save(preview)} />
      </View>
    </>;
  }
  return <>
    <Header title="Import" back={leave}>{progress}</Header>
    <ScrollView key={outcome ? 'result' : 'source'} keyboardShouldPersistTaps="handled" contentContainerStyle={s.page}>
      {outcome ? <>
        <Panel>
          <Text style={[s.sub, {color: c.ink}]}>{outcome.saved} saved</Text>
          <Hint>{outcome.skipped} skipped · {outcome.failed} failed</Hint>
          <Details title="Failures" lines={outcome.failures} />
        </Panel>
        <Button label="Done" kind="primary" onPress={back} />
      </> : <>
        <Panel>
          <Label>File</Label>
          <Hint>Brave HTML or Pinboard JSON/XML · 16 MiB max</Hint>
          <Button label="Choose file" icon={FileText} disabled={busy} onPress={() => read(() => api.pickImport())} />
        </Panel>
        <Panel>
          <Field label="Paste links" placeholder="https://…" multiline numberOfLines={5} value={text} onChangeText={setText}
            autoCorrect={false} autoCapitalize="none" editable={!busy} importantForAutofill="no" />
          <Button label="Preview links" kind="primary" disabled={busy || !text.trim()} onPress={() => read(() => api.previewImport(text))} />
        </Panel>
      </>}
    </ScrollView>
  </>;
}
