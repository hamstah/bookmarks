// Promise-based Manifest V3 APIs used by the popup and pairing worker.
interface ChromeTab {
  id?: number;
  active: boolean;
  discarded: boolean;
  url?: string;
  pendingUrl?: string;
  title?: string;
}

type HostPermissions = {origins: string[]};
type PhoneStorage = Partial<Record<'origin' | 'token' | 'setupOrigin', string>>;
type Verification = {error?: string};

declare const chrome: {
  storage: {
    local: {
      setAccessLevel(options: {accessLevel: 'TRUSTED_CONTEXTS'}): Promise<void>;
      get(keys: (keyof PhoneStorage)[]): Promise<PhoneStorage>;
      set(values: PhoneStorage): Promise<void>;
      remove(key: keyof PhoneStorage): Promise<void>;
      onChanged: {
        addListener(callback: (changes: Partial<Record<keyof PhoneStorage, {newValue?: unknown}>>) => void): void;
      };
    };
  };
  permissions: {
    contains(permissions: HostPermissions): Promise<boolean>;
    getAll(): Promise<HostPermissions>;
    remove(permissions: HostPermissions): Promise<boolean>;
    request(permissions: HostPermissions): Promise<boolean>;
  };
  tabs: {
    create(options: {url: string}): Promise<ChromeTab>;
    get(tabId: number): Promise<ChromeTab>;
    query(options: {active: boolean; currentWindow: boolean}): Promise<ChromeTab[]>;
    onUpdated: {
      addListener(callback: (id: number, change: {status?: string; url?: string}, tab: ChromeTab) => void): void;
    };
  };
  scripting: {
    executeScript(options: {target: {tabId: number}; world: 'ISOLATED'; files: string[]}): Promise<{result?: string}[]>;
    executeScript(options: {target: {tabId: number}; world: 'ISOLATED'; func: (...args: string[]) => Promise<number>; args: string[]}): Promise<{result?: number}[]>;
  };
  runtime: {
    getURL(path: string): string;
    sendMessage(message: string | {ticket: string; part: string}): Promise<Verification>;
    onMessage: {
      addListener(callback: (message: unknown, sender: {url?: string; tab?: ChromeTab}, reply: (result: Verification) => void) => boolean | void): void;
      removeListener(callback: (message: unknown, sender: {url?: string; tab?: ChromeTab}, reply: (result: Verification) => void) => boolean | void): void;
    };
  };
};
