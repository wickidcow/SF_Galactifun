'use strict'
const { createRequire } = require('node:module')
const path = require('node:path')
const readline = require('node:readline')
const [portText, dependencies] = process.argv.slice(2)
const port = Number(portText)
if (!Number.isInteger(port) || port < 1024 || port > 65535) throw new Error('Invalid disposable port')
const load = createRequire(path.resolve(dependencies, 'package.json'))
if (load('minecraft-protocol/package.json').version !== '1.68.0') throw new Error('Unexpected protocol dependency')
const protocol = load('minecraft-protocol')
let client
let failed = false
const closing = new Set()
function connect () {
  client = protocol.createClient({ host: '127.0.0.1', port, username: 'GfPermitProbe',
    auth: 'offline', version: '26.1', disableChatSigning: true,
    clientSettings: { viewDistance: 2, enableServerListing: false } })
  const owned = client
  let loaded = false
  owned.on('login', () => console.log('GF_CLIENT_LOGIN'))
  owned.on('respawn', () => { loaded = false })
  owned.on('position', packet => {
    owned.write('teleport_confirm', { teleportId: packet.teleportId })
    if (!loaded) {
      loaded = true
      owned.write('player_loaded', {})
      console.log('GF_CLIENT_LOADED')
    }
  })
  owned.on('chunk_batch_finished', () => owned.write('chunk_batch_received', { chunksPerTick: 10 }))
  const ticking = setInterval(() => {
    if (loaded && owned.state === protocol.states.PLAY && !closing.has(owned)) owned.write('tick_end', {})
  }, 50)
  owned.on('error', error => { failed = true; console.error(error) })
  owned.on('kick_disconnect', packet => { failed = true; console.error('Kicked:', JSON.stringify(packet)) })
  owned.on('end', reason => {
    clearInterval(ticking)
    if (!closing.has(owned)) { failed = true; console.error('Unexpected disconnect:', reason) }
    console.log('GF_CLIENT_END')
  })
}
function close () {
  if (client && !closing.has(client)) {
    closing.add(client)
    client.end('Disposable fixture complete')
  }
}
const input = readline.createInterface({ input: process.stdin })
input.on('line', line => {
  try {
    if (line === 'connect') connect()
    else if (line === 'disconnect') close()
    else if (line === 'stop') { close(); setTimeout(() => process.exit(failed ? 1 : 0), 500) }
    else throw new Error('Unknown client command')
  } catch (error) { failed = true; console.error(error); close(); process.exitCode = 1 }
})
input.on('close', () => { close(); setTimeout(() => process.exit(failed ? 1 : 0), 500) })
console.log('GF_CLIENT_READY')
