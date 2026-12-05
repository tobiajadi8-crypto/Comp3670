// Run after compiling: node tests/methods_test.js
const {spawn} = require('child_process');
const http = require('http');
const net = require('net');
const fs = require('fs');
const path = require('path');
const assert = require('assert');
const tmp = fs.mkdtempSync(path.join(process.cwd(), 'http-methods-'));
const root = path.join(tmp, 'www');
fs.mkdirSync(root); fs.mkdirSync(path.join(root, 'docs'));
fs.writeFileSync(path.join(root, 'index.html'), 'abcdefghij');
// Select a free port before starting the server.
const listener = net.createServer();
listener.listen(0, '127.0.0.1', () => {
  const port = listener.address().port;
  listener.close(() => run(port));
});
async function run(port) {
  const config = path.join(tmp, 'server.properties');
  fs.writeFileSync(config, `port=${port}\ndocument_root=${root.replace(/\\/g, '/')}\n`);
  const server = spawn('java', ['-cp', path.resolve('out'), 'server.HttpServer', config]);
  let logs = ''; server.stdout.on('data', b => logs += b);
  server.stderr.on('data', b => logs += b);
  const request = (method, url, headers = {}, body = '') => new Promise((resolve, reject) => {
    const req = http.request({host:'127.0.0.1', port, method, path:url, headers}, res => {
      const chunks = []; res.on('data', b => chunks.push(b));
      res.on('end', () => resolve({status:res.statusCode, headers:res.headers, body:Buffer.concat(chunks).toString()}));
    }); req.on('error', reject); req.end(body);
  });
  try {
    for (let i=0; i<100 && !logs.includes('Serving '); i++) await new Promise(r => setTimeout(r, 100));
    if (!logs.includes('Serving ')) throw new Error('Server did not start: ' + logs);
    let r = await request('GET', '/'); assert.equal(r.status, 200); assert.equal(r.body, 'abcdefghij');
    const etag = r.headers.etag;
    r = await request('HEAD', '/'); assert.equal(r.status, 200); assert.equal(r.body, ''); assert.equal(r.headers['content-length'], '10');
    r = await request('GET', '/', {'If-None-Match':etag}); assert.equal(r.status, 304); assert.equal(r.body, '');
    r = await request('GET', '/docs'); assert.equal(r.status, 301); assert.equal(r.headers.location, '/docs/');
    r = await request('GET', '/missing'); assert.equal(r.status, 404);
    r = await request('PUT', '/'); assert.equal(r.status, 405);
    r = await request('GET', '/', {Range:'bytes=2-5'}); assert.equal(r.status, 206); assert.equal(r.body, 'cdef'); assert.equal(r.headers['content-range'], 'bytes 2-5/10');
    r = await request('GET', '/', {Range:'bytes=-3'}); assert.equal(r.body, 'hij');
    r = await request('GET', '/', {Range:'bytes=30-40'}); assert.equal(r.status, 416);
    r = await request('POST', '/uploads', {'Content-Type':'application/x-www-form-urlencoded'}, 'name=Alice'); assert.equal(r.status, 200);
    assert.equal(fs.readFileSync(path.join(root, 'uploads', fs.readdirSync(path.join(root, 'uploads'))[0]), 'utf8'), 'name=Alice');
    await new Promise(r => setTimeout(r, 100));
    assert.match(logs, /127\.0\.0\.1 - - \[.+\] "GET \/ HTTP\/1\.1" 200 10/);
    assert.match(logs, /"HEAD \/ HTTP\/1\.1" 200 0/);
    console.log('Methods, caching, ranges, uploads and access log: passed');
  } catch (e) { console.error(e); process.exitCode = 1; }
  finally {
    server.kill();
    server.stdout.destroy(); server.stderr.destroy(); server.unref();
    fs.rmSync(tmp, {recursive:true, force:true});
  }
}
