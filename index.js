import {registerRootComponent} from 'expo';
import * as Updates from 'expo-updates';
import {runtimePaths} from './runtime/assets';
import Native from './src/specs/NativeBookmarks';
import App from './App';

// Resolve only the running update, never a download pending restart. No asset
// bytes cross the bridge. Embedded/emergency launches reset the worker snapshot.
Native.activateRuntime(runtimePaths(Updates.manifest.extra?.bookmarks, Updates.localAssets));

registerRootComponent(App);
