// An empty path represents loose bookmarks, not the parent of every folder.
export function folderRows(paths: string[], selected: Set<string>) {
  const counts = new Map<string, {total: number; checked: number}>();
  for (const path of paths) {
    const included = selected.has(path);
    let prefix = path;
    while (true) {
      let count = counts.get(prefix);
      if (!count) counts.set(prefix, count = {total: 0, checked: 0});
      count.total++;
      if (included) count.checked++;
      const end = prefix.lastIndexOf(' / ');
      if (end < 0) break;
      prefix = prefix.slice(0, end);
    }
  }
  return Array.from(counts, ([path, {total, checked}]) => ({
    path, checked: checked === total ? true : checked === 0 ? false : 'mixed' as const,
  })).sort((a, b) => a.path.localeCompare(b.path));
}

export function toggleFolder(paths: string[], selected: Set<string>, path: string, include: boolean) {
  const next = new Set(selected);
  const prefix = `${path} / `;
  for (const candidate of paths) {
    if (candidate !== path && !candidate.startsWith(prefix)) continue;
    if (include) next.add(candidate);
    else next.delete(candidate);
  }
  return next;
}
