import { useEffect, useLayoutEffect, useRef, useState } from 'react'
import { createRoot } from 'react-dom/client'
import './style.css'
import fox from './fox.svg'

const embedded = location.search === '?device'
let port: MessagePort | undefined
let current: Chat | Duo | undefined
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
type Duo = {
  duo: { names: [string, string]; speaker: number; paused: boolean; joined: boolean; canJoin: boolean; preparingNext?: boolean }
  phase: Phase | 'reading'; recording: boolean; error: string
  messages: { speaker: number; text: string }[]
}
type DuoAction = Action | 'join' | 'leave' | 'pause'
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

function DuoScreen({ chat, act }: { chat: Duo; act: (action: DuoAction) => void }) {
  const { names, paused, joined, canJoin, speaker, preparingNext } = chat.duo
  const { phase, messages, error } = chat
  const log = useRef<HTMLDivElement>(null)
  const [follow, setFollow] = useState(true)
  useLayoutEffect(() => {
    const box = log.current!
    if (follow || error) box.scrollTop = box.scrollHeight
  }, [messages, follow, error])
  const status = paused ? '一時停止中' : phase === 'listening' ? (chat.recording ? '録音中' : '話せます')
    : phase === 'reading' ? '字幕でお届け' : phases[phase]
  return <main className={'scene duo ' + phase}>
    <header>キャラトーク<span>{!joined ? '聞くだけ' : preparingNext ? '次の発言後に参加' : '参加中'}</span></header>
    {names.map((name, i) => <div key={i} className={'guest guest-' + i +
      (speaker === i && !paused && phase !== 'listening' ? ' active' : '')}>
      <div className="face">{!embedded && <img src={fox} alt=""/>}</div>
      <strong>{name}</strong>
    </div>)}
    <div className="duo-state" role="status">
      {!paused && <Wave/>}<span>{status}</span>
    </div>
    <div className="history" role="log" ref={log} onScroll={event => {
      const el = event.currentTarget
      setFollow(el.scrollTop + el.clientHeight > el.scrollHeight - 28)
    }}>
      {messages.map((line, i) => <div className={'guest-' + line.speaker} key={i}>
        <b>{line.speaker < 0 ? 'あなた' : names[line.speaker]}</b><span>{line.text}</span>
      </div>)}
      {!messages.length && !error && <div className="welcome">ふたりの会話を準備しています…</div>}
      {error && <div role="alert">{error}</div>}
    </div>
    {!follow && <button className="latest" onClick={() => setFollow(true)}>↓ 最新へ</button>}
    <footer>
      <button className="interrupt" disabled={!canJoin || !!error} onClick={() => act(joined ? 'leave' : 'join')}>
        {!canJoin ? 'マイクOFF' : joined ? '聞くだけに戻る' : '参加する'}
      </button>
      {joined && !preparingNext && phase === 'speaking' && !paused &&
        <button className="skip" onClick={() => act('interrupt')}>割り込む</button>}
      <button onClick={() => act(paused ? 'resume' : 'pause')}>{paused ? '再開' : '一時停止'}</button>
      <button className="exit" onClick={() => act('exit')}>終了</button>
    </footer>
  </main>
}

function Device() {
  const [chat, setChat] = useState<Chat | Duo | undefined>(current)
  useEffect(() => {
    const refresh = () => setChat(current)
    window.addEventListener('chatstate', refresh)
    refresh()
    return () => window.removeEventListener('chatstate', refresh)
  }, [])
  if (chat && 'duo' in chat) return <DuoScreen chat={chat} act={type => send(type)}/>
  return chat && <ChatScreen chat={chat} act={type => send(type)}/>
}

function Preview() {
  const [chat, setChat] = useState<Chat | null>(demo)
  const [duo, setDuo] = useState<Duo>()
  function talk() {
    setDuo({ duo: { names: ['アオイ', 'スミレ'], speaker: 0, joined: false, paused: false, canJoin: true },
      phase: 'speaking', recording: false, error: '', messages: [
        { speaker: 1, text: '週末、ちょっと遠くへ行くならどこがいい？' },
        { speaker: 0, text: '海が見える温泉かな。波の音を聞きながら、のんびりしたいな。' },
      ] })
  }
  function control(action: DuoAction) {
    if (!duo || action === 'exit') return setDuo(undefined)
    const state = { ...duo.duo }
    if (action === 'join' || action === 'leave') state.joined = action === 'join'
    if (action === 'pause' || action === 'resume') state.paused = action === 'pause'
    setDuo({ ...duo, duo: state, phase: action === 'interrupt' ? 'listening' :
      action === 'leave' ? 'speaking' : duo.phase })
  }
  function show(phase: Phase) {
    setDuo(undefined)
    setChat({ ...demo, phase, messages: phase === 'thinking' ? demo.messages.slice(0, 1) : demo.messages,
      error: phase === 'error' ? '返信を取得できませんでした。' : '' })
  }
  return <div className="preview">
    <nav aria-label="プレビュー"><b>Echo Muse</b>プレビュー
      <button aria-pressed={!!duo} onClick={talk}>キャラトーク</button>
      {(Object.keys(phases) as Phase[]).map(p => <button key={p} aria-pressed={!duo && p === chat?.phase}
        onClick={() => show(p)}>{phases[p]}</button>)}
    </nav>
    {duo ? <DuoScreen chat={duo} act={control}/> :
      chat ? <ChatScreen chat={chat} act={action => action === 'exit' ? setChat(null) : show('listening')}/>
      : <button onClick={() => setChat(demo)}>プレビューを再開</button>}
  </div>
}
createRoot(document.getElementById('root')!).render(embedded ? <Device/> : <Preview/>)
