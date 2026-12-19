// Each invocation owns one container and one ordered, full-duplex stream.
const { createHash } = require('node:crypto')
const { readSync, writeSync } = require('node:fs')
const { hostname } = require('node:os')
const vm = require('node:vm')

const maxBytes = 262144
const utf8 = new TextDecoder('utf-8', { fatal: true })

function readBytes(size) {
  if (size < 1 || size > maxBytes) process.exit(2)
  const buffer = Buffer.alloc(size)
  for (let offset = 0; offset < size;) {
    const n = readSync(0, buffer, offset, size - offset)
    if (!n) process.exit(2)
    offset += n
  }
  return buffer
}

function receive() {
  try {
    const size = readBytes(4).readUInt32BE()
    const frame = JSON.parse(utf8.decode(readBytes(size)))
    if (!frame || typeof frame !== 'object') process.exit(2)
    return frame
  } catch {
    process.exit(2)
  }
}

function send(frame) {
  const payload = Buffer.from(JSON.stringify(frame))
  if (payload.length > maxBytes) throw 'Frame too large'
  const size = Buffer.alloc(4)
  size.writeUInt32BE(payload.length)
  try {
    for (const bytes of [size, payload]) {
      for (let i = 0; i < bytes.length;) i += writeSync(1, bytes, i)
    }
  } catch {
    process.exit(2)
  }
}

const start = receive()
if (start.type !== 'start' || typeof start.source !== 'string' || !('input' in start)
    || typeof start.run !== 'string' || !Number.isSafeInteger(start.timeoutMs)
    || start.timeoutMs < 1 || start.timeoutMs > 2147483647) process.exit(2)

send({
  type: 'ready', run: start.run,
  sha256: createHash('sha256').update(start.source, 'utf8').digest('hex'),
  platform: process.platform, arch: process.arch, node: process.version, worker: hostname()
})

let calls = 0
function exchange(operation, argsJson) {
  if (typeof operation !== 'string' || typeof argsJson !== 'string') return null
  const args = JSON.parse(argsJson)
  if (!args || typeof args !== 'object' || Array.isArray(args)) return null
  if (++calls > 64) {
    send({ type: 'failed' })
    process.exit(0)
  }
  send({ type: 'call', seq: calls, operation, args })
  const message = receive()
  if (message.type === 'crash' && message.run === start.run && message.seq === calls) process.exit(86)
  if (message.type !== 'reply' || message.seq !== calls || !message.reply
      || typeof message.reply !== 'object' || Array.isArray(message.reply)) process.exit(2)
  return JSON.stringify(message.reply)
}

// The container supplies isolation. Build guest values inside the context and
// hide the raw transport before evaluating any model-authored source.
const context = vm.createContext(Object.assign(Object.create(null), {
  exchange, inputJson: JSON.stringify(start.input)
}), { codeGeneration: { strings: false, wasm: false }, microtaskMode: 'afterEvaluate' })

vm.runInContext(`
  const invoke = ((exchange, inputJson) => {
    delete globalThis.exchange
    delete globalThis.inputJson
    const { parse, stringify } = JSON
    const host = {
      call(operation, args) {
        const reply = exchange(operation, stringify(args))
        if (reply === null) throw new TypeError('Invalid operation or arguments')
        return parse(reply)
      }
    }
    return entry => stringify(entry(parse(inputJson), host))
  })(exchange, inputJson)
`, context)

const deadline = performance.now() + start.timeoutMs
try {
  const result = vm.runInContext(start.source + '\n;invoke(main)', context, { timeout: start.timeoutMs })
  send({ type: 'result', value: JSON.parse(result), calls })
} catch {
  // A thrown value can have guest-defined getters. Never inspect it outside the timeout.
  send({ type: performance.now() >= deadline ? 'timeout' : 'failed' })
}
