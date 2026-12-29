import test from 'node:test'
import assert from 'node:assert/strict'
import {once} from 'node:events'
import {request} from 'node:http'
import {roles, turn} from './interview.mjs'
import {makeServer} from './server.mjs'

const input = {role:'ai-agent-dev', context:'虚构图书馆问答练习', history:[]}
const first = {question:'如何检验召回？',answer:'标注规则，比较 Recall@5'}

test('four presets come from the existing skill metadata and reading lists', async () => {
  assert.equal(roles.length, 4)
  for (const role of roles) {
    const opening = await turn({...input,role:role.id}, async messages => {
      assert.equal(messages[0].role, 'system')
      assert.ok(messages[0].content.includes(role.label))
      assert.equal(messages[1].role, 'user')
      return '你会如何验证？'
    })
    assert.equal(opening.question, '你会如何验证？')
  }
})

test('feedback sees the candidate answer and the third turn closes', async () => {
  const result = await turn({...input,history:[first]}, async messages=>{
    assert.deepEqual(JSON.parse(messages[1].content).current, first)
    return '反馈：有指标，还要说明样本。\n追问：如何标注规则？'
  })
  assert.equal(result.question, '如何标注规则？')
  assert.match(result.feedback, /指标/)
  const finish = await turn({...input,history:[first,first,first]}, async ()=>'反馈：给出标注分歧处理方式。')
  assert.equal(finish.done,true)
  assert.equal(finish.question,'')
})

test('invalid inputs never invoke the model', async () => {
  let count = 0
  for (const value of [null,{...input,role:'../../other'}, {...input,context:'字'.repeat(501)},
    {...input,history:[null]}, {...input,history:[{...first,answer:' '}]},
    {...input,history:Array(4).fill(first)}]) {
    await assert.rejects(turn(value, async ()=>{count++}), {status:400})
  }
  assert.equal(count,0)
})

test('malformed and duplicate outputs retry once, without fabricated feedback', async () => {
  let count = 0
  await assert.rejects(turn({...input,history:[first]}, async ()=>{
    count++
    return count === 1 ? '格式错误' : '反馈：有指标\n追问：' + first.question
  }),{status:502})
  assert.equal(count,2)
  await assert.rejects(turn(input, async ()=>{throw new Error('offline')}), {status:503})
})

test('local HTTP rejects cross-origin, missing origin and invalid Host before forwarding', async t => {
  let forwarded = 0
  const server = makeServer(new Map(), async ()=>{forwarded++;return {ok:true}})
  server.listen(0,'127.0.0.1')
  await once(server,'listening')
  t.after(()=>server.close())
  const host = '127.0.0.1:18714'
  const post = extra=>new Promise((resolve,reject)=>{
    const req = request({host:'127.0.0.1',port:server.address().port,path:'/turn',method:'POST',
      headers:{Host:host,'Content-Type':'application/json',...extra}}, res=>{
      res.resume()
      resolve(res.statusCode)
    })
    req.on('error',reject)
    req.end(JSON.stringify(input))
  })
  assert.equal(await post({Origin:'https://invalid.example'}),403)
  assert.equal(await post({}),403)
  assert.equal(await post({Host:'invalid.example', Origin:'http://' + host}),403)
  assert.equal(await post({Origin:'http://' + host}),200)
  assert.equal(forwarded,1)
})

test('last feedback omits earlier answers and rejects a leaked next question', async () => {
  const current = {question:'如何确定参数？', answer:'在单独的验证集上比较。'}
  let attempts = 0
  const value = await turn({...input, history:[first,first,current]}, async messages => {
    assert.deepEqual(JSON.parse(messages[1].content), current)
    attempts++
    return attempts === 1 ? '问题：还可以怎么做？' : '建议给出分组评估的细节。'
  })
  assert.equal(attempts, 2)
  assert.equal(value.feedback,'建议给出分组评估的细节。')
  assert.equal(value.done,true)
})
