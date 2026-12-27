// Optional compatibility test. Chromium only sees a synthetic canvas and
// oscillator, an isolated temporary profile, and the other peer's local SDP.
import { mkdtempSync, rmSync } from 'node:fs'
import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { createInterface } from 'node:readline'
import { join } from 'node:path'
import { tmpdir } from 'node:os'

const dir = mkdtempSync(join(tmpdir(),'echo-rtc-'))
const browser = spawn(process.env.ECHO_RTC_CHROMIUM, [
  '--headless=new','--no-first-run','--disable-sync','--disable-background-networking',
  '--disable-component-update','--disable-gpu','--disable-default-apps','--disable-extensions',
  '--no-default-browser-check','--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1',
  '--autoplay-policy=no-user-gesture-required','--remote-debugging-pipe','--user-data-dir='+dir,'about:blank'
],{stdio:['ignore','ignore','ignore','pipe','pipe']})
let counter = 0, sessionId, buffer = ''
const replies = new Map()
browser.stdio[4].setEncoding('utf8')
browser.stdio[4].on('data',data=>{
  buffer += data
  let i
  while ((i=buffer.indexOf('\0')) >= 0) {
    const msg = JSON.parse(buffer.slice(0,i))
    buffer = buffer.slice(i+1)
    if (msg.id) {
      replies.get(msg.id)?.(msg)
      replies.delete(msg.id)
    }
  }
})
function cdp(method,params={}) {
  return new Promise((resolve,reject)=>{
    const id = ++counter
    replies.set(id,msg=>msg.error ? reject(new Error(msg.error.message)) : resolve(msg.result))
    browser.stdio[3].write(JSON.stringify({id,method,params,sessionId})+'\0')
  })
}
async function run(expression) {
  const response = await cdp('Runtime.evaluate',{expression,returnByValue:true,awaitPromise:true})
  if (response.exceptionDetails) throw new Error(response.exceptionDetails.exception?.description)
  return response.result.value
}
try {
  const page = (await cdp('Target.getTargets')).targetInfos.find(t=>t.type==='page')
  sessionId = (await cdp('Target.attachToTarget',{targetId:page.targetId,flatten:true})).sessionId
  await run(`(async()=>{
    const pc = window.pc = new RTCPeerConnection({iceServers:[]})
    const ctx = window.ctx = new AudioContext()
    const tone = ctx.createOscillator(), audio = ctx.createMediaStreamDestination()
    tone.connect(audio)
    tone.start()
    await ctx.resume()
    const canvas = document.createElement('canvas')
    canvas.width=320
    canvas.height=180
    const paint = canvas.getContext('2d')
    let n=0
    setInterval(()=>{
      paint.fillStyle = ++n%2 ? 'red' : 'orange'
      paint.fillRect(0,0,320,180)
    },90)
    const stream = new MediaStream([audio.stream.getAudioTracks()[0],canvas.captureStream(10).getVideoTracks()[0]])
    for(const track of stream.getTracks()) pc.addTrack(track,stream)
    pc.ontrack=e=>{
      const player = document.createElement(e.track.kind)
      player.srcObject = new MediaStream([e.track])
      player.muted = true
      player.autoplay = true
      document.body.append(player)
      player.play().catch(()=>{})
    }
    window.exchange=async sdp=>{
      if (sdp) {
        const answering = pc.signalingState==='stable'
        await pc.setRemoteDescription({type:answering?'offer':'answer',sdp})
        if (!answering) return {}
      }
      await pc.setLocalDescription()
      if (pc.iceGatheringState !== 'complete') await new Promise(resolve=>{
        pc.onicegatheringstatechange=()=>{if (pc.iceGatheringState==='complete') resolve()}
        setTimeout(resolve,2200)
      })
      return {sdp:pc.localDescription.sdp}
    }
    window.stats=async()=>{
      const result = {state:pc.connectionState}
      for(const x of (await pc.getStats()).values()) if(x.type==='inbound-rtp')
        result[x.kind]=x.kind==='video'?x.framesDecoded:x.totalSamplesReceived
      return result
    }
  })()`)
  for await (const line of createInterface({input:process.stdin})) {
    const message=JSON.parse(line)
    console.log(JSON.stringify(await run(message.stats ? 'stats()' : 'exchange('+JSON.stringify(message.sdp || '')+')')))
  }
} catch(error) {
  console.log(JSON.stringify({error:error.message}))
  process.exitCode = 1
} finally {
  if (browser.exitCode == null) {
    const closed = once(browser,'exit')
    browser.kill('SIGTERM')
    await closed
  }
  rmSync(dir,{recursive:true,force:true})
}
