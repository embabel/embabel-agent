'use strict'

// This compiler checks source only. Isolation at execution belongs to the worker.
const fs = require('node:fs')
const path = require('node:path')
const ts = require(process.env.TYPESCRIPT_HOME)
if (ts.version !== '5.9.3') throw Error('Expected TypeScript 5.9.3')

const maxRequest = 512 * 1024
const maxDraft = 16 * 1024
const maxDeclarations = 64 * 1024
const prefix = 'function main(input: Input): Report {\n'

const options = {
  target: ts.ScriptTarget.ES2020,
  module: ts.ModuleKind.None,
  moduleDetection: ts.ModuleDetectionKind.Legacy,
  strict: true,
  noEmitOnError: true,
  noResolve: true,
  noLib: true,
  types: [],
  skipDefaultLibCheck: true,
  removeComments: true,
  newLine: ts.NewLineKind.LineFeed,
}
const libraryRoot = path.dirname(ts.getDefaultLibFilePath(options))
const library = new Map()

// Include exactly the transitive closure of stock lib.es2020.d.ts, not es2020.full or the DOM.
// Source directives and package lookup cannot add files to this closed set.
function include(name) {
  if (!/^lib\.[a-z0-9.]+\.d\.ts$/.test(name)) throw Error('Unexpected library name')
  const file = '/lib/' + name
  if (library.has(file)) return
  const text = fs.readFileSync(path.join(libraryRoot, name), 'utf8')
  library.set(file, text)
  for (const match of text.matchAll(/<reference lib="([^"]+)"/g)) {
    include('lib.' + match[1] + '.d.ts')
  }
}
include('lib.es2020.d.ts')

function restricted(node) {
  if (ts.isImportDeclaration(node) || ts.isImportEqualsDeclaration(node) ||
      ts.isImportTypeNode(node) || node.kind === ts.SyntaxKind.ImportKeyword ||
      ts.isExportDeclaration(node) || ts.isExportAssignment(node) ||
      node.kind === ts.SyntaxKind.ExportKeyword) return node
  return ts.forEachChild(node, restricted)
}

function reject(error, draft, offset) {
  const result = { ok: false, error: error.slice(0, 480) }
  if (draft && offset != null) {
    // The compiler sees the injected signature. All reported offsets belong to the original body.
    const pos = draft.getLineAndCharacterOfPosition(Math.max(0, Math.min(offset, draft.text.length)))
    result.line = pos.line + 1
    result.column = pos.character + 1
  }
  return result
}

function validate(file) {
  const directive = file.typeReferenceDirectives[0] || file.libReferenceDirectives[0] ||
    file.referencedFiles[0] || file.checkJsDirective || file.commentDirectives?.[0]?.range
  if (file.hasNoDefaultLib || directive) {
    return reject('Compiler directives are not allowed', file, directive?.pos ?? 0)
  }
  const forbidden = restricted(file)
  if (forbidden) return reject('Module syntax and imports are not allowed', file, forbidden.getStart(file))
}

function describe(d, draft) {
  if (d.file?.fileName === '/api.d.ts') {
    return reject('Invalid application declarations (TS' + d.code + ')')
  }
  if (d.file?.fileName !== '/program.ts') return reject('TypeScript compiler refused the program (TS' + d.code + ')')
  const msg = 'TS' + d.code + ': ' + ts.flattenDiagnosticMessageText(d.messageText, ' ')
  if (d.start == null || d.start < prefix.length) {
    if ([2355, 2366, 7030].includes(d.code)) {
      return reject('TS' + d.code + ': Return a Report value from every path in the body.', draft, draft.text.length)
    }
    return reject(msg)
  }
  return reject(msg, draft, d.start - prefix.length)
}

function check(request) {
  const { declarations, source } = request ?? {}
  if (typeof declarations !== 'string' || typeof source !== 'string') return reject('Expected declarations and source strings')
  if (Buffer.byteLength(source) > maxDraft) return reject('TypeScript source exceeds 16 KiB')
  if (Buffer.byteLength(declarations) > maxDeclarations) return reject('Application declarations exceed 64 KiB')
  // Check the original text first. Wrapping can hide leading source and compiler directives.
  const draft = ts.createSourceFile('/draft.ts', source, options.target, true)
  const wrapper = draft.statements.find(s =>
    ts.isFunctionDeclaration(s) && s.name?.text === 'main' ||
    ts.isVariableStatement(s) && s.declarationList.declarations.some(d => d.name.text === 'main'))
  if (wrapper) {
    return reject('The host supplies main(input: Input): Report. Remove the main wrapper and return only its body.',
      draft, wrapper.getStart(draft))
  }
  const problem = validate(draft)
  if (problem) return problem
  const text = prefix + source + '\n}'
  const inputs = new Map(library)
  inputs.set('/api.d.ts', declarations)
  inputs.set('/program.ts', text)
  let js
  const host = {
    getSourceFile(name, target) {
      const content = inputs.get(name)
      return content === undefined ? undefined : ts.createSourceFile(name, content, target, true)
    },
    getDefaultLibFileName: () => '/lib/lib.es2020.d.ts',
    getCurrentDirectory: () => '/',
    getCanonicalFileName: name => name,
    useCaseSensitiveFileNames: () => true,
    getNewLine: () => '\n',
    getDirectories: () => [],
    directoryExists: dir => dir === '/' || dir === '/lib',
    fileExists: name => inputs.has(name),
    readFile: name => inputs.get(name),
    resolveModuleNames: names => names.map(() => undefined),
    resolveTypeReferenceDirectives: names => names.map(() => undefined),
    writeFile(name, data) {
      if (name !== '/program.js' || js !== undefined) throw Error('Unexpected output')
      js = data
    },
  }
  const program = ts.createProgram([...inputs.keys()], options, host)
  const file = program.getSourceFile('/program.ts')
  const main = file.statements[0]
  if (file.statements.length !== 1 || !ts.isFunctionDeclaration(main) ||
      main.name?.text !== 'main' || main.body?.getStart(file) !== prefix.indexOf('{') ||
      main.body.end !== text.length || main.end !== text.length) {
    return reject('Expected only a function body inside main. Check the closing braces.', draft,
      (main?.end ?? prefix.length) - prefix.length - 1)
  }
  if (validate(program.getSourceFile('/api.d.ts'))) return reject('Invalid application declarations')
  const result = program.emit()
  if (result.emitSkipped || !js) {
    const first = result.diagnostics[0]
    return first ? describe(first, draft) : reject('TypeScript emit refused')
  }
  return { ok: true, js }
}

function readRequest() {
  const frame = Buffer.alloc(maxRequest + 1)
  let used = 0
  while (used <= maxRequest) {
    const n = fs.readSync(0, frame, used, frame.length - used, null)
    if (n === 0) return JSON.parse(frame.toString('utf8', 0, used))
    used += n
  }
  throw Error('Frame too large')
}

if (require.main === module) {
  let answer
  try {
    answer = check(readRequest())
  } catch {
    answer = { ok: false, unavailable: true }
  }
  process.stdout.write(JSON.stringify(answer) + '\n')
}
module.exports = { check }
