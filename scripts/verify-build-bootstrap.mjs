#!/usr/bin/env node
/**
 * ISSUE-055 守卫：全新克隆且没有系统 Maven 的机器必须能构建。
 *
 * 这个守卫刻意做了两类检查：
 *   1) 行为 —— 真的去执行 git 查询、真的跑 mvnw.cmd / mvnw、真的把引导 jar 藏起来
 *      看脚本是不是只丢一句 "Could not find or load main class"；
 *   2) 契约 —— 扫 .gitignore / start-all.ps1 / README / maven-wrapper.properties，
 *      防止有人把 jar 的例外规则挪到 *.jar 之前（那样它就失效了）。
 *
 * 用法：node scripts/verify-build-bootstrap.mjs
 */
import { execSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const ROOT = path.resolve(HERE, '..')
const isWindows = os.platform() === 'win32'

const REL = {
  jar: '.mvn/wrapper/maven-wrapper.jar',
  props: '.mvn/wrapper/maven-wrapper.properties',
  gitignore: '.gitignore',
  gitattributes: '.gitattributes',
  mvnwCmd: 'mvnw.cmd',
  mvnw: 'mvnw',
  startAll: 'start-all.ps1',
  readme: 'README.md',
}

let passed = 0
const failures = []

function read(rel) {
  return fs.readFileSync(path.join(ROOT, rel), 'utf8')
}

function check(name, fn) {
  return Promise.resolve()
    .then(fn)
    .then(() => {
      passed++
      console.log(`  [PASS] ${name}`)
    })
    .catch((err) => {
      failures.push({ name, detail: err && err.message ? err.message : String(err) })
      console.log(`  [FAIL] ${name} —— ${err && err.message ? err.message : err}`)
    })
}

function assert(cond, msg) {
  if (!cond) throw new Error(msg)
}

/** 跑一条命令，返回 { code, out }；不抛异常（我们要断言失败路径的退出码） */
function run(cmd, args, opts = {}) {
  try {
    const out = execSync([cmd, ...args].join(' '), {
      cwd: opts.cwd || ROOT,
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'pipe'],
      shell: isWindows,
      timeout: opts.timeout || 120000,
      env: opts.env || process.env,
    })
    return { code: 0, out: String(out || '') }
  } catch (err) {
    return {
      code: typeof err.status === 'number' ? err.status : -1,
      out: String((err.stdout || '') + (err.stderr || '')),
    }
  }
}

const abs = (rel) => path.join(ROOT, rel)

console.log('ISSUE-055 · 构建引导（Maven Wrapper）守卫')
console.log('')

// ---------------------------------------------------------------- 行为
await check('全新克隆时引导 jar 不会被 .gitignore 排除（git check-ignore --no-index 应退出 1）', () => {
  // 必须 --no-index：jar 已在索引里时，不带该参数会直接说"没被忽略"，测不出干净克隆的情形
  const r = run('git', ['check-ignore', '--no-index', REL.jar])
  assert(r.code === 1, `check-ignore 退出码 ${r.code}（1 = 未被忽略，0 = 被忽略）；输出：${r.out.trim()}`)
})

await check('引导 jar 已入库（git ls-files .mvn 能看到它）', () => {
  const r = run('git', ['ls-files', '.mvn'])
  const lines = r.out.split('\n').map((s) => s.trim()).filter(Boolean)
  assert(lines.includes(REL.jar), `git ls-files .mvn 未包含 ${REL.jar}，实际：${lines.join(', ')}`)
})

await check('磁盘上的 jar 是能用的 Maven Wrapper 引导包（含 MavenWrapperMain）', () => {
  assert(fs.existsSync(abs(REL.jar)), `${REL.jar} 不存在`)
  const buf = fs.readFileSync(abs(REL.jar))
  assert(buf.length > 20 * 1024, `jar 只有 ${buf.length} 字节，不像完整的 wrapper 引导包`)
  assert(buf.slice(0, 2).toString('latin1') === 'PK', '不是 zip/jar（魔数不是 PK）')
  // zip 的条目名是明文存储的，直接搜即可
  assert(buf.includes(Buffer.from('org/apache/maven/wrapper/MavenWrapperMain.class', 'latin1')),
    'jar 里没有 org/apache/maven/wrapper/MavenWrapperMain.class')
})

await check('mvnw.cmd -v 真跑得起来（无系统 Maven 也能拿到 Maven）', () => {
  const r = isWindows
    ? run(REL.mvnwCmd, ['-v'])
    : run('bash', [REL.mvnw, '-v'])
  assert(r.code === 0, `退出码 ${r.code}；输出：${r.out.slice(0, 300)}`)
  assert(/Apache Maven \d+\.\d+\.\d+/.test(r.out), `输出里没有 Maven 版本：${r.out.slice(0, 200)}`)
})

if (isWindows) {
  await check('mvnw（sh 版）在 Git Bash 下同样跑得起来', () => {
    const r = run('bash', [REL.mvnw, '-v'])
    assert(r.code === 0, `退出码 ${r.code}；输出：${r.out.slice(0, 300)}`)
    assert(/Apache Maven \d+\.\d+\.\d+/.test(r.out), `输出里没有 Maven 版本：${r.out.slice(0, 200)}`)
  })
} else {
  await check('./mvnw 可执行位正确（能直接执行）', () => {
    const r = run('./' + REL.mvnw, ['-v'])
    assert(r.code === 0, `退出码 ${r.code}；输出：${r.out.slice(0, 300)}`)
  })
}

await check('引导 jar 缺失时 mvnw.cmd 明确报错（而不是 java 的 class not found）', () => {
  const jarPath = abs(REL.jar)
  const hidden = jarPath + '.hidden055'
  fs.renameSync(jarPath, hidden)
  let r
  try {
    r = run(REL.mvnwCmd, ['-v'])
  } finally {
    fs.renameSync(hidden, jarPath)
  }
  assert(r.code !== 0, 'jar 缺失时居然返回 0')
  assert(/missing .*maven-wrapper\.jar/i.test(r.out), `没有说清楚缺的是什么，实际输出：${r.out.slice(0, 200)}`)
  assert(!/Could not find or load main class/.test(r.out),
    '退化成了 java 的 "Could not find or load main class" —— 用户看不出该装 Maven 还是仓库不完整')
})

await check('引导 jar 缺失时 mvnw（sh 版）同样明确报错', () => {
  const jarPath = abs(REL.jar)
  const hidden = jarPath + '.hidden055'
  fs.renameSync(jarPath, hidden)
  let r
  try {
    r = run('bash', [REL.mvnw, '-v'])
  } finally {
    fs.renameSync(hidden, jarPath)
  }
  assert(r.code !== 0, 'jar 缺失时居然返回 0')
  assert(/missing .*maven-wrapper\.jar/i.test(r.out), `没有说清楚缺的是什么，实际输出：${r.out.slice(0, 200)}`)
})

await check('模拟干净克隆：只带 .mvn + pom.xml + mvnw 也能起 Maven', () => {
  const clone = path.join(ROOT, 'target', 'tmpfix', 'clone055')
  fs.rmSync(clone, { recursive: true, force: true })
  fs.mkdirSync(path.join(clone, '.mvn', 'wrapper'), { recursive: true })
  fs.copyFileSync(abs(REL.jar), path.join(clone, '.mvn', 'wrapper', 'maven-wrapper.jar'))
  fs.copyFileSync(abs(REL.props), path.join(clone, '.mvn', 'wrapper', 'maven-wrapper.properties'))
  fs.copyFileSync(path.join(ROOT, 'pom.xml'), path.join(clone, 'pom.xml'))
  fs.copyFileSync(abs(REL.mvnwCmd), path.join(clone, REL.mvnwCmd))
  fs.copyFileSync(abs(REL.mvnw), path.join(clone, REL.mvnw))
  try {
    const r = isWindows ? run(REL.mvnwCmd, ['-v'], { cwd: clone }) : run('bash', [REL.mvnw, '-v'], { cwd: clone })
    assert(r.code === 0, `干净克隆里 mvnw 退出码 ${r.code}；输出：${r.out.slice(0, 300)}`)
    assert(/Apache Maven \d+\.\d+\.\d+/.test(r.out), `干净克隆里没拿到 Maven：${r.out.slice(0, 200)}`)
  } finally {
    fs.rmSync(clone, { recursive: true, force: true })
  }
})

// ---------------------------------------------------------------- 契约
await check('.gitignore 对 jar 的例外写在 *.jar 规则之后（位置错了就不生效）', () => {
  const lines = read(REL.gitignore).split('\n')
  const jarRuleLines = []
  let negationLine = -1
  lines.forEach((raw, i) => {
    const line = raw.trim()
    if (line === '*.jar') jarRuleLines.push(i)
    if (line === '!' + REL.jar || line === '!' + REL.jar.replace(/\//g, '\\')) negationLine = i
  })
  assert(negationLine >= 0, `.gitignore 里找不到 ${'!'}${REL.jar} 例外`)
  assert(jarRuleLines.length > 0, '.gitignore 里找不到 *.jar 规则（这条断言本身要复核）')
  for (const l of jarRuleLines) {
    assert(negationLine > l, `例外在第 ${negationLine + 1} 行，却被第 ${l + 1} 行的 *.jar 覆盖了 —— 必须写在它之后`)
  }
})

await check('.gitignore 里没有残留的「直接忽略该 jar」规则', () => {
  const lines = read(REL.gitignore).split('\n')
  const bad = lines
    .map((raw, i) => ({ line: raw.trim(), no: i + 1 }))
    .filter((x) => x.line === REL.jar || x.line === REL.jar.replace(/\//g, '\\'))
  assert(bad.length === 0, `第 ${bad.map((b) => b.no).join(', ')} 行仍在直接忽略 ${REL.jar}`)
})

await check('mvnw.cmd 指向仓库内 jar、使用 MavenWrapperMain、并透传退出码', () => {
  const s = read(REL.mvnwCmd)
  assert(/\.mvn\\wrapper\\maven-wrapper\.jar/.test(s), 'mvnw.cmd 没有引用 .mvn\\wrapper\\maven-wrapper.jar')
  assert(/org\.apache\.maven\.wrapper\.MavenWrapperMain/.test(s), 'mvnw.cmd 没有调用 MavenWrapperMain')
  assert(/exit\s*\/b\s*%ERRORLEVEL%/.test(s), 'mvnw.cmd 没有透传退出码（构建失败会被吞成 0）')
})

await check('mvnw.cmd 全 ASCII（cmd.exe 按 ANSI 解码，UTF-8 中文会变乱码甚至破坏解析）', () => {
  const s = read(REL.mvnwCmd)
  const nonAscii = [...s].filter((c) => c.codePointAt(0) > 127)
  assert(nonAscii.length === 0, `含 ${nonAscii.length} 个非 ASCII 字符，首个：${nonAscii[0]}`)
})

await check('mvnw 用 exec 启动、透传参数与退出码、并引用仓库内 jar', () => {
  const s = read(REL.mvnw)
  assert(/^#!\/bin\/sh/.test(s), 'mvnw 缺少 #!/bin/sh')
  assert(/\.mvn\/wrapper\/maven-wrapper\.jar/.test(s), 'mvnw 没有引用 .mvn/wrapper/maven-wrapper.jar')
  assert(/^exec /m.test(s), 'mvnw 没有用 exec —— 退出码与信号都会被脚本吞掉')
  assert(/"\$@"/.test(s), 'mvnw 没有把参数透传给 Maven（缺少 "$@"）')
})

await check('start-all.ps1 在动用 wrapper 之前先确认引导 jar 存在', () => {
  const s = read(REL.startAll)
  const at = s.indexOf('function Build-Backend')
  assert(at >= 0, '找不到 Build-Backend')
  const body = s.slice(at, s.indexOf('\nfunction ', at + 10) > 0 ? s.indexOf('\nfunction ', at + 10) : s.length)
  const guard = body.indexOf('Test-Path $wrapperJar')
  const call = body.indexOf('MavenWrapperMain')
  assert(call >= 0, 'Build-Backend 里没有 wrapper 调用')
  assert(guard >= 0, 'Build-Backend 里没有 Test-Path 检查引导 jar —— jar 缺失时会退化成 class not found')
  assert(guard < call, `Test-Path（${guard}）必须出现在 MavenWrapperMain 调用（${call}）之前`)
})

await check('start-all.ps1 的兜底提示告诉用户该装 Maven 还是恢复 jar', () => {
  const s = read(REL.startAll)
  assert(/Maven 3\.8\+/.test(s), '提示里没说需要 Maven 3.8+')
  assert(/MVN_CMD/.test(s), '提示里没提 MVN_CMD（已装 Maven 但不在 PATH 时的解法）')
  assert(/git checkout -- \.mvn\\wrapper\\maven-wrapper\.jar/.test(s), '提示里没说怎么恢复引导 jar')
})

await check('start-all.ps1 仍保留 ~/.m2/wrapper/dists 优先的取用顺序（不重复下载分发）', () => {
  const s = read(REL.startAll)
  assert(/\.m2\\wrapper\\dists/.test(s), 'Get-MvnExe 不再优先复用已缓存的 wrapper 分发')
})

await check('maven-wrapper.properties 的分发地址是 https 且锁死 apache-maven-3.9.6', () => {
  const s = read(REL.props)
  const dist = /distributionUrl=(.+)/.exec(s)
  assert(dist, '缺少 distributionUrl')
  assert(dist[1].startsWith('https://'), `distributionUrl 不是 https：${dist[1]}`)
  assert(/apache-maven-3\.9\.6-bin\.zip$/.test(dist[1].trim()), `distributionUrl 不是 3.9.6：${dist[1]}`)
  const wrap = /wrapperUrl=(.+)/.exec(s)
  assert(wrap, '缺少 wrapperUrl')
  assert(wrap[1].startsWith('https://'), `wrapperUrl 不是 https：${wrap[1]}`)
})

await check('.gitattributes 把 mvnw 钉成 LF（CRLF 会让 Linux 上 shebang 变 #!/bin/sh^M）', () => {
  const s = read(REL.gitattributes)
  assert(/^mvnw\s+text\s+eol=lf\s*$/m.test(s), '.gitattributes 里没有 mvnw text eol=lf —— 本机 core.autocrlf=true 会把它检成 CRLF')
  assert(/^mvnw\.cmd\s+text\s+eol=crlf\s*$/m.test(s), '.gitattributes 里没有 mvnw.cmd text eol=crlf')
})

await check('mvnw 在 git 索引里带可执行位（否则 Linux 上 ./mvnw 无法直接执行）', () => {
  const r = run('git', ['ls-files', '-s', REL.mvnw])
  const m = /^(\d{6})\s/.exec(r.out.trim())
  assert(m, `git ls-files -s mvnw 输出异常：${r.out.trim()}`)
  assert(m[1] === '100755', `mvnw 的索引模式是 ${m[1]}，应为 100755（可执行）`)
})

await check('README 写明 Maven 要求与 mvnw 这条免装路径', () => {
  const s = read(REL.readme)
  assert(/Maven 3\.8\+/.test(s), 'README 没写 Maven 3.8+ 的要求')
  assert(/mvnw/.test(s), 'README 没提 mvnw（没装 Maven 的人无从下手）')
})

// ---------------------------------------------------------------- 汇总
console.log('')
if (failures.length > 0) {
  console.log(`${passed}/${passed + failures.length} 项通过，${failures.length} 项失败：`)
  for (const f of failures) console.log(`  - ${f.name}: ${f.detail}`)
  process.exit(1)
}
console.log(`${passed}/${passed} 项通过`)
process.exit(0)
