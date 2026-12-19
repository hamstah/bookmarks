// The bridge must also work on installed APKs that accept partial file maps.
// This same list is packaged with the APK for native and headless launches.
const requiredAssets = [
  'capture.js', 'extraction.json', 'links.json', 'prompts.json',
  'web/index.html', 'web/app.css', 'web/app.js', 'web/favicon.svg', 'web/mono.ttf', 'web/sans.ttf', 'web/bold.ttf',
];

function runtimePaths(keys, localAssets) {
  const paths = {};
  for (const name of requiredAssets) {
    const key = keys?.[name];
    const uri = typeof key === 'string' && key && localAssets?.[key];
    if (typeof uri !== 'string' || !uri.startsWith('file:/')) return '';
    paths[name] = uri;
  }
  return JSON.stringify(paths);
}

module.exports = {requiredAssets, runtimePaths};
