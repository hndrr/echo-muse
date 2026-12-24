// Package the device page and its runtime licenses.
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { deviceHtml } from './device.mjs'

const output = 'dist/android/chat'
const html = await deviceHtml()
const licenses = ['react', 'react-dom', 'scheduler'].map(name =>
  readFileSync('node_modules/' + name + '/LICENSE', 'utf8'))
mkdirSync(output, { recursive: true })
writeFileSync(output + '/device.html', html)
writeFileSync(output + '/react-license.txt', [...new Set(licenses)].join('\n'))
