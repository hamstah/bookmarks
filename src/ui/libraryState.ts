import type {Item} from '../api';

// Check the text before adding the tab and filter operators. A single Unicode
// code point can take two UTF-16 code units.
export function searchText(query: string, submitted: string) {
  const text = query.trim();
  return /^.$/u.test(text) && text !== submitted ? '' : text;
}

type Page = {rows: Item[]; next: string; restart?: boolean};
type Attempt = {cursor: string; error?: string};
type State = Page & {attempt: Attempt | null};
type Action = {type: 'reset'} | {type: 'start'; cursor: string} | {type: 'failure'; error: string} | {type: 'success'; page: Page};

export const initialPage: State = {rows: [], next: '', attempt: {cursor: ''}};

export function pageState(state: State, action: Action): State {
  switch (action.type) {
    case 'reset': return initialPage;
    case 'start': return {...state, attempt: {cursor: action.cursor}};
    case 'failure': return {...state, attempt: {cursor: state.attempt!.cursor, error: action.error}};
    case 'success': {
      const {rows, next} = action.page;
      if (!state.attempt!.cursor || action.page.restart) return {rows, next, attempt: null};
      // A background edit can move a ranked match into the following page.
      const seen = new Set(state.rows.map(item => item.id));
      return {rows: state.rows.concat(rows.filter(item => !seen.has(item.id))), next, attempt: null};
    }
  }
}

// Refresh the whole visible window before swapping rows, so returning from a
// reader several pages down never temporarily shortens the list to one page.
export async function readWindow(list: (query: string, cursor: string) => Promise<Page>, query: string,
  cursor: string, pages: number, current: () => boolean) {
  const page = await list(query, cursor);
  if (!current()) return;
  if (page.restart) return {page, depth: 1};
  if (cursor) return {page, depth: pages + 1};
  let depth = 1;
  if (pages === 1 || !page.next) return {page, depth};
  const seen = new Set(page.rows.map(item => item.id));
  while (depth < pages && page.next) {
    const more = await list(query, page.next);
    if (!current()) return;
    if (more.restart) return {page: more, depth: 1};
    for (const item of more.rows) {
      if (!seen.has(item.id)) {
        seen.add(item.id);
        page.rows.push(item);
      }
    }
    page.next = more.next;
    depth++;
  }
  return {page, depth};
}
