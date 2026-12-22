import { createCanvas, GlobalFonts, loadImage, Path2D } from '@napi-rs/canvas';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';

const font = import.meta.resolve('@expo-google-fonts/noto-sans-jp/700Bold/NotoSansJP_700Bold.ttf');
GlobalFonts.registerFromPath(fileURLToPath(font), 'Card');
const asset = name => readFileSync(new URL('./img/' + name, import.meta.url));
const green = '#186357';

function headline(ctx, title) {
 // Keep particles and punctuation with the preceding phrase.
 const phrases = title.split(/(?<=[、をとはがで]|たら)/u);
 for (let size = 70; size >= 32; size -= 2) {
  ctx.font = size + 'px Card';
  const lines = [''];
  for (const phrase of phrases) {
   if (lines.at(-1) && ctx.measureText(lines.at(-1) + phrase).width > 710) lines.push('');
   for (const char of phrase) {
    if (ctx.measureText(lines.at(-1) + char).width > 710) lines.push('');
    lines[lines.length - 1] += char;
   }
  }
  if (lines.length > 3) continue;
  lines.forEach((line, i) => ctx.fillText(line, 72, 310 + (i - (lines.length - 1) / 2) * size * 1.4));
  return;
 }
 throw new Error('Share image title is too long: ' + title);
}

export async function shareImage(path, title, note, symbols) {
 const canvas = createCanvas(1200, 630);
 const ctx = canvas.getContext('2d');
 ctx.fillStyle = '#fffbf2';
 ctx.fillRect(0, 0, 1200, 630);
 if (note) {
  const art = note.picture.startsWith('#')
   ? Buffer.from(`<svg xmlns="http://www.w3.org/2000/svg" width="320" height="320" viewBox="0 0 120 120">
     <defs>${symbols.star}${symbols[note.picture.slice(1)]}</defs><use href="${note.picture}" width="120" height="120"/></svg>`)
   : note.picture;
  ctx.save();
  ctx.beginPath();
  ctx.arc(970, 315, 160, 0, Math.PI * 2);
  ctx.clip();
  ctx.drawImage(await loadImage(art), 810, 155, 320, 320);
  ctx.restore();
 } else if (path === '/showcase' || path === '/howto') {
  const svg = asset(path.slice(1) + '.svg').toString().replace('<svg ', '<svg xmlns="http://www.w3.org/2000/svg" width="540" height="285" ');
  ctx.drawImage(await loadImage(Buffer.from(svg)), 610, 173);
 } else {
  ctx.drawImage(await loadImage(asset('morning-1280.webp')), -30, 0, 1260, 630);
  const fade = ctx.createLinearGradient(0, 0, 620, 0);
  fade.addColorStop(0, '#fffbf2');
  fade.addColorStop(0.65, '#fffbf2e6');
  fade.addColorStop(1, '#fffbf200');
  ctx.fillStyle = fade;
  ctx.fillRect(0, 0, 620, 630);
 }

 ctx.textBaseline = 'middle';
 ctx.strokeStyle = ctx.fillStyle = green;
 ctx.lineCap = 'round';
 const y = note ? 104 : 240;
 ctx.save();
 ctx.translate(74, y - 23);
 ctx.scale(1.35, 1.35);
 ctx.lineWidth = 4.3;
 ctx.stroke(new Path2D('M3 14v6m7.5-12v18M18 3v28m7.5-22v16M33 14v6'));
 ctx.restore();
 ctx.font = '38px Card';
 ctx.fillText('Echo Muse', 140, y);
 if (note) {
  ctx.font = '30px Card';
  ctx.fillText('開発ノート', 376, y);
  ctx.fillText(note.date.slice(0, 10).replaceAll('-', '.') + '　/　' + note.kind, 74, 521);
  ctx.fillStyle = '#1f302d';
  headline(ctx, note.title);
 } else {
  ctx.fillStyle = '#1f302d';
  const lines = path === '/' ? ['Museと暮らす、', 'Museを育てる'] : [path === '/notes' ? '開発ノート' : title.split(' | ')[0]];
  ctx.font = (path === '/' ? 64 : 80) + 'px Card';
  lines.forEach((line, i) => ctx.fillText(line, 72, (path === '/' ? 340 : 354) + i * 92, 495));
 }
 return canvas.toBuffer('image/jpeg', 92);
}
