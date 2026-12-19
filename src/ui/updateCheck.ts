export type Release = {versionCode: number; versionName: string; size: number; sha256: string};

type ExpoUpdates = {
  checkForUpdateAsync(): Promise<{isAvailable: boolean}>;
  fetchUpdateAsync(): Promise<{isNew: boolean}>;
};

// A full APK can carry a new Expo certificate. Don't let a failed check or
// fetch hide it, but don't report "current" if Expo couldn't be verified.
export async function checkUpdates(expo: ExpoUpdates, checkApk: () => Promise<Release | null>, downloading: () => void) {
  try {
    if ((await expo.checkForUpdateAsync()).isAvailable) {
      downloading();
      if ((await expo.fetchUpdateAsync()).isNew) return 'ready' as const;
    }
  } catch (expoError) {
    const fallback = await checkApk().catch(() => null);
    if (fallback) return fallback;
    throw expoError;
  }
  return checkApk();
}
