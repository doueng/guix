// freePort and eventually from test_env.clj, for tests written in Node.
import { createServer } from 'node:net';

export const freePort = () => new Promise((resolve, reject) => {
  const s = createServer();
  s.once('error', reject);
  s.listen(0, '127.0.0.1', () => { const { port } = s.address(); s.close(() => resolve(port)); });
});

const patienceMs = 60000;

export const eventually = async (f) => {
  for (const end = performance.now() + patienceMs; ;) {
    const v = await f();
    if (v || performance.now() > end) return v;
    await new Promise((r) => setTimeout(r, 100));
  }
};
