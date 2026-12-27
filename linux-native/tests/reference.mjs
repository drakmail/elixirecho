// Only the interoperability tests start this independent upstream peer.
// It uses Echo's own import map, protocol, Nostr verifier and crypto. The
// in-memory relay acknowledges events without ever opening a network socket.
import { readFileSync } from 'node:fs'
import { registerHooks } from 'node:module'
import { createInterface } from 'node:readline'
import { pathToFileURL } from 'node:url'

const root = pathToFileURL(process.argv[2] + '/')
const html = readFileSync(new URL('index.html', root), 'utf8')
const { imports } = JSON.parse(html.match(/<script type="importmap">([\s\S]*?)<\/script>/)[1])
registerHooks({
  resolve(specifier, context, next) {
    for (const [from, to] of Object.entries(imports)) {
      if (specifier === from || (from.endsWith('/') && specifier.startsWith(from)))
        return { shortCircuit: true, url: new URL(to + specifier.slice(from.length), root).href }
    }
    return next(specifier, context)
  },
})

globalThis.fetch = async () => { throw new Error('network disabled') }
const out = new Map()
globalThis.WebSocket = class {
  constructor() {
    this.readyState = 1
    queueMicrotask(() => this.onopen?.())
  }
  send(data) {
    const [type, arg] = JSON.parse(data)
    if (type === 'REQ') queueMicrotask(() => this.onmessage({ data: JSON.stringify(['EOSE', arg]) }))
    if (type === 'EVENT') {
      out.set(arg.id, arg)
      queueMicrotask(() => this.onmessage({ data: JSON.stringify(['OK', arg.id, true, '']) }))
    }
  }
  close() { this.readyState = 3 }
}
const { Client, decodeInvite, decodeLinkOffer } = await import(new URL('src/proto.js', root))
const { verifyEvent } = await import(new URL('src/nostr.js', root))
const media = await import(new URL('src/media.js',root))
console.info = () => {}
const blobs = {}
globalThis.fetch = async (url, options) => {
  if (!media.BLOSSOM_SERVERS.some(s => url.startsWith(s + '/'))) throw new Error('unexpected source')
  if (options.method === 'PUT') {
    const bytes = Buffer.from(options.body)
    const digest = Buffer.from(await crypto.subtle.digest('SHA-256',bytes)).toString('hex')
    blobs[digest] = bytes.toString('base64')
    return new Response('{}')
  }
  const data = blobs[url.split('/').at(-1)]
  return data ? new Response(Buffer.from(data,'base64')) : new Response(null,{status:404})
}
const memory = new Map()
if (process.argv[3] === 'tor') {
  memory.set('prefs', { tor: true })
  globalThis.OC_TOR_PROXIED = true
}
const client = new Client({
  get: async key => memory.get(key),
  set: async (key, value) => memory.set(key, value),
  del: async key => memory.delete(key),
})
await client.init()
await client.setName('Zoë', '🐸')
let pressed
client.onPress = event => { pressed = event.data }
const input = createInterface({input: process.stdin})
for await (const line of input) {
  try {
    const req = JSON.parse(line)
    Object.assign(blobs,req.blobs)
    if (req.newLink) await client.startLink('Web')
    if (req.oldLink) await client.acceptLink(decodeLinkOffer(req.oldLink),'Web')
    if (req.group) await client.createGroupConv('Readers',{pq:req.pq})
    if (req.file) {
      // Two in-memory Blossom endpoints. No request ever reaches the Internet.
      const previous = globalThis.fetch
      try {
        let ciphertext
        globalThis.fetch = async (url, options) => {
          if (!media.BLOSSOM_SERVERS.some(s => url.startsWith(s + '/'))) throw new Error('unexpected source')
          if (options.method === 'PUT') {
            ciphertext = Buffer.from(options.body).toString('base64')
            return new Response('{}')
          }
          return new Response(Buffer.from(req.file.data,'base64'))
        }
        const clear = await media.downloadAndDecrypt(req.file.meta)
        const meta = await media.encryptAndUpload(clear,{name:'test.bin'},{retryMs:0})
        console.log(JSON.stringify({meta,ciphertext}))
        continue
      } finally { globalThis.fetch = previous }
    }
    if (req.invite) await client.peekInvite(decodeInvite(req.invite))
    for (const evt of req.events || []) {
      if (!verifyEvent(evt)) throw new Error('invalid Nostr signature')
      await client.enqueue(() => client.onEvent(evt))
    }
    let fragment
    if (req.bot) {
      await client.setBot(req.bot)
      fragment = await client.botLink()
    }
    if (req.create) ({fragment} = await client.createInvite({label:'Alex', text:'Hola!', pq:req.pq}))
    if (req.accept) await client.acceptInvite(decodeInvite(req.accept))
    if (req.confirm) await client.confirmLink(client.links[0].id)
    await client.queue
    const chat = client.convs.at(-1)
    if (req.groupLink) fragment = await client.groupLink(chat.id)
    if (req.privateInvite) await client.dmInvite(chat.id,req.privateInvite)
    if (req.post) await client.publishPost(chat.id,req.post)
    if (req.take) await client.takePost(chat.id,req.take.id,req.take.word)
    if (req.reply) await client.replyPost(chat.id,req.reply.id,req.reply.text)
    if (req.report) await client.reportPost(chat.id,req.report.id,req.report.reason)
    if (req.say) await client.send(chat.id, req.say, {mn:req.mn})
    if (req.card) await client.sendCard(chat.id, req.card)
    if (req.pay) await client.sendPay(chat.id,req.pay)
    if (req.loc) await client.sendLocation(chat.id,req.loc)
    if (req.paid) await client.markPaid(chat.id,chat.messages.find(m => m.pay && m.from === 'peer').id,true)
    if (req.rotate) await client.enqueue(() => client._commit(chat))
    if (req.renew) await client.enqueue(() => client._requestRekey(chat))
    await client.queue
    if (req.waitPress) await new Promise(done => setTimeout(done, 5))
    console.log(JSON.stringify({
      pressed,
      fragment, events: [...out.values()], tag: chat?.tag, code: chat?.code, emoji: chat?.codeEmoji, epoch: chat?.epoch,
      net: chat && client.netOf(chat), active: chat && client.onNet(chat),
      offer: client.links[0]?.offer, linkCode: client.links[0]?.code, blobs, members: chat?.members?.length,
      hello: [...client.peeks.values()][0]?.hello?.m?.text,
      dm: chat?.messages.find(m => m.kind === 'dm-invite')?.inv,
      posts: chat?.posts,
      payments: chat?.messages.filter(m => m.pay).map(m => m.pay),
      places: chat?.messages.filter(m => m.loc).map(m => m.loc),
      mentions: chat?.messages.filter(m => m.mentionsMe).map(m => m.text),
      texts: chat?.messages.filter(m => !m.kind).map(m => m.text),
    }))
    out.clear()
  } catch (error) {
    console.log(JSON.stringify({error: String(error.stack || error)}))
  }
}
process.exit(0)
