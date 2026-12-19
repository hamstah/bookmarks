type Route = {
  path: string; // :id is the last segment, otherwise read id from the named query field
  query?: string;
  idLength: readonly [number, number];
  embed: `/${string}{id}${string}`;
  start?: readonly string[];
  playlist?: string;
};
type Renderer = {
  title: string;
  origin: `https://${string}`;
  hosts: string[];
  strip: string[];
  routes: Route[];
};

const video = {
  idLength: [11, 11],
  embed: '/embed/{id}?playsinline=1',
  start: ['t', 'start', 'time_continue'],
  playlist: 'list',
} as const;
const youtube = {
  title: 'YouTube player', origin: 'https://www.youtube-nocookie.com' as const, strip: ['si'],
};
const renderers: Renderer[] = [{
  ...youtube,
  hosts: ['youtube.com', 'www.youtube.com', 'm.youtube.com', 'music.youtube.com',
    'youtube-nocookie.com', 'www.youtube-nocookie.com'],
  routes: [
    {path: '/watch', query: 'v', ...video},
    ...['shorts', 'live', 'embed', 'v'].map(name => ({path: `/${name}/:id`, ...video})),
    {path: '/playlist', query: 'list', idLength: [2, 128], embed: '/embed/videoseries?list={id}&playsinline=1'},
  ],
}, {
  ...youtube, hosts: ['youtu.be', 'www.youtu.be'], routes: [{path: '/:id', ...video}],
}];

export default {
  renderers,
  strip: [
    'fbclid', 'gclid', 'dclid', 'gclsrc', 'gbraid', 'wbraid', 'msclkid', 'twclid', 'ttclid',
    'yclid', 'srsltid', 'igshid', 'igsh', 'mc_cid', 'mc_eid', 'mkt_tok', '_hsenc', '_hsmi',
    '_ga', '_gl', 'vero_id', 'oly_anon_id', 'oly_enc_id', 'li_fat_id', 'epik', 'rb_clickid',
  ],
};
