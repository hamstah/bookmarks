import React, {memo, useCallback, useEffect, useMemo, useReducer, useRef, useState} from 'react';
import {
  ActivityIndicator, BackHandler, DeviceEventEmitter, FlatList, Keyboard, Pressable, RefreshControl,
  ScrollView, StyleSheet, Text, TextInput, View,
} from 'react-native';
import {BookmarkPlus, CloudCheck, CloudUpload, ListFilter, Pencil, Plus, Search, Settings2, Square, SquareCheck, X} from 'lucide-react-native';
import {BookmarkDiagram} from './Identity';
import BookmarkPicture from '../specs/BookmarkPictureNativeComponent';
import {BulkActions, QuickTags, TagEditor, useTags, type Tag} from './LibraryActions';
import {initialPage, pageState, readWindow, searchText} from './libraryState';
import {api, type Item, type SyncSnapshot} from '../api';
import {Button, colors as c, domain, Hint, Label, Loading, message, s, savedDate} from './common';

const styles = StyleSheet.create({
  masthead: {paddingHorizontal: 20, paddingTop: 12, gap: 10},
  tab: {flex: 1, minHeight: 46, justifyContent: 'center', alignItems: 'center', borderBottomWidth: 2},
  filters: {paddingVertical: 8, paddingRight: 20, gap: 8},
  filter: {minHeight: 44, paddingHorizontal: 12, borderWidth: 1, gap: 6},
  card: {borderBottomWidth: 1, paddingVertical: 18, gap: 10, borderColor: c.line},
  thumb: {height: 76, width: 76, backgroundColor: c.tint},
  tag: {maxWidth: '100%', paddingVertical: 3, paddingHorizontal: 7, borderWidth: 1, borderColor: c.line, fontFamily: 'Mono', fontSize: 12, color: c.sand},
  directory: {borderBottomWidth: 1, borderColor: c.line, paddingVertical: 6},
  content: {paddingHorizontal: 20, paddingBottom: 36},
  hidden: {display: 'none'},
});

const filters = {
  pending: 'Pending tags', unread: 'Unread',
  untagged: 'Untagged', note: 'Notes', offline: 'Offline',
};
type Filter = keyof typeof filters;
const choices = Object.keys(filters) as Filter[];

function FilterBar({value, change}: {value: Filter[]; change: (filters: Filter[]) => void}) {
  function toggle(key: Filter) {
    change(value.includes(key) ? value.filter(v => v !== key) : [...value, key]);
  }
  return <View style={[s.row, {paddingLeft: 3, gap: 0}]}>
    <Pressable accessibilityRole="button" accessibilityLabel={value.length ? 'Clear filters' : 'Filters'}
      disabled={!value.length} onPress={() => change([])}
      style={{height: 48, width: 48, alignItems: 'center', justifyContent: 'center'}}>
      {value.length ? <X size={20} color={c.accent} /> : <ListFilter color={c.muted} size={19} />}
    </Pressable>
    <ScrollView horizontal keyboardShouldPersistTaps="handled" contentContainerStyle={styles.filters}>
      {choices.map(key => {
        const checked = value.includes(key);
        return <Pressable key={key} accessibilityRole="checkbox" accessibilityState={{checked}} onPress={() => toggle(key)}
          style={[s.row, styles.filter, {backgroundColor: checked ? c.tint : c.card, borderColor: checked ? c.accent : c.line}]}>
          <Text style={[s.small, {color: checked ? c.accent : c.sand}]}>{filters[key]}</Text>
        </Pressable>;
      })}
    </ScrollView>
  </View>;
}

type CardProps = {item: Item; synced?: boolean; selected?: boolean; open: (id: string) => void; toggle: (id: string) => void; tag: (item: Item) => void};
const Card = memo(function Card({item, synced, selected, open, toggle, tag}: CardProps) {
  const SyncIcon = synced ? CloudCheck : CloudUpload;
  const host = item.note ? 'Note' : domain(item.url);
  const title = item.note ? item.title || 'Untitled note' : item.title && item.title !== host ? item.title : item.url;
  const snippet = item.snippet;
  const excerpt = snippet && snippet !== title && snippet !== item.author &&
    snippet.trim() !== host && snippet !== item.tags.join(' ') ? snippet : item.summary;
  const selecting = selected !== undefined;
  return <Pressable accessibilityRole={selecting ? 'checkbox' : 'button'} accessibilityState={selecting ? {checked: selected} : undefined}
    onPress={() => selecting ? toggle(item.id) : open(item.id)} onLongPress={() => toggle(item.id)}
    style={({pressed}) => [styles.card, {backgroundColor: pressed || selected ? c.tint : c.paper}]}>
    <View style={s.row}>
      {selecting ? selected ? <SquareCheck size={19} color={c.accent} /> : <Square size={19} color={c.muted} />
        : <View style={{width: 7, height: 7, backgroundColor: c.accent}} />}
      <Text numberOfLines={1} style={[s.fill, s.caps, {color: c.accent}]}>{host}</Text>
      <View style={{width: 18, height: 12, justifyContent: 'center'}}>
        {synced !== undefined && <SyncIcon size={18} color={synced ? c.muted : c.accent}
          accessible accessibilityLabel={synced ? 'Synced to Dropbox' : 'Dropbox upload pending'} />}
      </View>
      <Text style={[s.caps, {color: c.muted}]}>{savedDate(item.savedAt)}</Text>
    </View>
    <View style={[s.row, {alignItems: 'flex-start', gap: 14}]}>
      <View style={[s.fill, {gap: 5}]}>
        <Text numberOfLines={3} style={[!item.note && title === item.url ? s.copy : s.sub, {color: c.ink}]}>{title}</Text>
        {!!item.author && <Text numberOfLines={1} style={[s.small, {color: c.muted}]}>{item.author}</Text>}
        {!!excerpt && excerpt !== title && <Text numberOfLines={3} style={[s.small, {color: c.muted}]}>{excerpt}</Text>}
      </View>
      {!!item.images[0] && <BookmarkPicture src={item.images[0]} style={styles.thumb} />}
    </View>
    {(item.unread || item.archived) && <View style={s.wrap}>
      {item.unread && <Label>Unread</Label>}
      {item.archived && <Text style={[s.caps, {color: c.muted}]}>{filters.offline}</Text>}
    </View>}
    <View style={s.wrap}>
      {item.tags.slice(0, 3).map(label => <Text numberOfLines={1} key={label} style={styles.tag}>{label}</Text>)}
      {item.tags.length > 3 && <Text style={[s.caps, {color: c.muted}]}>+{item.tags.length - 3}</Text>}
      <Pressable accessibilityLabel="Add tag" accessibilityRole="button" disabled={selecting} hitSlop={6}
        onPress={() => tag(item)} style={({pressed}) => ({width: 32, height: 32, borderWidth: 1,
          borderColor: c.accent, alignItems: 'center', justifyContent: 'center', opacity: selecting ? 0 : pressed ? 0.6 : 1})}>
        <Plus size={18} color={c.accent} />
      </Pressable>
    </View>
    {item.suggestions.length > 0 && <Text numberOfLines={2} style={[s.small, {color: c.sand}]}>
      <Text style={[s.caps, {color: c.accent}]}>Suggested · {item.suggestions.length}  </Text>{item.suggestions.slice(0, 3).join(' · ')}
    </Text>}
  </Pressable>;
});

function Empty({searching, add}: {searching: boolean; add: () => void}) {
  if (searching) return <View style={s.group}>
    <Text style={[s.sub, {color: c.ink}]}>No matches</Text>
    <Hint>Try fewer filters or words, or search for tag:design or site:example.com.</Hint>
  </View>;
  return <View style={{gap: 16, paddingTop: 16}}>
    <BookmarkDiagram />
    <Text style={[s.title, {color: c.ink}]}>Save your first link</Text>
    <Text style={[s.copy, {color: c.muted}]}>Share a post or page to Bookmarks from another app, or paste its link here.</Text>
    <Button label="Add a link" icon={BookmarkPlus} onPress={add} kind="primary" />
  </View>;
}

function useSyncSnapshot(active: boolean, revision: number, rows: Item[]) {
  const [snapshot, setSnapshot] = useState<SyncSnapshot | null>(null);
  const ids = useMemo(() => JSON.stringify(rows.map(item => item.id)), [rows]);
  useEffect(() => {
    if (!active) return;
    let current = true;
    function load() {
      api.syncSnapshot(ids).then(value => { if (current) setSnapshot(value); },
        () => { if (current) setSnapshot(null); });
    }
    const listener = DeviceEventEmitter.addListener('transfersChanged', kind => { if (kind === 'sync') load(); });
    load();
    return () => { current = false; listener.remove(); };
  }, [active, revision, ids]);
  return snapshot;
}

function SettingsButton({pending, settings}: Pick<Props, 'settings'> & {pending?: number}) {
  return <View>
    <Button label="Settings" kind="icon" icon={Settings2} onPress={settings}
      accessibilityLabel={pending ? `Settings, ${pending} pending Dropbox uploads` : 'Settings'} />
    {!!pending && <View pointerEvents="none" style={{position: 'absolute', top: 4, right: 4,
      width: 13, height: 13, borderRadius: 7, borderWidth: 2, borderColor: c.paper, backgroundColor: c.accent}} />}
  </View>;
}

function SearchBar({tags, value, change, submit}: {
  tags: boolean; value: string; change: (text: string) => void; submit?: () => void;
}) {
  const [focused, focus] = useState(false);
  return <View style={[s.fill, s.row, {backgroundColor: c.card, paddingLeft: 12, paddingRight: 4, borderWidth: 1, borderColor: focused ? c.accent : c.line}]}>
    <Search color={c.muted} size={20} />
    <TextInput accessibilityLabel={tags ? 'Search tags' : 'Search bookmarks'} value={value}
      placeholder={tags ? 'Search tags' : focused ? 'tag:… or site:…' : 'Search your library'}
      returnKeyType="search" autoCapitalize="none" autoCorrect={false} onChangeText={change} onSubmitEditing={submit}
      onFocus={() => focus(true)} onBlur={() => focus(false)} placeholderTextColor={c.muted}
      style={[s.fill, {fontFamily: 'Grotesk', fontSize: 17, minHeight: 48, color: c.ink, paddingHorizontal: 0}]} />
    {!!value && <Button label="Clear search" kind="icon" icon={X} onPress={() => change('')} />}
  </View>;
}

type Props = {
  active: boolean; revision: number; query: string; setQuery: (value: string) => void;
  open: (id: string) => void; settings: () => void; add: () => void; refresh: () => void;
};

type DirectoryProps = Pick<Props, 'revision' | 'query' | 'refresh'> & {choose: (label: string) => void; manage: (tag: Tag) => void};
function Directory({revision, query, refresh, choose, manage}: DirectoryProps) {
  const {matches, name, loading, error, empty} = useTags(revision, query);
  return <FlatList data={matches} keyExtractor={tag => tag.label} keyboardShouldPersistTaps="handled" keyboardDismissMode="on-drag"
    contentContainerStyle={[styles.content, {paddingTop: 16}]} onRefresh={refresh} refreshing={loading && !empty}
    ListHeaderComponent={<Label>Confirmed tags · {matches.length}</Label>}
    renderItem={({item}) => <View style={[s.row, styles.directory]}>
      <Pressable accessibilityRole="button" onPress={() => choose(item.label)} style={[s.fill, s.row, {minHeight: 48}]}>
        <Text style={[s.fill, s.copy, {color: c.ink}]}>{item.label}</Text>
        <Text style={[s.caps, {color: c.sand}]}>{item.count}</Text>
      </Pressable>
      <Button label={`Manage tag ${item.label}`} icon={Pencil} kind="icon" onPress={() => manage(item)} />
    </View>}
    ListEmptyComponent={!loading && !error ? <Hint>{name ? 'No matching tags.' : 'Tags you add or approve will appear here.'}</Hint> : undefined}
    ListFooterComponent={error || (loading && empty) ? <Loading error={error} retry={refresh} /> : undefined} />;
}

function useBookmarks(active: boolean, key: string | null, revision: number, holdPage: (revision: number) => void) {
  const list = useRef<FlatList<Item>>(null);
  const [{rows, next, attempt}, dispatch] = useReducer(pageState, initialPage);
  const request = useRef(0);
  const pages = useRef(1);
  const lastKey = useRef(key);
  const loaded = useRef<number | null>(null);
  const load = useCallback(async (cursor: string) => {
    if (!active || key === null) return;
    const token = ++request.current;
    loaded.current = null;
    dispatch({type: 'start', cursor});
    try {
      const result = await readWindow(api.list, key, cursor, pages.current, () => token === request.current);
      if (!result || token !== request.current) return;
      pages.current = result.depth;
      if (result.depth > 1) holdPage(revision);
      dispatch({type: 'success', page: result.page});
    } catch (e) {
      if (token !== request.current) return;
      dispatch({type: 'failure', error: message(e)});
    }
    loaded.current = revision;
  }, [active, key, revision, holdPage]);
  useEffect(() => {
    if (!active) return;
    if (lastKey.current !== key) {
      lastKey.current = key;
      loaded.current = null;
      pages.current = 1;
      dispatch({type: 'reset'});
      list.current?.scrollToOffset({offset: 0, animated: false});
    }
    if (key === null) return;
    const timer = loaded.current === revision ? undefined : setTimeout(() => { void load(''); }, key ? 65 : 0);
    return () => { clearTimeout(timer); ++request.current; };
  }, [active, key, load, revision]);
  return {list, rows, next, attempt, loading: !!attempt && !attempt.error, load};
}

const tabs = ['Recent', 'Tags', 'A–Z'] as const;
type Tab = typeof tabs[number];
type Selection = {revision: number; ids: Set<string>};

export function Library({active, revision, query, setQuery, open, settings, add, refresh}: Props) {
  const [tab, setTab] = useState<Tab>('Recent');
  const [tagSearch, setTagSearch] = useState('');
  const [submitted, setSubmitted] = useState('');
  const [editing, setEditing] = useState<Tag | null>(null);
  const [tagging, setTagging] = useState<Item | null>(null);
  const [states, setStates] = useState<Filter[]>([]);
  const [selection, setSelection] = useState<Selection | null>(null);
  const [batch, setBatch] = useState<Item[] | null>(null);
  const [pageRevision, holdPage] = useState<number>();
  const tags = tab === 'Tags';
  const text = searchText(query, submitted);
  const key = tags ? null : [tab === 'A–Z' ? 'sort:alpha' : '', ...states.map(f => `is:${f}`), text].filter(Boolean).join(' ');
  // Worker notifications must not collapse later pages or replace proposals under review.
  const displayedRevision = pageRevision ?? selection?.revision ?? revision;
  const {list, rows, loading, next, attempt, load} = useBookmarks(active, key, displayedRevision, holdPage);
  const sync = useSyncSnapshot(active, revision, rows);
  useEffect(() => { holdPage(undefined); }, [active, key]);
  useEffect(() => {
    // The reader can set a site or tag search while the library is hidden.
    setTab(current => current === 'Tags' ? 'Recent' : current);
    setSelection(null);
    setBatch(null);
    setEditing(null);
  }, [query]);
  useEffect(() => {
    if (!active || !selection || batch) return;
    const sub = BackHandler.addEventListener('hardwareBackPress', () => { setSelection(null); return true; });
    return () => sub.remove();
  }, [active, selection, batch]);
  const toggle = useCallback((id: string) => {
    Keyboard.dismiss();
    setSelection(current => {
      if (!current && loading) return null;
      const ids = new Set(current?.ids);
      if (ids.has(id)) ids.delete(id); else ids.add(id);
      return {ids, revision: current?.revision ?? displayedRevision};
    });
  }, [displayedRevision, loading]);
  function choose(label: string) {
    Keyboard.dismiss();
    setQuery(`tag:${JSON.stringify(label)}`);
    setTab('Recent');
  }
  function reload() {
    holdPage(undefined);
    refresh();
  }
  function done() {
    setSelection(null);
    setBatch(null);
    setEditing(null);
    reload();
  }
  const all = selection?.ids.size === rows.length;
  return <>
    <View style={editing || batch ? styles.hidden : s.fill}>
      {selection ? <View style={styles.masthead}>
        <View style={s.row}>
          <Button label="Cancel selection" kind="icon" icon={X} onPress={() => setSelection(null)} />
          <Text style={[s.fill, s.copy, {color: c.ink}]}>{selection.ids.size} selected</Text>
          <Button label="Actions" kind="primary" disabled={!selection.ids.size} onPress={() => setBatch(rows.filter(item => selection.ids.has(item.id)))} />
        </View>
        <Button label={all ? 'Deselect all' : `Select all loaded · ${rows.length}`} onPress={() => setSelection({...selection,
          ids: all ? new Set() : new Set(rows.map(item => item.id))})} />
      </View> : <View style={styles.masthead}>
        <View style={[s.row, {gap: 4}]}>
          <SearchBar tags={tags} value={tags ? tagSearch : query}
            change={tags ? setTagSearch : value => { setSubmitted(''); setQuery(value); }}
            submit={tags ? undefined : () => setSubmitted(query.trim())} />
          <SettingsButton pending={sync?.pending} settings={settings} />
          <Pressable accessibilityRole="button" accessibilityLabel="Save a link or note" onPress={add}
            style={({pressed}) => ({backgroundColor: c.accent, width: 48, height: 48, alignItems: 'center', justifyContent: 'center', opacity: pressed ? 0.7 : 1})}>
            <Plus size={25} color={c.onAccent} />
          </Pressable>
        </View>
        <View style={s.row}>
          {tabs.map(name => <Pressable key={name} accessibilityRole="tab" accessibilityLabel={name === 'A–Z' ? 'Alphabetical' : name}
            accessibilityState={{selected: tab === name}} onPress={() => { Keyboard.dismiss(); setTab(name); }}
            style={[styles.tab, {borderColor: tab === name ? c.accent : c.line}]}>
            <Text style={[s.caps, {color: tab === name ? c.accent : c.sand}]}>{name}</Text>
          </Pressable>)}
          <Pressable accessibilityRole="button" disabled={tags || loading || !rows.length} accessibilityLabel="Select bookmarks"
            onPress={() => { Keyboard.dismiss(); setSelection({revision: displayedRevision, ids: new Set()}); }}
            style={[styles.tab, {borderColor: 'transparent', opacity: tags || loading || !rows.length ? 0.4 : 1}]}>
            <Label>Select</Label>
          </Pressable>
        </View>
      </View>}
      {tags ? <Directory revision={revision} query={tagSearch} refresh={refresh} choose={choose}
        manage={tag => { Keyboard.dismiss(); setEditing(tag); }} /> : <>
        {!selection && <FilterBar value={states} change={setStates} />}
        {!selection && !text && !!query.trim() && <Hint>Press Search to match a single character.</Hint>}
        <FlatList ref={list} data={rows} keyExtractor={item => item.id}
          renderItem={({item}) => <Card item={item} synced={sync?.synced[item.id]} selected={selection?.ids.has(item.id)}
            open={open} toggle={toggle} tag={setTagging} />}
          contentContainerStyle={styles.content} keyboardShouldPersistTaps="handled" keyboardDismissMode="on-drag"
          refreshControl={!selection ? <RefreshControl refreshing={loading && !!rows.length && !attempt?.cursor} onRefresh={reload}
            colors={[c.accent]} progressBackgroundColor={c.card} /> : undefined}
          ListEmptyComponent={!attempt ? <Empty searching={!!text || !!states.length} add={add} /> : undefined}
          ListFooterComponent={<View style={s.group}>
            {!selection && displayedRevision !== revision && <Button label="Library changed · Refresh" onPress={reload} />}
            {attempt?.error ? <Loading error={attempt.error} retry={() => load(attempt.cursor)} /> : loading
              ? <ActivityIndicator color={c.accent} /> : next ? <Button label="Show more"
                onPress={() => { holdPage(displayedRevision); void load(next); }} /> : null}
          </View>} />
      </>}
    </View>
    {active && tagging && <QuickTags item={tagging} back={() => setTagging(null)} done={() => { setTagging(null); reload(); }} />}
    {active && editing && <TagEditor tag={editing} back={() => setEditing(null)} done={done} />}
    {active && batch && <BulkActions items={batch} back={() => setBatch(null)} done={done} />}
  </>;
}
