import {useEffect, useState} from 'react'
import {createRoot} from 'react-dom/client'
import {ArrowRight, Check, CircleDot, LockKeyhole, MessageSquareText, RotateCcw} from 'lucide-react'
import {getSkillIcon} from '../src/utils/skillIcons'
import type {InterviewQuestion} from '../src/types/interview'
import './interview.css'

type Role = {id:string; name:string; label:string}
type Review = Pick<InterviewQuestion, 'question' | 'userAnswer' | 'feedback'>
const sample = '我在一次虚构的图书馆项目中实现了检索问答。系统把借阅规则按章节拆分，使用向量检索和 BM25 找到相关条款，再交给模型回答。'

function Practice() {
  const [roles, setRoles] = useState<Role[]>([])
  const [selected, select] = useState('ai-agent-dev')
  const [context, setContext] = useState('')
  const [history, setHistory] = useState<Review[]>([])
  const [question, setQuestion] = useState('')
  const [answer, setAnswer] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const role = roles.find(item => item.id === selected)
  const done = history.length === 3
  const started = done || !!question
  useEffect(() => {
    fetch('/roles').then(r => r.json()).then(setRoles).catch(() => setError('读取岗位失败，请刷新'))
  }, [])

  function reset() {
    if (!done && !confirm('退出后会清除本轮回答，确认重新选岗？')) return
    setHistory([])
    setContext('')
    setQuestion('')
    setAnswer('')
    setError('')
  }

  async function submit() {
    if (busy || done || (started && !answer.trim())) return
    setBusy(true)
    setError('')
    try {
      const rows = history.map(row => ({question:row.question, answer:row.userAnswer}))
      if (started) rows.push({question, answer:answer.trim()})
      const response = await fetch('/turn', {
        method:'POST', headers:{'Content-Type':'application/json'},
        body:JSON.stringify({role:selected, context, history:rows}),
      })
      const data = await response.json()
      if (!response.ok) throw Error(data.error || '请求失败')
      if (started) {
        setHistory([...history, {question, userAnswer:answer.trim(), feedback:data.feedback}])
      }
      setQuestion(data.question)
      setAnswer('')
      window.scrollTo(0,0)
    } catch (err) {
      setError(err instanceof TypeError ? '面试服务连接中断，请检查本机服务' :
        err instanceof Error ? err.message : '请求失败，请重试')
    } finally {
      setBusy(false)
    }
  }

  function review(row:Review, i:number) {
    return <article key={i} className="review">
      <h3>第 {i+1} 题 · {row.question}</h3>
      <p>{row.userAnswer}</p>
      <div className="feedback"><b>逐题反馈</b>{row.feedback}</div>
    </article>
  }

  return <>
    <header><div><strong><MessageSquareText/>FtoF</strong><span>模拟面试</span>
      <small><LockKeyhole size={14}/>仅本机 · 文字模式</small></div></header>
    <main>
      <aside>
        <span className="tag">面试岗位</span>
        <div className="roles">{roles.map(item=>{
          const Icon = getSkillIcon(item.id) || CircleDot
          return <button key={item.id} onClick={()=>select(item.id)}
            aria-pressed={selected === item.id} disabled={busy || started}>
            <Icon size={23}/><span>{item.name}<small>{item.label}</small></span>
            {selected===item.id && <Check size={17}/>}
          </button>
        })}</div>
        <small>使用项目岗位题库与面试规则。仅访问本机模型，刷新后清空记录。</small>
      </aside>
      <section>
        <div className="top"><span className="tag">{role?.name}　/　{role?.label}</span>
          {started && <button id="reset" onClick={reset} disabled={busy}><RotateCcw size={15}/>重新选岗</button>}
        </div>
        <h1>{done?'本轮练习已完成':started? (history.length?'面试官追问':'面试官提问'):'从一段项目经历开始'}</h1>
        <div className="progress" aria-label={history.length+' 题已完成'}>
          {['项目经验','技术追问','边界与取舍'].map((label,i)=>
            <div key={label} className={i<history.length?'past':i===history.length?'active':''}>
              {i<history.length?'✓':'0'+(i+1)}　{label}
            </div>)}
        </div>
        {done ? <><p>以下是本机模型基于本次回答给出的练习建议，供复盘参考。</p>
          {history.map(review)}</> :
        <form onSubmit={e=>{e.preventDefault(); void submit()}}>
          {started ? <>
            {history.length>0 && <div className="feedback" aria-live="polite">
              <b>第 {history.length} 题反馈</b>{history[history.length-1].feedback}
            </div>}
            <h2 id="question">{question}</h2>
            <textarea aria-label="你的回答" value={answer} onChange={e=>setAnswer(e.target.value)}
              maxLength={1200} disabled={busy} placeholder="写下你的做法、理由和验证方式…" />
          </> : <>
            <p>选择岗位后，面试官会结合你的经历提出三道问题。每次作答后可以查看反馈。</p>
            <div className="entry"><label htmlFor="context">项目经历（可选）</label>
              <button type="button" id="sample" disabled={busy} onClick={()=>{select('ai-agent-dev');setContext(sample)}}>载入 AI 示例</button></div>
            <textarea id="context" value={context} onChange={e=>setContext(e.target.value)}
              disabled={busy} maxLength={500} placeholder="简述你负责的模块、挑战和技术选择。请勿填写个人隐私或保密资料。" />
          </>}
          {error && <p role="alert">{error}</p>}
          <footer>
            <small role="status">{busy?'本机模型思考中…':started?answer.length+' / 1200 字':context.length+' / 500 字'}</small>
            <button className="primary" disabled={busy || !role || (started && !answer.trim())}>
              {!started?'开始面试':history.length===2?'提交并复盘':'提交回答'}<ArrowRight size={18}/>
            </button>
          </footer>
          {history.length>0 && <details><summary>查看此前问答（{history.length}）</summary>
            {history.map(review)}</details>}
        </form>}
      </section>
    </main>
  </>
}
createRoot(document.getElementById('root')!).render(<Practice/>)
