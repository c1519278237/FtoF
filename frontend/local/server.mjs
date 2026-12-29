import {createServer} from 'node:http'
import {fileURLToPath} from 'node:url'
import {roles, turn, InterviewError} from './interview.mjs'

const host = '127.0.0.1:18714'
const origin = 'http://' + host

export function makeServer(assets, respond = turn) {
  let busy = false
  return createServer(async (req, res) => {
    res.setHeader('Content-Security-Policy', "default-src 'self'; connect-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'none'")
    res.setHeader('Cache-Control', 'no-store')
    res.setHeader('X-Content-Type-Options', 'nosniff')
    const json = (status, data) => {
      res.writeHead(status, {'Content-Type': 'application/json; charset=utf-8'})
      res.end(JSON.stringify(data))
    }
    if (req.headers.host !== host || (req.headers.origin && req.headers.origin !== origin)) {
      return json(403, {error:'仅允许本机页面访问'})
    }
    if (req.method === 'GET') {
      if (req.url === '/roles') return json(200, roles)
      const item = assets.get(req.url)
      if (!item) return json(404, {})
      res.writeHead(200, {'Content-Type':item[0] + '; charset=utf-8'})
      return res.end(item[1])
    }
    if (req.method !== 'POST' || req.url !== '/turn') return json(404, {})
    if (req.headers.origin !== origin || req.headers['content-type'] !== 'application/json') {
      return json(403, {error:'请求来源不符'})
    }
    try {
      let payload = ''
      req.setEncoding('utf8')
      for await (const chunk of req) {
        payload += chunk
        if (payload.length > 18000) return json(413,{error:'内容过长'})
      }
      if (busy) return json(429, {error:'上一个问题还在处理中'})
      busy = true
      try { json(200, await respond(JSON.parse(payload))) }
      finally { busy = false }
    } catch (error) {
      if (error instanceof InterviewError) return json(error.status,{error:error.message})
      json(400, {error:'请求无效，请检查输入'})
    }
  })
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const {build} = await import('vite')
  const result = await build({
    root: fileURLToPath(new URL('.', import.meta.url)), configFile:false, envFile:false,
    publicDir:false, css:{postcss:{plugins:[]}}, esbuild:{jsx:'automatic'},
    build:{write:false, modulePreload:false, minify:true},
  })
  const assets = new Map()
  for (const item of result.output) {
    const type = item.fileName === 'index.html' ? 'text/html' :
      item.fileName.endsWith('.css') ? 'text/css' : 'text/javascript'
    assets.set(type === 'text/html' ? '/' : '/' + item.fileName,
      [type, item.type === 'chunk' ? item.code : item.source])
  }
  makeServer(assets).listen(18714, '127.0.0.1', () => console.log('FtoF ' + origin))
}
