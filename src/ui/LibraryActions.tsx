import React, {useEffect, useMemo, useRef, useState} from 'react';
import {Alert, FlatList, Modal, Pressable, ScrollView, StyleSheet, Text, TextInput, ToastAndroid, View} from 'react-native';
import {Check, Plus, Trash2, X} from 'lucide-react-native';
import {api, type Item, type MergeTarget} from '../api';
import {Button, colors as c, Field, Header, Hint, Label, Loading, message, Panel, s, useTask} from './common';
import {addTags, searchTags} from './tagReview';

type Actions = {back: () => void; done: () => void};
export type Tag = {label: string; count: number};

let lastTags: Tag[] | undefined;

export function useTags(revision: number, query: string) {
  const [tags, setTags] = useState(lastTags);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  useEffect(() => {
    let current = true;
    setLoading(true);
    setError('');
    api.tagList().then(result => {
      if (current) {
        lastTags = result;
        setTags(result);
      }
    }, e => { if (current) setError(message(e)); })
      .finally(() => { if (current) setLoading(false); });
    return () => { current = false; };
  }, [revision]);
  const result = useMemo(() => searchTags(tags ?? [], query), [tags, query]);
  return {...result, loading: loading && !tags, error, empty: !tags?.length};
}

export function QuickTags({item, back, done}: Actions & {item: Item}) {
  const [query, setQuery] = useState('');
  const [retry, setRetry] = useState(0);
  const input = useRef<React.ComponentRef<typeof TextInput>>(null);
  const {busy, run} = useTask();
  const {matches, name, exact, loading, error} = useTags(retry, query);
  const assigned = useMemo(() => new Set(item.tags.map(api.tagKey)), [item.tags]);
  const canAdd = !!name && !loading && !error && !assigned.has(api.tagKey(name));
  function close() { if (!busy) back(); }
  function add(label: string) {
    void run(async () => {
      // Cards omit dismissed tags and may predate background edits.
      const current = await api.get(item.id);
      if (!current) throw new Error('This bookmark is no longer available.');
      const updated = addTags(current, [label], api.tagKey);
      if (updated !== current) await api.edit(updated);
      done();
    });
  }
  return <Modal transparent onShow={() => input.current?.focus()} onRequestClose={close}>
    <View style={[s.fill, {justifyContent: 'center', padding: 20, backgroundColor: '#000000CA'}]}>
      <Pressable accessible={false} style={StyleSheet.absoluteFill} onPress={close} />
      <View style={[s.panel, {height: '85%', maxHeight: 520, backgroundColor: c.card, borderColor: c.line}]}>
        <View style={s.row}>
          <Text style={[s.sub, s.fill, {color: c.ink}]}>Add tag</Text>
          <Button label="Close" icon={X} kind="icon" onPress={close} />
        </View>
        <TextInput ref={input} accessibilityLabel="Search or create tag" value={query} onChangeText={setQuery}
          placeholder="Search or create tag" placeholderTextColor={c.muted} maxLength={255}
          autoCorrect={false} autoCapitalize="none" editable={!busy} returnKeyType="done" submitBehavior="submit"
          onSubmitEditing={() => { if (canAdd) add(exact?.label ?? name); }}
          style={[s.input, {color: c.ink, borderColor: c.accent, backgroundColor: c.paper}]} />
        {loading || error ? <Loading error={error} retry={() => setRetry(n => n + 1)} /> :
          <FlatList data={matches} keyboardShouldPersistTaps="handled" keyExtractor={tag => tag.label}
            ListHeaderComponent={canAdd && !exact ? <Pressable accessibilityRole="button" disabled={busy}
              onPress={() => add(name)} style={[s.row, {minHeight: 48}]}>
              <Plus color={c.accent} size={19} />
              <Text numberOfLines={2} style={[s.copy, s.fill, {color: c.accent}]}>Create “{name}”</Text>
            </Pressable> : undefined}
            renderItem={({item: tag}) => {
              const added = assigned.has(api.tagKey(tag.label));
              return <Pressable accessibilityRole="button" disabled={busy || added} accessibilityState={{disabled: busy || added, selected: added}}
                onPress={() => add(tag.label)} style={({pressed}) => [s.row, {minHeight: 48, borderBottomWidth: 1,
                  borderColor: c.line, backgroundColor: pressed ? c.tint : c.card}]}>
                <Text style={[s.copy, s.fill, {color: added ? c.muted : c.ink}]}>{tag.label}</Text>
                {added ? <Check size={19} color={c.accent} /> : <Text style={[s.caps, {color: c.muted}]}>{tag.count}</Text>}
              </Pressable>;
            }} />}
      </View>
    </View>
  </Modal>;
}

function useBulk(done: () => void) {
  const {busy, run} = useTask();
  function apply(...args: Parameters<typeof api.bulk>) {
    void run(async () => {
      const count = await api.bulk(...args);
      ToastAndroid.show(count === 1 ? '1 item updated' : `${count} items updated`, ToastAndroid.SHORT);
      done();
    });
  }
  return {busy, apply};
}

export function TagEditor({tag: {label, count}, back, done}: Actions & {tag: Tag}) {
  const [name, setName] = useState(label);
  const [query, setQuery] = useState('');
  const [targets, setTargets] = useState<MergeTarget[]>();
  const [error, setError] = useState('');
  const [retry, setRetry] = useState(0);
  const next = name.trim();
  const {busy, apply} = useBulk(done);
  useEffect(() => {
    let current = true;
    setError('');
    api.mergeTargets(label).then(value => { if (current) setTargets(value); },
      e => { if (current) setError(message(e)); });
    return () => { current = false; };
  }, [label, retry]);
  const {matches} = useMemo(() => searchTags(targets ?? [], query), [targets, query]);
  function merge(target: string) {
    Alert.alert('Merge tags?', `Replace “${label}” with “${target}” across your library?`, [
      {text: 'Cancel', style: 'cancel'}, {text: 'Merge', onPress: () => apply('mergeTag', [], label, target)},
    ]);
  }
  function rename() {
    Alert.alert('Rename or merge tag?', `Replace “${label}” with “${next}” throughout your library. If the tag exists, they’ll be merged.`, [
      {text: 'Cancel', style: 'cancel'}, {text: 'Replace', onPress: () => apply('renameTag', [], label, next)},
    ]);
  }
  function remove() {
    Alert.alert('Delete tag?', `Remove “${label}” from your entire library? The items themselves won’t be deleted.`, [
      {text: 'Cancel', style: 'cancel'}, {text: 'Delete tag', style: 'destructive', onPress: () => apply('deleteTag', [], label)},
    ]);
  }
  return <>
    <Header title="Manage tag" back={() => { if (!busy) back(); }} />
    <FlatList keyboardShouldPersistTaps="handled" keyboardDismissMode="on-drag" data={matches}
      keyExtractor={target => target.label} contentContainerStyle={{paddingHorizontal: 20, paddingBottom: 44}}
      ListHeaderComponent={<View style={[s.group, {paddingVertical: 16}]}>
      <View style={s.group}>
        <Label>Confirmed on {count} {count === 1 ? 'item' : 'items'}</Label>
        <Text selectable style={[s.sub, {color: c.ink}]}>{label}</Text>
      </View>
      <Field label="New tag name" value={name} onChangeText={setName} maxLength={255} editable={!busy}
        autoCapitalize="none" autoCorrect={false} multiline />
      <View style={s.wrap}>
        <Button label="Rename" kind="primary" disabled={busy || !next || next === label} onPress={rename} />
        <Button label="Delete tag" kind="danger" icon={Trash2} disabled={busy} onPress={remove} />
      </View>
      <Field label="Merge into" placeholder="Search existing tags" value={query} onChangeText={setQuery}
        autoCapitalize="none" autoCorrect={false} editable={!busy} />
      </View>}
      ListEmptyComponent={targets ? <Hint>No matching tags.</Hint> : <Loading error={error} retry={() => setRetry(n => n + 1)} />}
      renderItem={({item}) => <Pressable accessibilityRole="button" accessibilityLabel={`Merge into ${item.label}`}
        disabled={busy} onPress={() => merge(item.label)} style={[s.row, {minHeight: 52, borderBottomWidth: 1, borderColor: c.line}]}>
        <Text style={[s.copy, s.fill, {color: c.ink}]}>{item.label}</Text>
        {item.reason && <Text style={[s.caps, {color: c.accent}]}>{item.reason}</Text>}
        <Text style={[s.caps, {color: c.sand}]}>{item.count}</Text>
      </Pressable>} />
  </>;
}

export function BulkActions({items, back, done}: Actions & {items: Item[]}) {
  const [tag, setTag] = useState('');
  const [review, setReview] = useState(false);
  const {busy, apply} = useBulk(done);
  const pending = useMemo(() => items.filter(item => item.suggestions.length), [items]);
  const name = tag.trim();
  const count = items.length;
  function remove() {
    Alert.alert(`Delete ${count} ${count === 1 ? 'item' : 'items'}?`, 'This removes the selection, including notes, from your library and synced devices.', [
      {text: 'Cancel', style: 'cancel'}, {text: 'Delete', style: 'destructive', onPress: () => apply('delete', items)},
    ]);
  }
  if (review) return <>
    <Header title="Suggested tags" back={() => { if (!busy) setReview(false); }} />
    <FlatList data={pending} keyExtractor={item => item.id} contentContainerStyle={s.page}
      ListHeaderComponent={<Hint>Review the proposed tags for {pending.length} selected {pending.length === 1 ? 'item' : 'items'}. Your confirmed tags won’t be removed.</Hint>}
      renderItem={({item}) => <Panel>
        <Text numberOfLines={3} style={[s.copy, {color: c.ink}]}>{item.title || (item.note ? 'Untitled note' : item.url)}</Text>
        {!!item.title && !item.note && <Text numberOfLines={2} style={[s.small, {color: c.muted}]}>{item.url}</Text>}
        <Label>Suggested</Label>
        {item.suggestions.map(label => <Text key={label} style={[s.copy, {color: c.sand}]}>{label}</Text>)}
      </Panel>}
      ListFooterComponent={<View style={s.row}>
        <View style={s.fill}><Label>All suggestions</Label></View>
        <Button label="Approve all suggestions" icon={Check} kind="icon" disabled={busy} onPress={() => apply('approve', pending)} />
        <Button label="Dismiss all suggestions" icon={X} kind="icon" disabled={busy} onPress={() => apply('dismiss', pending)} />
      </View>} />
  </>;
  return <>
    <Header title={`${count} selected`} back={() => { if (!busy) back(); }} />
    <ScrollView keyboardShouldPersistTaps="handled" contentContainerStyle={s.page}>
      {!!pending.length && <Button label={`Review suggestions · ${pending.length}`} kind="primary" disabled={busy} onPress={() => setReview(true)} />}
      <View style={s.group}>
        <Label>Reading list</Label>
        <View style={s.wrap}>
          <Button label="Mark unread" disabled={busy} onPress={() => apply('unread', items)} />
          <Button label="Mark read" disabled={busy} onPress={() => apply('read', items)} />
        </View>
      </View>
      <View style={s.group}>
        <Field label="Tag name" value={tag} editable={!busy} maxLength={255} autoCapitalize="none" autoCorrect={false} onChangeText={setTag} />
        <View style={s.wrap}>
          <Button label="Add tag" disabled={busy || !name} onPress={() => apply('addTag', items, name)} />
          <Button label="Remove tag" disabled={busy || !name} onPress={() => apply('removeTag', items, name)} />
        </View>
      </View>
      <Button label="Delete selected" kind="danger" icon={Trash2} disabled={busy} onPress={remove} />
    </ScrollView>
  </>;
}
