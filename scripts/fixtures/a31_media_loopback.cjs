// The endpoint only binds loopback. No credentials, provider URLs or real footage.
const http2 = require('node:http2');
const fs = require('node:fs');
const directory = process.argv[2];
const server = http2.createSecureServer({
  key: fs.readFileSync(directory + '/test-key.pem'),
  cert: fs.readFileSync(directory + '/test-cert.pem'),
  allowHTTP1: true
});
let sequence = 0;
const sessions = new Map();
server.on('secureConnection', socket => {
  const peer = socket.remotePort;
  sessions.set(peer, 'socket-' + (++sequence) + '-end');
  socket.once('close', () => sessions.delete(peer));
});
server.on('request', (request, response) => {
  const session = sessions.get(request.socket.remotePort);
  if (!session) throw Error('Unidentified TLS connection');
  response.setHeader('x-loopback-peer', session);
  if (request.url === '/wait-headers') {
    fs.writeFileSync(directory + '/waiting-' + request.httpVersionMajor, 'waiting');
    return;
  }
  if (request.url === '/wait-body') {
    response.writeHead(200, {'content-length': '8'});
    response.write('a');
    return;
  }
  if (request.url === '/range' && request.headers.range === 'bytes=2-9') {
    response.writeHead(206, {'content-range': 'bytes 2-9/16', 'content-length': '8'});
    response.end('23456789');
    return;
  }
  response.writeHead(200, {'content-length': '8'});
  response.end('abcdefgh');
});
server.listen(0, '127.0.0.1', () => {
  fs.writeFileSync(directory + '/port', String(server.address().port));
});
