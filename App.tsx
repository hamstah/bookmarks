import React, {useCallback, useEffect, useRef, useState} from 'react';
import {Alert, AppState, DeviceEventEmitter, Keyboard, StatusBar, View} from 'react-native';
import {useFonts} from 'expo-font';
import {SafeAreaProvider, SafeAreaView} from 'react-native-safe-area-context';
import {api} from './src/api';
import {colors as c, message, s} from './src/ui/common';
import {Library} from './src/ui/Library';
import {Add, Reader} from './src/ui/Reader';
import {Preferences} from './src/ui/Preferences';
import {ImportScreen} from './src/ui/ImportScreen';

type Page = {name: 'home' | 'settings' | 'add'} | {name: 'reader'; id: string; edit: boolean} | {name: 'import'; initial: string};

function Bookmarks() {
  const [page, navigate] = useState<Page>({name: 'home'});
  const [query, setQuery] = useState('');
  const [revision, update] = useState(0);
  const refresh = useCallback(() => update(current => current + 1), []);
  const back = useCallback(() => { Keyboard.dismiss(); navigate({name: 'home'}); }, []);
  const open = useCallback((id: string) => { Keyboard.dismiss(); navigate({name: 'reader', id, edit: false}); }, []);
  const [incoming, setIncoming] = useState<Page | null>(null);
  const mounted = useRef(false);
  useEffect(() => {
    mounted.current = true;
    function checkShare() {
      api.takeEdit().then(id => {
        if (id && mounted.current) setIncoming({name: 'reader', id, edit: true});
      }, error => Alert.alert('Couldn’t open shared bookmark', message(error)));
      api.takeImport().then(initial => {
        if (initial && mounted.current) setIncoming({name: 'import', initial});
      }, error => Alert.alert('Couldn’t open shared links', message(error)));
    }
    function changed() { refresh(); checkShare(); }
    checkShare();
    const event = DeviceEventEmitter.addListener('libraryChanged', changed);
    const state = AppState.addEventListener('change', value => { if (value === 'active') changed(); });
    return () => { mounted.current = false; event.remove(); state.remove(); };
  }, [refresh]);
  useEffect(() => {
    if (!incoming || (page.name !== 'home' && !(page.name === 'reader' && !page.edit))) return;
    Keyboard.dismiss();
    navigate(incoming);
    setIncoming(null);
  }, [incoming, page]);
  const home = page.name === 'home';
  // Keep the mounted list and tag directory on their last revision while hidden.
  const [libraryRevision, showRevision] = useState(revision);
  useEffect(() => { if (home) showRevision(revision); }, [home, revision]);
  return <SafeAreaView style={[s.fill, {backgroundColor: c.paper}]}>
    <StatusBar barStyle="light-content" />
    <View style={home ? s.fill : {display: 'none'}} importantForAccessibility={home ? 'auto' : 'no-hide-descendants'}>
      <Library active={home} revision={libraryRevision} query={query} setQuery={setQuery} refresh={refresh} open={open}
        add={() => { Keyboard.dismiss(); navigate({name: 'add'}); }}
        settings={() => { Keyboard.dismiss(); navigate({name: 'settings'}); }} />
    </View>
    {page.name === 'reader' && <Reader key={page.id} {...page} setEdit={edit => navigate({...page, edit})}
      back={back} open={open} refresh={refresh} revision={revision} filter={value => { setQuery(value); back(); }} />}
    {page.name === 'add' && <Add back={back} open={open} refresh={refresh} />}
    {page.name === 'settings' && <Preferences back={back} revision={revision} refresh={refresh}
      startImport={() => navigate({name: 'import', initial: ''})} />}
    {page.name === 'import' && <ImportScreen initial={page.initial} refresh={refresh} back={back} />}
  </SafeAreaView>;
}

export default function App() {
  const [loaded, error] = useFonts({
    Display: require('@expo-google-fonts/tomorrow/500Medium/Tomorrow_500Medium.ttf'),
    Mono: require('@expo-google-fonts/ibm-plex-mono/500Medium/IBMPlexMono_500Medium.ttf'),
    Grotesk: require('@expo-google-fonts/space-grotesk/400Regular/SpaceGrotesk_400Regular.ttf'),
    GroteskBold: require('@expo-google-fonts/space-grotesk/600SemiBold/SpaceGrotesk_600SemiBold.ttf'),
  });
  return <SafeAreaProvider style={{backgroundColor: c.paper}}>{(loaded || error) && <Bookmarks />}</SafeAreaProvider>;
}
