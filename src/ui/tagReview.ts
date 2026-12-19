import type {Item} from '../api';

type Key = (label: string) => string;

export function searchTags<T extends {label: string}>(tags: T[], query: string) {
  const name = query.trim().replace(/\s+/g, ' ').normalize('NFC');
  const term = name.toLowerCase();
  const matches = term ? tags.filter(tag => tag.label.toLowerCase().includes(term)) : tags;
  const exact = term ? matches.find(tag => tag.label.toLowerCase() === term) : undefined;
  return {matches, exact, name};
}

// Keep existing user labels verbatim, even if the library already contains variants.
export function addTags(item: Item, labels: string[], key: Key): Item {
  const accepted = new Set(item.tags.map(key));
  const additions: string[] = [];
  for (const label of labels) {
    const name = label.trim().replace(/\s+/g, ' ');
    const id = key(name);
    if (!id || accepted.has(id)) continue;
    additions.push(name);
    accepted.add(id);
  }
  if (!additions.length) return item;
  return {...item, tags: [...item.tags, ...additions],
    dismissed: item.dismissed.filter(t => !accepted.has(key(t))),
    suggestions: item.suggestions.filter(t => !accepted.has(key(t))),
  };
}

export function dismissAll(item: Item): Item {
  return {...item, dismissed: [...item.dismissed, ...item.suggestions], suggestions: []};
}

export function dismissTag(item: Item, label: string, key: Key): Item {
  const id = key(label);
  return {...item, dismissed: [...item.dismissed, label],
    suggestions: item.suggestions.filter(t => key(t) !== id)};
}

export function mergePending(item: Item, proposals: string[], key: Key): Item {
  if (!proposals.length) return item;
  const seen = new Set([...item.tags, ...item.dismissed, ...item.suggestions].map(key));
  const additions = proposals.filter(t => {
    const id = key(t);
    if (!id || seen.has(id)) return false;
    seen.add(id);
    return true;
  });
  return additions.length ? {...item, suggestions: [...item.suggestions, ...additions]} : item;
}
