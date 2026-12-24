import { build } from 'esbuild'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'

// Use one HTML response on Android. The Android 11 test WebView stalled while
// loading Vite's development module graph. Desktop browsers keep React Fast Refresh.
export async function deviceHtml() {
  const { outputFiles } = await build({
    entryPoints: ['client/src/main.tsx'], bundle: true, format: 'iife', charset: 'utf8',
    jsx: 'automatic', minify: true, target: 'chrome90', write: false, outdir: 'dist',
    loader: { '.svg': 'dataurl', '.webp': 'dataurl', '.png': 'dataurl', '.jpg': 'dataurl' },
    plugins: [{
      name: 'device-background',
      setup(builder) {
        builder.onResolve({ filter: /^\/lake\.webp$/ }, () => ({
          path: resolve('../app/src/main/res/drawable-nodpi/lake.webp'),
        }))
      },
    }],
  })
  const code = ext => outputFiles.find(f => f.path.endsWith(ext))?.text ?? ''
  return readFileSync('client/index.html', 'utf8')
    .replace('</head>', () => '<style>' + code('.css') + '</style></head>')
    .replace('<script type="module" src="/src/main.tsx"></script>', () => '<script>' + code('.js') + '</script>')
}
