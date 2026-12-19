import React, {useEffect, useRef, useState} from 'react';
import {ActivityIndicator, Alert, Pressable, ScrollView, Text, ToastAndroid, View} from 'react-native';
import BookmarkPicture from '../specs/BookmarkPictureNativeComponent';
import {BookmarkPlus, Check, ClipboardPaste, ExternalLink, ImagePlus, Pencil, Plus, Share2, Sparkles, Trash2, X} from 'lucide-react-native';
import BookmarkEmbed from '../specs/BookmarkEmbedNativeComponent';
import {QuickTags} from './LibraryActions';
import {addTags, dismissAll, dismissTag, mergePending} from './tagReview';
import {api, sameNoteImages, type Item} from '../api';
import {Button, colors as c, domain, Field, Header, Hint, Label, Loading, message, Panel, s, savedDate, Toggle, useTask} from './common';

type Actions = {back: () => void; refresh: () => void; open: (id: string) => void};
type NoteDraft = Pick<Item, 'notes' | 'noteImages' | 'noteImageUris'>;
const pictureLimit = 12;

function hasContent({notes, noteImages}: NoteDraft) {
  return !!notes.trim() || !!noteImages?.length;
}

function Picture({uri, index, thumbnail, alt}: {uri?: string; index: number; thumbnail?: boolean; alt?: string}) {
  const [aspectRatio, setAspectRatio] = useState(1.4);
  const [failed, setFailed] = useState(false);
  const {run} = useTask();
  if (!uri) return <Hint>Picture {index + 1} unavailable</Hint>;
  const label = alt || `Note picture ${index + 1}`;
  const preview = failed ? <Hint>{thumbnail ? 'Preview unavailable' : 'Open original'}</Hint> :
    <BookmarkPicture src={uri} accessible={thumbnail} accessibilityLabel={label}
      onPictureSize={({nativeEvent: {ratio}}) => ratio ? setAspectRatio(ratio) : setFailed(true)}
      style={thumbnail ? {width: 100, height: 100} : {width: '100%', aspectRatio, backgroundColor: c.card}} />;
  if (thumbnail) return preview;
  return <Pressable accessibilityRole="button" accessibilityLabel={label} accessibilityHint="Open original image"
    onPress={() => run(() => api.openPicture(uri))}>{preview}</Pressable>;
}

function NoteField({note, draft, change, busy, attaching}: {
  note?: boolean; draft: NoteDraft; change: (patch: Partial<NoteDraft>) => void;
  busy: boolean; attaching: ReturnType<typeof useTask>;
}) {
  const {notes, noteImages = [], noteImageUris} = draft;
  const full = noteImages.length >= pictureLimit;
  function attach(source: typeof api.pickNoteImages) {
    void attaching.run(async () => {
      const previews = await source();
      const additions = Object.keys(previews).filter(hash => !noteImages.includes(hash));
      if (!additions.length) return ToastAndroid.show('Already attached.', ToastAndroid.SHORT);
      if (noteImages.length + additions.length > pictureLimit) throw new Error(`Attach up to ${pictureLimit} pictures.`);
      change({noteImages: [...noteImages, ...additions], noteImageUris: {...noteImageUris, ...previews}});
    });
  }
  return <View style={s.group}>
    <Field label={note ? 'Note' : 'Notes'} value={notes} placeholder={note ? undefined : 'What made this worth saving?'} multiline maxLength={65536}
      editable={!busy} onChangeText={value => change({notes: value})}
      actions={<View style={s.wrap}>
        {attaching.busy
          ? <ActivityIndicator style={{width: 48, height: 48}} color={c.accent} accessibilityLabel="Attaching pictures" />
          : <Button label="Attach pictures" icon={ImagePlus} kind="icon" disabled={busy || full} onPress={() => attach(api.pickNoteImages)} />}
        <Button label="Paste picture" icon={ClipboardPaste} disabled={busy || full} onPress={() => attach(api.pasteNoteImages)} />
      </View>} />
    {!!noteImages.length && <View style={s.wrap}>
      {noteImages.map((hash, index) => <View key={hash} style={{width: 100, height: 100, backgroundColor: c.card, justifyContent: 'center'}}>
        <Picture uri={noteImageUris?.[hash]} index={index} thumbnail />
        <Pressable accessibilityRole="button" accessibilityLabel={`Remove picture ${index + 1}`} disabled={busy}
          onPress={() => change({noteImages: noteImages.filter(image => image !== hash)})} hitSlop={6}
          style={{position: 'absolute', top: 0, right: 0, padding: 8, backgroundColor: c.card}}>
          <X size={20} color={c.accent} />
        </Pressable>
      </View>)}
    </View>}
  </View>;
}

export function Add({back, refresh, open}: Actions) {
  const [url, setUrl] = useState('');
  const [description, setDescription] = useState('');
  const [note, setNote] = useState(false);
  const [title, setTitle] = useState('');
  const [body, setBody] = useState<NoteDraft>({notes: ''});
  const [linkNotes, setLinkNotes] = useState<NoteDraft>({notes: ''});
  const [unread, setUnread] = useState(false);
  const saving = useTask();
  const attaching = useTask();
  const busy = saving.busy || attaching.busy;
  const valid = note ? !!title.trim() && hasContent(body) : !!url.trim();
  function cancel() {
    if (busy) return;
    if (!hasContent(body) && !hasContent(linkNotes) && !title && !url && !description) return back();
    Alert.alert('Discard this draft?', 'It hasn’t been saved.', [
      {text: 'Keep editing', style: 'cancel'}, {text: 'Discard', style: 'destructive', onPress: back},
    ]);
  }
  function save() {
    if (!valid || busy) return;
    void saving.run(async () => {
      const id = note ? await api.createNote(title, body.notes, unread, body.noteImages)
        : await api.save(url.trim(), description.trim(), unread, linkNotes.notes, linkNotes.noteImages);
      refresh();
      open(id);
    });
  }
  return <>
    <Header title={note ? 'New note' : 'New bookmark'} back={cancel} />
    <ScrollView keyboardShouldPersistTaps="handled" contentContainerStyle={s.page}>
      <View style={s.row}>
        <Button label="Link" disabled={busy} kind={note ? 'light' : 'primary'} onPress={() => setNote(false)} />
        <Button label="Note" disabled={busy} kind={note ? 'primary' : 'light'} onPress={() => setNote(true)} />
      </View>
      {note ? <Field label="Title" autoFocus maxLength={1024} value={title} editable={!busy} onChangeText={setTitle} /> : <>
        <Field label="Page or post URL" placeholder="https://…" autoFocus autoCorrect={false} autoCapitalize="none"
          editable={!busy} keyboardType="url" value={url} onChangeText={setUrl} returnKeyType="done" onSubmitEditing={save} />
        <Field label="Page or post text (optional)" multiline maxLength={4096} value={description}
          placeholder="Useful when sharing only a link from X" editable={!busy} onChangeText={setDescription} />
      </>}
      <NoteField note={note} draft={note ? body : linkNotes} busy={busy} attaching={attaching}
        change={patch => (note ? setBody : setLinkNotes)(current => ({...current, ...patch}))} />
      <Toggle title="Read later" value={unread} disabled={busy} change={setUnread} />
      <Button label={saving.busy ? 'Saving…' : note ? 'Save note' : 'Save bookmark'} kind="primary" disabled={busy || !valid} onPress={save} icon={BookmarkPlus} />
      {!note && <Hint>With a provider enabled, tags are suggested automatically from this text or the captured page. Suggestions need your approval.</Hint>}
    </ScrollView>
  </>;
}

function Review({item, busy, change}: {item: Item; busy: boolean; change: (item: Item) => void}) {
  if (!item.suggestions.length) return null;
  const approve = (labels: string[]) => change(addTags(item, labels, api.tagKey));
  return <Panel>
    <View style={[s.row, {paddingBottom: 14, borderBottomWidth: 1, borderColor: c.line}]}>
      <View style={s.fill}><Label>Suggested · {item.suggestions.length} pending</Label></View>
      <Button label="Approve all suggestions" icon={Check} kind="icon" disabled={busy} onPress={() => approve(item.suggestions)} />
      <Button label="Dismiss all suggestions" icon={X} kind="icon" disabled={busy} onPress={() => change(dismissAll(item))} />
    </View>
    {item.suggestions.map(tag => <View key={tag} style={s.row}>
      <Text style={[s.copy, s.fill, {color: c.ink}]}>{tag}</Text>
      <Button label={`Approve ${tag}`} icon={Check} disabled={busy} kind="icon" onPress={() => approve([tag])} />
      <Button label={`Dismiss ${tag}`} icon={X} disabled={busy} kind="icon" onPress={() => change(dismissTag(item, tag, api.tagKey))} />
    </View>)}
  </Panel>;
}

function Editor({initial, revision, close, saved}: {initial: Item; revision: number; close: () => void; saved: (id: string) => void}) {
  const saving = useTask();
  const attaching = useTask();
  const busy = saving.busy || attaching.busy;
  const generation = useTask();
  const [draft, setDraft] = useState(initial);
  const [tag, setTag] = useState('');
  const [model, setModel] = useState('Gemma');
  const opened = useRef(revision);
  const {tags, title, summary, notes} = draft;
  const valid = !draft.note || (!!title.trim() && hasContent(draft));
  useEffect(() => {
    let active = true;
    api.settings().then(value => { if (active) setModel(value.localName); }, e => {
      if (active) Alert.alert('Couldn’t load model settings', message(e));
    });
    return () => { active = false; };
  }, []);
  useEffect(() => {
    let active = true;
    // Background capture can finish while the user is editing. Import proposals only,
    // never replace the draft or its original three-way merge base.
    if (revision !== opened.current) api.get(initial.id).then(latest => {
      if (active && latest) setDraft(current => mergePending(current, latest.suggestions, api.tagKey));
    }, e => { if (active) Alert.alert('Couldn’t load suggestions', message(e)); });
    return () => { active = false; };
  }, [revision, initial.id]);
  function withTag() {
    return tag.trim() ? addTags(draft, [tag], api.tagKey) : draft;
  }
  function addTag() { setDraft(withTag()); setTag(''); }
  function suggest() {
    void generation.run(async () => {
      const current = withTag();
      const labels = await api.suggestTags(current);
      const updated = mergePending(current, labels, api.tagKey);
      if (updated === current) ToastAndroid.show('No new suggestions.', ToastAndroid.SHORT);
      else setDraft(value => value === current ? updated : mergePending(value, labels, api.tagKey));
    });
  }
  function cancel() {
    if (busy) return;
    if (draft.url === initial.url && title === initial.title && summary === initial.summary && notes === initial.notes &&
        sameNoteImages(draft.noteImages, initial.noteImages) && !!draft.unread === !!initial.unread &&
        tags === initial.tags && draft.dismissed === initial.dismissed && !tag.trim()) return close();
    Alert.alert('Discard edits?', 'Your changes haven’t been saved.', [
      {text: 'Keep editing', style: 'cancel'}, {text: 'Discard', style: 'destructive', onPress: close},
    ]);
  }
  function save() {
    void saving.run(async () => {
      saved(await api.edit(withTag()));
    });
  }
  return <>
    <Header title={draft.note ? 'Edit note' : 'Edit bookmark'} back={cancel}>
      <Button label={saving.busy ? 'Saving…' : 'Save'} disabled={busy || !valid} kind="primary" onPress={save} />
    </Header>
    <ScrollView keyboardShouldPersistTaps="handled" contentContainerStyle={s.page}>
      {!draft.note && <Field label="URL" value={draft.url} editable={!busy} maxLength={8192}
        keyboardType="url" autoCapitalize="none" autoCorrect={false} onChangeText={url => setDraft({...draft, url})} />}
      <Field label="Title" value={title} editable={!busy} multiline maxLength={1024} onChangeText={value => setDraft({...draft, title: value})} />
      {!draft.note && <Field label="Summary" value={summary} editable={!busy} multiline maxLength={4096} onChangeText={value => setDraft({...draft, summary: value})} />}
      <NoteField note={draft.note} draft={draft} busy={busy} attaching={attaching}
        change={patch => setDraft(current => ({...current, ...patch}))} />
      <Toggle title="Read later" value={!!draft.unread} disabled={busy} change={unread => setDraft({...draft, unread})} />
      <View style={s.group}>
        <Label>Confirmed tags · {tags.length}</Label>
        {!!tags.length && <View style={s.wrap}>{tags.map(t => <Button key={t} label={t} accessibilityLabel={`Remove tag ${t}`} icon={X} disabled={busy}
          onPress={() => setDraft(dismissTag({...draft, tags: tags.filter(v => v !== t)}, t, api.tagKey))} />)}</View>}
        <View style={[s.row, {alignItems: 'flex-end'}]}>
          <View style={s.fill}><Field label="New tag" value={tag} editable={!busy} maxLength={255} onChangeText={setTag}
            autoCapitalize="none" returnKeyType="done" onSubmitEditing={addTag} /></View>
          <Button label="Add" disabled={busy || !tag.trim()} onPress={addTag} />
        </View>
        <Hint>Tap a confirmed tag to remove it. Save applies your edits and approvals.</Hint>
      </View>
      {!draft.note && <Button label={generation.busy ? 'Suggesting tags…' : `Suggest tags with ${model}`} icon={Sparkles}
        disabled={busy || generation.busy} onPress={suggest} />}
      <Review item={draft} busy={busy} change={setDraft} />
    </ScrollView>
  </>;
}

type Props = Actions & {id: string; revision: number; edit: boolean; filter: (query: string) => void; setEdit: (value: boolean) => void};
export function Reader({id, revision, edit, setEdit, open, filter, refresh, back}: Props) {
  const [item, setItem] = useState<Item | null>();
  const [tagging, setTagging] = useState(false);
  const [error, setError] = useState('');
  const {busy, run} = useTask();
  // Freeze the original during edits. Reload after closing, including on cancel.
  const editing = edit && !!item && !error;
  useEffect(() => {
    if (editing) return;
    let active = true;
    setError('');
    api.get(id).then(value => { if (active) setItem(value); }, e => { if (active) setError(message(e)); });
    return () => { active = false; };
  }, [id, revision, editing]);
  if (editing && item) return <Editor initial={item} revision={revision} close={() => setEdit(false)} saved={next => { open(next); refresh(); }} />;
  if (!item || error) return <>
    <Header title="Bookmark" back={back} />
    <Loading error={error || (item === null ? 'This bookmark is no longer available.' : '')} retry={refresh} />
  </>;
  const {id: currentId, url, title, author, tags, summary, notes, noteImages, noteImageUris, text, images, savedAt, links, altText} = item;
  const descriptions = altText?.split('\n');
  function remove() {
    Alert.alert(item?.note ? 'Delete note?' : 'Delete bookmark?', 'This removes it from your library and synced devices.', [
      {text: 'Cancel', style: 'cancel'}, {text: 'Delete', style: 'destructive', onPress: () => run(async () => {
        await api.remove(currentId); refresh(); back();
      })},
    ]);
  }
  function review(updated: Item) {
    void run(async () => { await api.edit(updated); refresh(); });
  }
  const host = domain(url);
  return <>
    <Header title={item.note ? 'Note' : 'Bookmark'} back={back}>
      <Button label="Edit" disabled={busy} icon={Pencil} onPress={() => setEdit(true)} />
    </Header>
    <ScrollView contentContainerStyle={s.page}>
      <View style={s.group}>
        {!item.note && <Pressable accessibilityRole="button" accessibilityLabel={`Filter by ${host}`} onPress={() => filter(`site:${JSON.stringify(host)}`)}>
          <Label>{host}</Label>
        </Pressable>}
        {!!title && title !== url && <Text selectable style={[s.title, {color: c.ink}]}>{title}</Text>}
        <Hint>{author ? `${author}  ·  ` : ''}{savedDate(savedAt)}</Hint>
        {!item.note && <Text selectable style={[s.small, {color: c.accent}]}>{url}</Text>}
        {item.embed && <BookmarkEmbed key={item.embed.src} src={item.embed.src} accessibilityLabel={item.embed.title}
          style={{width: '100%', aspectRatio: 16 / 9, minHeight: 200}} />}
        <View style={s.wrap}>
          {!item.note && <Button label="Open" kind="primary" icon={ExternalLink} onPress={() => run(() => api.open(url))} />}
          <Button label="Share" icon={Share2} onPress={() => run(() => api.share(item.note ? `${title}\n\n${notes}` : url))} />
          <Button label={item.unread ? 'Mark read' : 'Read later'} disabled={busy}
            onPress={() => review({...item, unread: !item.unread})} />
        </View>
      </View>
      <View style={s.group}>
        <Label>Confirmed tags</Label>
        <View style={s.wrap}>
          {tags.map(t => <Button key={t} label={t} accessibilityLabel={`Filter by tag ${t}`} onPress={() => filter(`tag:${JSON.stringify(t)}`)} />)}
          <Button label="Add tag" icon={Plus} kind="icon" disabled={busy} onPress={() => setTagging(true)} />
        </View>
      </View>
      {tagging && <QuickTags item={item} back={() => setTagging(false)} done={() => { setTagging(false); refresh(); }} />}
      <Review item={item} busy={busy} change={review} />
      {!!summary && <View style={s.group}><Label>Summary</Label><Text selectable style={[s.copy, {color: c.ink}]}>{summary}</Text></View>}
      {(!!notes || !!noteImages?.length) && <View style={[s.group, {borderLeftWidth: 3, borderColor: c.accent, paddingLeft: 15}]}>
        <Label>{item.note ? 'Note' : 'Notes'}</Label>
        {!!notes && <Text selectable style={[s.copy, {color: c.ink}]}>{notes}</Text>}
        {noteImages?.map((hash, index) => <Picture key={hash} uri={noteImageUris?.[hash]} index={index} />)}
      </View>}
      {item.canCapture && <Button label={text || images.length ? 'Refresh offline copy' : 'Save offline copy'} disabled={busy}
        onPress={() => run(async () => {
          await api.capturePage(currentId);
          ToastAndroid.show('Offline copy queued', ToastAndroid.SHORT);
        })} />}
      {item.canCapture && <Button label="Capture in browser" disabled={busy}
        onPress={() => run(() => api.captureInBrowser(currentId))} />}
      {(images.length > 0 || !!altText || (!!text && text !== summary)) && <View style={s.group}>
        <Label>Offline copy</Label>
        {images.map((uri, index) => <Picture key={uri || index} uri={uri} index={index}
          alt={descriptions?.[index] || `Saved image ${index + 1}`} />)}
        {!!altText && <Hint>{altText}</Hint>}
        {!!text && text !== summary && <Text selectable style={[s.copy, {fontSize: 18, lineHeight: 28, color: c.ink}]}>{text}</Text>}
      </View>}
      {!!links?.length && <View style={s.group}>
        <Label>Related links</Label>
        {links.map(link => <Panel key={link}>
          <Hint>{link}</Hint>
          <View style={s.wrap}>
            <Button label="Open" icon={ExternalLink} onPress={() => run(() => api.open(link))} />
            <Button label="Save article" icon={BookmarkPlus} disabled={busy} onPress={() => run(async () => {
              const article = await api.save(link); refresh(); open(article);
            })} />
          </View>
        </Panel>)}
      </View>}
      <Button label={item.note ? 'Delete note' : 'Delete bookmark'} kind="danger" icon={Trash2} disabled={busy} onPress={remove} />
    </ScrollView>
  </>;
}
