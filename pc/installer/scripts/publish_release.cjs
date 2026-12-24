// 创建 GitHub release 并上传资产。先以草稿创建，全部资产传完再公开。
// 用法：<token 管道> | node publish_release.cjs <tag> <标题> <notes.md> <资产>...
// token 从 stdin 读，绝不写盘、绝不打印。
const fs = require('fs');
const https = require('https');
const path = require('path');

const REPO = 'Purewo/CyberStream';
const [tag, name, notesFile, ...assets] = process.argv.slice(2);
if (!assets.length) { console.error('usage: publish_release.cjs <tag> <title> <notes.md> <asset>...'); process.exit(1); }
const token = fs.readFileSync(0, 'utf8').trim();
if (!token) { console.error('no token on stdin'); process.exit(1); }

function call(method, hostname, urlPath, type, body) {
  return new Promise((resolve, reject) => {
    const r = https.request({
      method, hostname, path: urlPath,
      headers: {
        Authorization: `token ${token}`,
        Accept: 'application/vnd.github+json',
        'User-Agent': 'cyberstream-release',
        'Content-Type': type,
        'Content-Length': Buffer.byteLength(body),
      },
    }, (res) => {
      const chunks = [];
      res.on('data', (c) => chunks.push(c));
      res.on('end', () => {
        const text = Buffer.concat(chunks).toString();
        if (res.statusCode >= 300) reject(new Error(`${method} ${urlPath}: HTTP ${res.statusCode} ${text.slice(0, 500)}`));
        else resolve(JSON.parse(text));
      });
    });
    r.on('error', reject);
    r.end(body);
  });
}

(async () => {
  const release = await call('POST', 'api.github.com', `/repos/${REPO}/releases`, 'application/json',
    JSON.stringify({ tag_name: tag, name, body: fs.readFileSync(notesFile, 'utf8'), draft: true, prerelease: false }));
  console.log(`draft created: id=${release.id}`);
  for (const file of assets) {
    const asset = await call('POST', 'uploads.github.com',
      `/repos/${REPO}/releases/${release.id}/assets?name=${encodeURIComponent(path.basename(file))}`,
      'application/octet-stream', fs.readFileSync(file));
    console.log(`uploaded: ${asset.name} state=${asset.state} size=${asset.size}`);
  }
  const live = await call('PATCH', 'api.github.com', `/repos/${REPO}/releases/${release.id}`, 'application/json',
    JSON.stringify({ draft: false }));
  console.log(`published: ${live.html_url}`);
})().catch((e) => { console.error(e.message); process.exit(1); });
