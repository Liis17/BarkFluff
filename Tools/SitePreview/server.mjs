import { createServer } from 'node:http'
import { readFile } from 'node:fs/promises'

const files = new Map()
for (const path of ['/', '/orbit', '/poster', '/chat']) {
  files.set(path, ['index.html', 'text/html; charset=utf-8'])
}
for (const branch of ['master', 'dev', 'nightly']) {
  const channel = branch === 'master' ? 'release' : branch
  const source = branch === 'master' ? 'main' : branch
  const icon = branch === 'master' ? 'ic_launcher_glyph_master' : 'launcher_' + branch
  files.set('/' + branch + '.png', [`../../Android/Barkfluff.Client.Android/app/src/${source}/res/drawable-nodpi/${icon}.png`, 'image/png'])
  files.set('/' + branch + '.webp', [`../../Backend/Barkfluff.WebServer/files/channel-${channel}.webp`, 'image/webp'])
}

createServer(async (req, res) => {
  const path = req.url.split('?')[0]
  try {
    if (path === '/api/versions') {
      const upstream = await fetch('https://barkfluff.com/api/versions', { signal: AbortSignal.timeout(5000) })
      if (!upstream.ok) return res.writeHead(502).end()
      const versions = await upstream.json()
      return res.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify(versions))
    }
    if (!files.has(path)) return res.writeHead(404).end()
    const [file, type] = files.get(path)
    const data = await readFile(new URL(file, import.meta.url))
    res.writeHead(200, { 'Content-Type': type }).end(data)
  } catch {
    res.writeHead(502).end()
  }
}).listen(4179, '127.0.0.1')
