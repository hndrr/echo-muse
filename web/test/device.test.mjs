import test from 'node:test'
import assert from 'node:assert/strict'
import { deviceHtml } from '../server/device.mjs'

test('Android UI embeds its background, scripts and styles for offline rendering', async () => {
  const html = await deviceHtml()
  assert.match(html, /data:image\/webp;base64,/)
  assert.match(html, /uiReady/)
  assert.match(html, /音声メモで聞き取り中/)
  for (const label of ['ふたりトーク', '聞くだけ', '参加する', '割り込む', '一時停止', '再開']) {
    assert.ok(html.includes(label))
  }
  assert.doesNotMatch(html, /<script[^>]*src=|<link[^>]*href=|\/lake\.webp|:5173/)
})
