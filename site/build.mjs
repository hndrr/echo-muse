import { createHash } from 'node:crypto';
import { mkdirSync, readFileSync, writeFileSync, rmSync } from 'node:fs';
import { updates, promptFor, commitUrl } from './updates.mjs';
import { shareImage } from './share-image.mjs';

const origin = 'https://echo-muse.dev';
const root = new URL('./', import.meta.url);
const out = new URL('../build/site/', root);
const read = name => readFileSync(new URL(name, root), 'utf8');
const readBin = name => readFileSync(new URL(name, root));
const write = (name, data) => writeFileSync(new URL(name, out), data);
const escape = text => text.replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;').replaceAll('"', '&quot;');
const notes = updates.toSorted((a, b) => b.date.localeCompare(a.date));
const layout = read('layout.html');

// Split CSS/JS source files into named sections for per-page inlining.
function parseSections(source, marker) {
 const sections = {};
 let current = null;
 for (const line of source.split(/\r?\n/)) {
  const m = line.match(marker);
  if (m) { current = m[1]; sections[current] = []; }
  else if (current) sections[current].push(line);
 }
 return Object.fromEntries(Object.entries(sections).map(([k, v]) => [k, v.join('\n')]));
}

function minifyCss(css) {
 return css
  .replace(/\/\*[\s\S]*?\*\//g, '')
  .replace(/\r?\n/g, '')
  .replace(/\s{2,}/g, ' ')
  .replace(/\s*([{}:;,>~])\s*/g, (m, ch) => ch === ':' ? m.replace(/:\s+/g, ':') : ch)
  .replace(/;}/g, '}')
  // Restore space in media/and queries like "and(" and after ":" inside data URIs (already untouched since no spaces)
  .replace(/\band\(/g, 'and (')
  .trim();
}

function minifyJs(js) {
 return js
  .split(/\r?\n/)
  .map(line => line.trim())
  .filter(line => line && !line.startsWith('//'))
  .join('');
}

function minifyHtml(html) {
 const preserved = [];
 const masked = html.replace(/<textarea\b[^>]*>[\s\S]*?<\/textarea>/g, m => {
  preserved.push(m);
  return `__TA_${preserved.length - 1}__`;
 });
 const compact = masked
  .replace(/>\s*\r?\n\s*</g, '><')
  .replace(/^\s+/gm, '')
  .trim();
 return compact.replace(/__TA_(\d+)__/g, (_, i) => preserved[i]);
}

const cssSections = parseSections(read('style.css'), /^\/\*\s*@section\s+([\w-]+)\s*\*\/$/);
const jsSections = parseSections(read('site.js'), /^\/\/\s*@section\s+([\w-]+)$/);

const dataUri = (file, mime) => `data:${mime};base64,${readBin(file).toString('base64')}`;
const paperBg = dataUri('img/paper.webp', 'image/webp');

const symbolDefs = {
 x: '<symbol id="x" viewBox="0 0 24 24"><path fill="currentColor" stroke="none" d="M18.244 2.25h3.308l-7.227 8.26 8.502 11.24H16.17l-5.214-6.817L4.99 21.75H1.68l7.73-8.835L1.254 2.25H8.08l4.713 6.231zm-1.161 17.52h1.833L7.084 4.126H5.117z"/></symbol>',
 star: '<path id="star" d="M0-11Q1 0 9 0 0 1 0 11-1 1-9 0-1-1 0-11Z"/>',
 spark: '<symbol id="spark" viewBox="0 0 24 24"><path d="M10 4c1 6 2.2 7.3 8 8.5-5.8.9-7 2.5-8 8.5-1-6-2.2-7.6-8-8.5C7.8 11.3 9 10 10 4ZM19 2v6m-3-3h6"/></symbol>',
 arrow: '<symbol id="arrow" viewBox="0 0 24 24"><path d="m9 5 7 7-7 7"/></symbol>',
 pen: '<symbol id="pen" viewBox="0 0 24 24"><path d="m4 15 12-12a2 2 0 0 1 3 0l2 2a2 2 0 0 1 0 3L9 20l-6 1zM14 5l5 5"/></symbol>',
 out: '<symbol id="out" viewBox="0 0 24 24"><path d="M5 19 19 5M6 5h13v13"/></symbol>',
 down: '<symbol id="down" viewBox="0 0 24 24"><path d="M12 3v18m-7-7 7 7 7-7"/></symbol>',
 next: '<symbol id="next" viewBox="0 0 24 24"><path d="M2 12h19m-6-6 6 6-6 6"/></symbol>',
 chat: '<symbol id="chat" viewBox="0 0 24 24"><path d="M8 18 3 22V6a3 3 0 0 1 3-3h12a3 3 0 0 1 3 3v9a3 3 0 0 1-3 3zM8 8l3 3-3 3m5 0h3"/></symbol>',
 check: '<symbol id="check" viewBox="0 0 24 24"><path d="m4 12 5 5L20 6" stroke-width="2.5"/></symbol>',
 copy: '<symbol id="copy" viewBox="0 0 24 24"><rect x="8" y="8" width="13" height="13" rx="3"/><path d="M15 5V4a1 1 0 0 0-1-1H5a2 2 0 0 0-2 2v9a1 1 0 0 0 1 1h1"/></symbol>',
 night: '<symbol id="night" viewBox="0 0 120 120"><rect width="120" height="120" fill="#f8e8cb"/><path d="M64 21a33 33 0 1 0 31 42Q59 66 64 21Z" fill="#eeb355" stroke="#986425" stroke-width="2.6"/><path d="M36 94a17 17 0 0 1 1-34 24 24 0 0 1 45 4 15 15 0 1 1 2 30Z" fill="#fffaf0" stroke="#765334" stroke-width="2.6"/><g fill="#966226"><use href="#star" transform="translate(84 34) scale(.9)"/><use href="#star" transform="translate(96 48) scale(.45)"/></g></symbol>',
 music: '<symbol id="music" viewBox="0 0 120 120"><rect width="120" height="120" fill="#e3eddf"/><circle cx="59" cy="59" r="38" fill="#fffaf0"/><g transform="rotate(-5 60 60)" fill="#367462"><path d="M41 75V38q0-5 5-6l43-6q5-1 5 5v43a16 11 -20 1 1-6-8V47l-41 6v29a16 11 -20 1 1-6-7Z"/></g><path d="M19 45v12m8-19v26m8-18v10" stroke="#508573" stroke-width="3" stroke-linecap="round"/></symbol>',
 pairing: '<symbol id="pairing" viewBox="0 0 120 120"><rect width="120" height="120" fill="#f1e6db"/><g stroke="#865437" stroke-width="2.8" stroke-linecap="round" stroke-linejoin="round"><circle cx="48" cy="42" r="16" fill="#e2ac84"/><path d="M18 87a30 28 0 0 1 60 0q0 7-7 7H25q-7 0-7-7Z" fill="#fffaf1"/><path d="M75 41h23l-8-8m8 25H75l8 8" stroke-width="4" fill="none"/></g></symbol>',
 blocks: '<symbol id="blocks" viewBox="0 0 120 120"><rect width="120" height="120" fill="#dfe9ef"/><g stroke="#35566b" stroke-width="2.8" stroke-linecap="round" stroke-linejoin="round"><path d="M71 66v-6a3 3 0 0 1 3-3h8a3 3 0 0 1 3 3v6" fill="#8bb2c9"/><rect x="26" y="66" width="68" height="24" rx="6" fill="#8bb2c9"/><rect x="28" y="42" width="30" height="24" rx="5" fill="#fffaf0"/><rect x="62" y="28" width="30" height="24" rx="5" fill="#fffaf0"/></g><g fill="#35566b"><use href="#star" transform="translate(39 25) scale(.75)"/><use href="#star" transform="translate(51 33) scale(.4)"/></g></symbol>',
};

function buildSymbols(html) {
 const used = new Set();
 const scan = text => {
  for (const [, id] of text.matchAll(/href="#([\w-]+)"/g)) {
   if (symbolDefs[id] && !used.has(id)) {
    used.add(id);
    scan(symbolDefs[id]);
   }
  }
 };
 scan(html);
 if (!used.size) return '';
 const defs = Object.keys(symbolDefs).filter(id => used.has(id)).map(id => symbolDefs[id]).join('');
 return `<svg xmlns="http://www.w3.org/2000/svg" width="0" height="0" style="position:absolute" aria-hidden="true"><defs>${defs}</defs></svg>`;
}

// Rebuild the public directory from approved files only, excluding previous articles and drafts.
rmSync(out, { recursive: true, force: true });
mkdirSync(new URL('notes/', out), { recursive: true });
mkdirSync(new URL('assets/', out), { recursive: true });

// Emit content-hashed responsive images for immutable caching.
const hashedAssets = new Map();
function emitAsset(srcPath, baseName, ext) {
 const key = `${baseName}.${ext}`;
 if (hashedAssets.has(key)) return hashedAssets.get(key);
 const publicPath = writeAsset(readBin(srcPath), baseName, ext);
 hashedAssets.set(key, publicPath);
 return publicPath;
}

function writeAsset(buf, baseName, ext) {
 const hash = createHash('sha256').update(buf).digest('hex').slice(0, 8);
 const publicPath = `/assets/${baseName}.${hash}.${ext}`;
 write(publicPath.slice(1), buf);
 return publicPath;
}

const sceneWidths = [680, 960, 1280, 1774];
const sizes = '(max-width:760px) 165vw,min(82vw,1340px)';

function pictureTag(scene) {
 const avifSet = sceneWidths.map(w => `${emitAsset(`img/${scene}-${w}.avif`, `${scene}-${w}`, 'avif')} ${w}w`).join(',');
 const webpSet = sceneWidths.map(w => `${emitAsset(`img/${scene}-${w}.webp`, `${scene}-${w}`, 'webp')} ${w}w`).join(',');
 const fallback = emitAsset(`img/${scene}-1280.webp`, `${scene}-1280`, 'webp');
 return `<picture><source type="image/avif" srcset="${avifSet}" sizes="${sizes}"><source type="image/webp" srcset="${webpSet}" sizes="${sizes}"><img src="${fallback}" width="1774" height="887" alt="" fetchpriority="high" decoding="sync"></picture>`;
}

function expandPictures(html) {
 return html.replace(/{{picture:(\w+)}}/g, (_, scene) => pictureTag(scene));
}

// Replace {{asset:dir/name.ext}} in HTML and CSS with the content-hashed public path.
function expandAssets(text) {
 return text.replace(/{{asset:([\w-]+\/([\w-]+)\.(\w+))}}/g, (_, file, name, ext) => emitAsset(file, name, ext));
}

async function page(path, title, description, content, { cssKeys, jsKey = null, note, cta = '' }) {
 const shareUrl = 'https://x.com/intent/post?' + new URLSearchParams({ text: title, url: origin + path });
 const share = `<a class="share" href="${escape(shareUrl)}" target="_blank" rel="noopener noreferrer" aria-label="Xで共有（新しいタブで開く）">${icon('x')}で共有</a>`;
 const expanded = expandAssets(expandPictures(content)).replace('{{share}}', share);
 const rawCss = expandAssets(cssKeys.map(k => cssSections[k]).join('\n')).replaceAll('{{paperBg}}', paperBg);
 const css = minifyCss(rawCss);
 const jsKeys = ['auth', ...(jsKey ? [jsKey] : [])];
 const script = `<script>${jsKeys.map(k => minifyJs(jsSections[k])).join('')}</script>`;
 const symbols = buildSymbols(cta + expanded);
 const preview = await shareImage(path, title, note, symbolDefs);
 const image = origin + writeAsset(preview, 'share-' + (note?.id ?? (path.slice(1) || 'home')), 'jpg');
 const fields = { title: escape(title), description: escape(description), canonical: origin + path,
  type: note ? 'article' : 'website', image, css, symbols, cta, content: expanded, script };
 const navPath = path.startsWith('/notes/') ? '/notes' : path;
 const html = layout.replace(/{{(\w+)}}/g, (_, name) => fields[name])
  .replace(`class="navlink" href="${navPath}"`, `class="navlink" aria-current="${navPath === path ? 'page' : 'location'}" href="${navPath}"`);
 write(path === '/' ? 'index.html' : path.slice(1) + '.html', minifyHtml(html));
}

const icon = name => `<svg class="icon" aria-hidden="true"><use href="#${name}"/></svg>`;
function meta(n) {
 const stamp = `<time datetime="${n.date}" title="公開日時（日本時間）">${n.date.slice(0, 10).replaceAll('-', '.')} ${n.date.slice(11, 16)} JST</time>`;
 return `<div class="meta">${stamp}<span class="tag ${n.kind === '改善' ? '' : 'add'}">${n.kind}</span></div>`;
}
const thumb = n => n.picture.startsWith('#')
 ? `<svg class="thumb" aria-hidden="true" viewBox="0 0 120 120"><use href="${n.picture}"/></svg>`
 : `<img class="thumb" src="${n.picture}" alt="">`;
const entry = n => `<article class="entry" data-kind="${n.kind}">${thumb(n)}
<div class="info">${meta(n)}<h3><a class="title" href="/notes/${n.id}">${n.title}</a></h3><p>${n.summary}</p></div>
<span class="action" aria-hidden="true">${icon('spark')}記事とプロンプト${icon('arrow')}</span></article>`;

function promptBox(id, label, title, hint, destination, text) {
 return `<section class="prompt" id="${id}" tabindex="-1" aria-labelledby="${id}-title">
  <div class="bar">
   <div class="prompt-head">
    <h2 id="${id}-title">${label ? `<span class="step">${label}</span>` : icon('spark')}${title}</h2>
    <button class="edit" aria-label="プロンプトを編集" aria-describedby="${id}-title">${icon('pen')}編集</button>
   </div>
   <p class="hint">${hint}</p>
   <div class="transfer">
    <button class="action copy-btn" aria-describedby="${id}-title">
     <svg class="icon" aria-hidden="true"><use class="initial" href="#copy"/><use class="done" href="#check"/></svg>
     <span aria-live="polite">コピー</span>
    </button>
    ${icon('next')}<span class="destination">${icon('chat')}${destination}に貼り付け</span>
   </div>
   <p class="feedback" role="status"></p>
  </div>
  <textarea aria-labelledby="${id}-title" spellcheck="false">${escape(text)}</textarea>
 </section>`;
}

function updateGuide() {
 const step = (number, audience, title, destination) => `<a href="#step-${number}">
  <span class="step">STEP ${number}</span><span class="audience">${audience}</span>
  <strong>${title}</strong><span class="recipient">${destination} に依頼</span>${icon('down')}</a>`;
 return `<div class="update-guide">
   <p>今のプロジェクトをバックアップし、Echo Show のアプリを公式の最新版に入れ替えます。<br>
   <strong>カスタマイズは自動では引き継がれません。</strong>公式版を試したあと、STEP 2 で独自機能を戻します。</p>
   <div class="routes">
    ${step(1, '通信部品を初めて使う方', 'バックアップして公式版へ', 'コーディング AI')}
    ${step(2, 'カスタマイズがある方', '独自機能を戻す', '同じコーディング AI')}
    ${step(3, '通知を希望する方', '更新通知を登録する', 'Muse')}
   </div>
   <p>通信部品を導入済みで、通知だけ登録する方は STEP 3 へ。</p>
 </div>`;
}

function updateSteps(n) {
 return `${promptBox('step-1', 'STEP 1', '公式版に入れ替える',
    '今のプロジェクトを開き、Android アプリをビルドして Echo Show に接続できる AI に、バックアップと公式版のインストールを依頼します。<strong>独自機能は STEP 2 で戻すまで使えません。</strong>',
    'コーディングAI', promptFor(n))}
  <div class="device-check">
   <h3>ここで一度、実機で確認</h3>
   <p><strong>署名が違う場合はアンインストールせず、</strong>以前と同じ署名でビルドしてください。アンインストールするとペアリング情報が消え、コードのバックアップからは復元できません。</p>
   <p>公式版で<strong>接続・通話・「Hey Muse」・効果音</strong>を試してください。動かない場合はここで止め、元のフォルダーとバックアップを残してください。</p>
   <p>カスタマイズがある方は <a href="#step-2">STEP 2 へ</a>。ない方はこれで導入完了です。通知を受け取るには <a href="#step-3">STEP 3 へ</a>。</p>
  </div>
  ${promptBox('step-2', 'STEP 2', '独自機能を戻す',
    'カスタマイズがある方は、公式版の動作を確認してから STEP 1 と同じチャットに貼り付けてください。バックアップから独自の変更だけを公式版に反映し直します。',
    'コーディングAI', n.restorePrompt)}
  <p class="recheck">Echo Show でカスタマイズした機能が動くことを確認してください。確認が済むまでバックアップは保管してください。</p>
  ${promptBox('step-3', 'STEP 3', '更新通知を登録する',
    '通知を希望する方は、<a href="https://muse.ai/" target="_blank" rel="noopener">muse.ai</a> のチャットに一度貼り付けてください。以前の依頼文で登録した方も対象です。',
    'Muse', n.musePrompt)}`;
}

function article(n) {
 const refs = n.commits?.map(sha => `<a href="${commitUrl(sha)}">${sha.slice(0, 7)}</a>`).join('、');
 const prompts = n.musePrompt ? updateSteps(n) : promptBox('prompt', null, 'AI用プロンプト',
  'Echo Muse のコードを編集し、Android アプリをビルドできる PC 上の AI がおすすめです。',
  'コーディングAI', promptFor(n));
 return `<main id="detail">
 <div class="paper"><div class="wrap">
 <div class="note-nav"><a class="back" href="/notes">${icon('arrow')}更新履歴に戻る</a>{{share}}</div>
 <div class="headline">${thumb(n)}<div>${meta(n)}<h1 tabindex="-1">${n.title}</h1></div></div>
 ${n.musePrompt ? updateGuide() : `<a class="action jump" href="#prompt">${icon('spark')}AI用プロンプトを見る${icon('next')}</a>`}
 </div></div>
 <div class="columns wrap">
   <div class="content">${n.body}${refs ? `<p class="references">変更の記録（GitHub）　${refs}</p>` : ''}</div>
   <div class="prompts">${prompts}</div>
 </div></main>`;
}

const filters = [...new Set(notes.map(n => n.kind))].map(kind =>
 `<button aria-pressed="false">${escape(kind)}</button>`).join('');
const list = read('notes.html')
 .replace('{{filters}}', () => filters)
 .replace('{{entries}}', () => notes.map(entry).join(''));
await page('/', 'Echo Museとは？ | Echo Muse', 'Echo Show 5 の画面にいるアバターと声で会話できる、Meta の AI「Muse」向けの個人プロジェクトです。', read('index.html'), {
 cssKeys: ['common', 'home'],
 jsKey: 'home',
 cta: `<a class="start-link" href="#start">はじめ方${icon('down')}</a>`,
});
await page('/notes', 'Echo Muse 開発ノート', 'Echo Show 5 で AI「Muse」を使うための更新記録。記事のプロンプトをコーディング AI に渡して、気になる改善を取り込めます。', list, {
 cssKeys: ['common', 'hero', 'note-shared', 'notes'],
 jsKey: 'notes',
});
await page('/devices', '使える機種 | Echo Muse 開発ノート', 'Echo Muse の開発者が動作を確認した機種、利用者から動作報告がある機種、標準の Fire OS のまま使える可能性をまとめています。', read('devices.html'), {
 cssKeys: ['common', 'paper', 'devices'],
});
for (const [key, category, label, description, hint] of [
 ['showcase', '作例', 'SHOWCASE', 'Echo Muse のある暮らしや、自分で作った機能をXの投稿で紹介できます。', '作例の見どころ'],
 ['howto', 'HOW TO', 'HOW TO', 'Echo Muse の設定手順や、使ってみてわかったコツをXの投稿で紹介できます。', '手順やコツをひとこと'],
]) {
 const content = read('community.html').replaceAll('{{category}}', category)
  .replace('{{description}}', description).replace('{{art}}', read('img/' + key + '.svg'))
  .replace('{{label}}', label).replace('{{hint}}', hint).replaceAll('{{key}}', key);
 await page('/' + key, 'みんなの' + category + ' | Echo Muse', description, content, {
  cssKeys: ['common', 'paper', 'community'], jsKey: 'community',
 });
}
for (const n of notes) {
 await page('/notes/' + n.id, n.title + ' | Echo Muse 開発ノート', n.summary, article(n), {
  cssKeys: ['common', 'paper', 'note-shared', 'detail'],
  jsKey: 'detail', note: n,
 });
}

// The license has to accompany the fonts.
write('assets/OFL.txt', read('fonts/OFL.txt'));

// Configure immutable caching for content-hashed static assets on Cloudflare Workers Static Assets.
write('_headers', `/assets/*\n  Cache-Control: public, max-age=31536000, immutable\n`);

const feed = notes.map(n => ({
 id: n.id, url: origin + '/notes/' + n.id, date: n.date, kind: n.kind, title: n.title,
 summary: n.summary, html: n.body, commits: (n.commits ?? []).map(commitUrl)
}));
write('updates.json', JSON.stringify(feed, null, 2) + '\n');
write('rss.xml', `<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:atom="http://www.w3.org/2005/Atom">
<channel>
<title>Echo Muse 開発ノート</title>
<link>${origin}/notes</link>
<atom:link href="${origin}/rss.xml" rel="self" type="application/rss+xml"/>
<description>Echo Muse の更新記録と、コーディング AI に渡すプロンプトを掲載した記事</description>
<language>ja</language>
${feed.map(n => `<item>
<title>${escape(n.title)}</title>
<link>${n.url}</link>
<guid>${n.url}</guid>
<pubDate>${new Date(n.date).toUTCString()}</pubDate>
<category>${escape(n.kind)}</category>
<description>${escape(n.summary)}</description>
</item>`).join('\n')}
</channel>
</rss>
`);
