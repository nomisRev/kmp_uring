// Node's http, https and http2 modules, and fetch, against the server: HTTP/1.1 and h2c, and both over TLS. One line a
// check, "ok" or "FAIL"; it exits with 1 after a failure. Run by interop.sh in the Node image.
import http from 'node:http'
import https from 'node:https'
import http2 from 'node:http2'
import { randomBytes } from 'node:crypto'

let failed = false
const check = (name, ok, detail) => {
  if (ok) console.log(`ok   node ${name}`)
  else {
    failed = true
    console.log(`FAIL node ${name}: ${detail}`)
  }
}
const show = (r) => r.error ? String(r.error) : `${r.status} ${JSON.stringify(r.body.subarray(0, 40).toString())}`

const large = Buffer.from(Array.from({ length: 1 << 19 }, (_, i) => String(i).padStart(8, '0') + '\n').join(''))
const body = randomBytes(1 << 20)
const tls = { rejectUnauthorized: false }

// One request over HTTP/1.1 with [agent]: the body written whole, or in two writes without a length, or after the
// server's 100 Continue.
function h1(module, agent, method, url, payload, { chunked = false, expect = false } = {}) {
  return new Promise((resolve) => {
    const headers = {}
    if (payload && !chunked) headers['content-length'] = payload.length
    if (expect) headers.expect = '100-continue'
    const req = module.request(url, { method, agent, headers, ...tls }, (res) => {
      const parts = []
      res.on('data', (d) => parts.push(d))
      res.on('end', () => resolve({ status: res.statusCode, body: Buffer.concat(parts), trailers: res.trailers, reused: req.reusedSocket }))
      res.on('error', (error) => resolve({ error }))
    })
    req.on('error', (error) => resolve({ error }))
    if (!payload) return req.end()
    const send = () => {
      if (chunked) {
        req.write(payload.subarray(0, payload.length >> 1))
        req.end(payload.subarray(payload.length >> 1))
      } else req.end(payload)
    }
    if (expect) req.on('continue', send)
    else send()
  })
}

function h2(session, method, path, payload) {
  return new Promise((resolve) => {
    const req = session.request({ ':method': method, ':path': path })
    let status = 0
    let trailers = {}
    const parts = []
    req.on('response', (headers) => { status = headers[':status'] })
    req.on('trailers', (t) => { trailers = t })
    req.on('data', (d) => parts.push(d))
    req.on('end', () => resolve({ status, body: Buffer.concat(parts), trailers }))
    req.on('error', (error) => resolve({ error }))
    req.end(payload)
  })
}

const same = (r, want) => !r.error && r.status === 200 && r.body.equals(Buffer.from(want))

for (const [name, module, base] of [['HTTP/1.1', http, 'http://uring:8080'], ['HTTP/1.1 over TLS', https, 'https://uring:8443']]) {
  const agent = new module.Agent({ keepAlive: true, maxSockets: 50 })
  let r = await h1(module, agent, 'GET', `${base}/plaintext`)
  check(`${name} GET`, same(r, 'Hello, World!'), show(r))
  r = await h1(module, agent, 'HEAD', `${base}/plaintext`)
  check(`${name} HEAD`, same(r, ''), show(r))
  r = await h1(module, agent, 'POST', `${base}/echo`, body)
  check(`${name} upload`, same(r, body), show(r))
  r = await h1(module, agent, 'POST', `${base}/echo`, body, { chunked: true })
  check(`${name} chunked upload`, same(r, body), show(r))
  r = await h1(module, agent, 'POST', `${base}/echo`, body, { expect: true })
  check(`${name} 100-continue`, same(r, body), show(r))
  r = await h1(module, agent, 'POST', `${base}/echo`, Buffer.alloc(2 << 20))
  check(`${name} too large`, !r.error && r.status === 413, show(r))
  r = await h1(module, agent, 'GET', `${base}/stream`)
  check(`${name} streamed`, same(r, 'part\npart\npart\n') && r.trailers['x-parts'] === '3', `${show(r)}, trailers ${JSON.stringify(r.trailers)}`)
  r = await h1(module, agent, 'GET', `${base}/large`)
  check(`${name} large`, same(r, large), show(r))
  // Twice 50 at once: the second 50 on the connections the first left.
  await Promise.all(Array.from({ length: 50 }, () => h1(module, agent, 'GET', `${base}/sleep`)))
  const second = await Promise.all(Array.from({ length: 50 }, () => h1(module, agent, 'GET', `${base}/sleep`)))
  check(`${name} 50 at once, twice`, second.every((r) => same(r, 'slept') && r.reused), second.filter((r) => !r.reused).length + ' not reused')
  agent.destroy()
}

for (const [name, base] of [['h2c', 'http://uring:8080'], ['HTTP/2 over TLS', 'https://uring:8443']]) {
  const session = http2.connect(base, tls)
  session.on('error', (e) => check(`${name} session`, false, String(e)))
  let r = await h2(session, 'GET', '/plaintext')
  check(`${name} GET`, same(r, 'Hello, World!'), show(r))
  r = await h2(session, 'HEAD', '/plaintext')
  check(`${name} HEAD`, same(r, ''), show(r))
  r = await h2(session, 'POST', '/echo', body)
  check(`${name} upload`, same(r, body), show(r))
  r = await h2(session, 'POST', '/echo', Buffer.alloc(2 << 20))
  check(`${name} too large`, !r.error && r.status === 413, show(r))
  r = await h2(session, 'GET', '/stream')
  check(`${name} streamed`, same(r, 'part\npart\npart\n') && r.trailers['x-parts'] === '3', `${show(r)}, trailers ${JSON.stringify(r.trailers)}`)
  r = await h2(session, 'GET', '/large')
  check(`${name} large`, same(r, large), show(r))
  const all = await Promise.all(Array.from({ length: 100 }, () => h2(session, 'GET', '/sleep')))
  check(`${name} 100 streams at once`, all.every((r) => same(r, 'slept')), all.filter((r) => !same(r, 'slept')).map(show).slice(0, 3).join('; '))
  session.close()
}

// fetch, which undici answers over HTTP/1.1.
for (const base of ['http://uring:8080', 'https://uring:8443']) {
  try {
    const get = await fetch(`${base}/plaintext`)
    check(`fetch ${base} GET`, get.status === 200 && await get.text() === 'Hello, World!', get.status)
    const post = await fetch(`${base}/echo`, { method: 'POST', body })
    check(`fetch ${base} upload`, post.status === 200 && Buffer.from(await post.arrayBuffer()).equals(body), post.status)
    const streamed = await fetch(`${base}/stream`)
    check(`fetch ${base} streamed`, streamed.status === 200 && await streamed.text() === 'part\npart\npart\n', streamed.status)
  } catch (e) {
    check(`fetch ${base}`, false, String(e.cause ?? e))
  }
}
process.exit(failed ? 1 : 0)
