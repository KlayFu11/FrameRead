import { cp, mkdir, readFile, realpath, writeFile } from 'node:fs/promises'
import { basename, dirname, isAbsolute, relative, resolve, sep } from 'node:path'
import { pathToFileURL } from 'node:url'

export async function packageExtension({ source, destination, apiBase }) {
  const api = new URL(apiBase)
  if (api.protocol !== 'http:' || api.hostname !== '127.0.0.1' || api.username || api.password ||
      api.pathname !== '/' || api.search || api.hash) {
    throw new Error('API base must be a loopback HTTP origin without credentials, path or query')
  }
  const sourcePath = await realpath(source)
  const parent = await realpath(dirname(resolve(destination)))
  const destinationPath = resolve(parent, basename(destination))
  const inside = relative(sourcePath, destinationPath)
  const ancestor = relative(destinationPath, sourcePath)
  const outside = path => isAbsolute(path) || path === '..' || path.startsWith(`..${sep}`)
  if (!inside || !outside(inside) || !outside(ancestor)) {
    throw new Error('Output must be separate from the extension source')
  }
  // 使用全新目录，避免覆盖用户的源码或已加载的扩展产物。
  await mkdir(destinationPath)
  await cp(sourcePath, destinationPath, {
    recursive: true,
    filter: path => !['tests', 'README.md', 'package.json'].includes(basename(path))
  })
  const manifestPath = resolve(destinationPath, 'manifest.json')
  const manifest = JSON.parse(await readFile(manifestPath, 'utf8'))
  manifest.host_permissions = [`${api.origin}/*`]
  await writeFile(manifestPath, JSON.stringify(manifest, null, 2) + '\n', 'utf8')
  await writeFile(resolve(destinationPath, 'lib/config.js'),
    `export const API_BASE = '${api.origin}'\n`, 'utf8')
  return { destination: destinationPath, apiBase: api.origin }
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  const [destination, apiBase] = process.argv.slice(2)
  if (!destination || !apiBase) {
    console.error('Usage: node scripts/package-extension.mjs OUTPUT_DIRECTORY http://127.0.0.1:PORT')
    process.exitCode = 2
  } else {
    try {
      const result = await packageExtension({
        source: resolve(import.meta.dirname, '../extension'), destination, apiBase
      })
      console.log(JSON.stringify(result))
    } catch (error) {
      console.error(error.message)
      process.exitCode = 1
    }
  }
}
