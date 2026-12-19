// Ordered fallbacks: read the first matching element's text (or attribute),
// the normalized document title, or the first N decoded URL path segments.
type Field = ({ selector: string; attribute?: string } | { documentTitle: true } | { pathSegments: number })[]
type Metadata = { title: Field; description: Field; author: Field }
type Site = Partial<Metadata> & {
  host: string
  pathDepth?: number
  root: string
  remove?: string
  extractor: string
}
type Extraction = Metadata & {
  extractor: string
  base: Field
  canonical: Field
  remove: string
  fallback: { hidden: string; exclude: string; thinChars: number; minGain: number }
  roots: string[]
  links: string
  leadImages: { url: Field; alt: Field }[]
  images: string
  imageSources: string[]
  minImagePixels: number
  sites: Site[]
}

const meta = (key: string) => ({ selector: `meta[property=${key}],meta[name=${key}]`, attribute: 'content' })
const hidden = '[hidden],[aria-hidden=true]'
const exclude = 'style,noscript,svg,iframe,canvas,template,nav,aside,footer,form,button,menu,dialog,' +
  '[role=navigation],[role=banner],[role=menu],[role=menubar],[role=dialog],[role=alertdialog],' +
  '.menu,.ad,.ads,.advertisement,.comments,#comments,.comment,.social-share,.related-posts,.cookie-banner'

export default {
  extractor: 'web-v1',
  title: [meta('og:title'), meta('twitter:title'), { documentTitle: true }, { selector: 'h1' }],
  description: [meta('og:description'), meta('description'), meta('twitter:description')],
  author: [meta('author'), meta('article:author'), { selector: '[rel=author],.byline,[itemprop=author]' }],
  base: [{ selector: 'base[href]', attribute: 'href' }],
  canonical: [{ selector: 'link[rel=canonical]', attribute: 'href' }, meta('og:url')],
  // Keep the full removal selector for APKs that don't understand fallback.
  remove: `script,${exclude},${hidden}`,
  fallback: { hidden, exclude, thinChars: 300, minGain: 200 },
  roots: ['article', 'main,[role=main]'],
  links: 'a[href]',
  leadImages: [
    { url: [meta('og:image'), meta('og:image:url')], alt: [meta('og:image:alt')] },
    { url: [meta('twitter:image')], alt: [meta('twitter:image:alt')] },
  ],
  images: 'img[src],img[data-src]',
  imageSources: ['data-src', 'src'],
  minImagePixels: 32,

  // First exact host + optional nonblank path depth + body selector wins.
  // Site metadata reads the full page before isolating the root. Missing fields
  // use the generic rules; removal applies in addition to the generic selector.
  sites: [
    {
      host: 'github.com',
      pathDepth: 2,
      root: '#readme article,article.markdown-body',
      title: [{ pathSegments: 2 }],
      author: [{ pathSegments: 1 }],
      extractor: 'github-readme-v1',
    },
  ],
} satisfies Extraction
