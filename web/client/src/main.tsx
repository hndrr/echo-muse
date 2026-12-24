import { useEffect, useLayoutEffect, useRef, useState } from 'react'
import { createRoot } from 'react-dom/client'
import './style.css'
import fox from './fox.svg'

const embedded = location.search === '?device'
let port: MessagePort | undefined
let current: Chat | undefined
function send(type: string, values = {}) {
  port?.postMessage(JSON.stringify({ type, ...values }))
}
if (embedded) window.addEventListener('message', event => {
  if (event.data !== 'connect' || event.ports.length !== 1) return
  port?.close()
  port = event.ports[0]
  port.onmessage = ({ data }) => {
    current = JSON.parse(data)
    window.dispatchEvent(new Event('chatstate'))
  }
  send('uiReady')
})
const phases = {
  listening: '音声メモで聞き取り中', thinking: '考えています', speaking: '話しています', error: '一時停止中',
}
type Phase = keyof typeof phases
type Line = { role: 'user' | 'muse'; text: string }
type Chat = {
  name: string; phase: Phase; messages: Line[]; error?: string; sideChat?: boolean
  recording?: boolean
}
type Action = 'exit' | 'interrupt' | 'resume'
const demo: Chat = {
  name: 'Muse', phase: 'speaking',
  messages: [
    { role: 'user', text: '今夜はどんな星が見える？' },
    { role: 'muse', text: '今夜は冬の大三角が見ごろだよ。南の空にひときわ明るく輝く、シリウスを探してみてね。' },
  ],
}

function Wave() {
  return <svg aria-hidden="true" width="30" height="30" viewBox="0 0 30 30">
    {[8, 18, 26, 14, 7].map((height, i) => <rect key={i} x={1 + 6*i} y={15-height/2}
      width="3.6" height={height} rx="2" fill="currentColor"/>)}
  </svg>
}
function ChatScreen({ chat, act }: { chat: Chat; act: (action: Action) => void }) {
  const log = useRef<HTMLDivElement>(null)
  const portrait = useRef<HTMLDivElement>(null)
  const [follow, setFollow] = useState(true)
  const { name, phase, messages, error } = chat

  useLayoutEffect(() => {
    const box = portrait.current!
    function report() {
      const { x, y, width } = box.getBoundingClientRect()
      const ratio = 960 / innerWidth
      if (embedded) send('avatar', { x: Math.round(x*ratio), y: Math.round(y*ratio),
        size: Math.round(width*ratio) })
    }
    report()
    const observer = new ResizeObserver(report)
    observer.observe(box)
    window.addEventListener('resize', report)
    return () => { observer.disconnect(); window.removeEventListener('resize', report) }
  }, [])
  useLayoutEffect(() => {
    if (follow) log.current!.scrollTop = log.current!.scrollHeight
  }, [messages, phase, follow])

  return <main className={'scene ' + phase}>
    <section className="character">
      <div className="portrait" ref={portrait}>
        {embedded ? <Wave/> : <img src={fox} alt="プレビュー用アバター"/>}
      </div>
      <div className="status" role="status"><Wave/>{phase === 'listening' && chat.recording
        ? '音声メモを録音中'
        : phases[phase]}</div>
    </section>
    <section className="conversation">
      <header><strong>{name}</strong><span>{chat.sideChat ? 'サイドチャット' : 'メインチャット'} · VM の irodori</span></header>
      <div ref={log} role="log" className="history" onScroll={event => {
        const el = event.currentTarget
        setFollow(el.scrollTop + el.clientHeight > el.scrollHeight - 28)
      }}>
        {messages.map((line, i) => <div className={line.role} key={i}>{line.text}</div>)}
        {phase === 'listening' && !messages.length &&
          <div className="welcome">話し終わると Muse に音声メモを送ります。</div>}
        {phase === 'thinking' && <div className="dots"><i/><i/><i/></div>}
        {error && <div role="alert">{error}</div>}
      </div>
      {!follow && <button className="latest" onClick={() => setFollow(true)}>↓ 最新へ</button>}
      <footer>
        {phase === 'speaking' && <button className="interrupt" onClick={() => act('interrupt')}>
          <svg width="24" height="24" viewBox="0 0 24 24"><rect x="4" y="4" width="16" height="16" rx="4" fill="currentColor"/></svg>割り込む
        </button>}
        {phase === 'error' && <button className="interrupt" onClick={() => act('resume')}>聞き取り再開</button>}
        <button className="exit" onClick={() => act('exit')}>
          <svg width="28" height="28" viewBox="0 0 28 28"><path fill="currentColor" d="M2 18q-2-2 0-5 12-11 24 0 2 3 0 5l-4 2q-2 1-3-1l-1-4a13 13 0 0 0-8 0l-1 4q-1 2-3 1Z"/></svg>終了
        </button>
      </footer>
    </section>
  </main>
}

function Device() {
  const [chat, setChat] = useState<Chat | undefined>(current)
  useEffect(() => {
    const refresh = () => setChat(current)
    window.addEventListener('chatstate', refresh)
    refresh()
    return () => window.removeEventListener('chatstate', refresh)
  }, [])
  return chat && <ChatScreen chat={chat} act={type => send(type)}/>
}

function Preview() {
  const [chat, setChat] = useState<Chat | null>(demo)
  function show(phase: Phase) {
    setChat({ ...demo, phase, messages: phase === 'thinking' ? demo.messages.slice(0, 1) : demo.messages,
      error: phase === 'error' ? '返信を取得できませんでした。' : '' })
  }
  return <div className="preview">
    <nav aria-label="プレビュー"><b>Echo Muse</b>プレビュー
      {(Object.keys(phases) as Phase[]).map(p => <button key={p} aria-pressed={p === chat?.phase}
        onClick={() => show(p)}>{phases[p]}</button>)}
    </nav>
    {chat ? <ChatScreen chat={chat} act={action => action === 'exit' ? setChat(null) : show('listening')}/>
      : <button onClick={() => setChat(demo)}>プレビューを再開</button>}
  </div>
}
createRoot(document.getElementById('root')!).render(embedded ? <Device/> : <Preview/>)
