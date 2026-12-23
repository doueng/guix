// freePort, eventually, and portal-free D-Bus helpers from test_env.clj, for Node tests.
import { spawn } from 'node:child_process';
import { chmodSync, existsSync, mkdirSync, readdirSync, rmSync, symlinkSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:net';
import { join } from 'node:path';

export const freePort = () => new Promise((resolve, reject) => {
  const s = createServer();
  s.once('error', reject);
  s.listen(0, '127.0.0.1', () => { const { port } = s.address(); s.close(() => resolve(port)); });
});

const patienceMs = 60000;

export const eventually = async (f, ms = patienceMs) => {
  for (const end = performance.now() + ms; ;) {
    const v = await f();
    if (v || performance.now() > end) return v;
    await new Promise((r) => setTimeout(r, 100));
  }
};

export const isPortalService = (name) => /^org\.freedesktop\.(impl\.)?portal\..*\.service$/.test(name);

export const writePortalFreeDbusConfig = (dir, { flatpakPortal = false } = {}) => {
  const services = join(dir, 'dbus', 'services');
  const config = join(dir, 'dbus', 'session.conf');
  rmSync(services, { recursive: true, force: true });
  mkdirSync(services, { recursive: true });
  const dataDirs = (process.env.XDG_DATA_DIRS || '/usr/local/share:/usr/share').split(':').filter(Boolean);
  const seen = new Set();
  for (const d of dataDirs) {
    const sd = join(d, 'dbus-1', 'services');
    if (!existsSync(sd)) continue;
    for (const name of readdirSync(sd).sort()) {
      if (!name.endsWith('.service') || seen.has(name)) continue;
      seen.add(name);
      if (isPortalService(name) && !(flatpakPortal && name === 'org.freedesktop.portal.Flatpak.service')) continue;
      symlinkSync(join(sd, name), join(services, name));
    }
  }
  writeFileSync(config, `<!DOCTYPE busconfig PUBLIC "-//freedesktop//DTD D-Bus Bus Configuration 1.0//EN"
 "http://www.freedesktop.org/standards/dbus/1.0/busconfig.dtd">
<busconfig>
  <type>session</type>
  <keep_umask/>
  <listen>unix:tmpdir=/tmp</listen>
  <auth>EXTERNAL</auth>
  <servicedir>${services}</servicedir>
  <policy context="default">
    <allow send_destination="*" eavesdrop="true"/>
    <allow eavesdrop="true"/>
    <allow own="*"/>
  </policy>
</busconfig>
`);
  return config;
};

export const startPortalFreeDbus = async (dir, { flatpakPortal = false, runtime } = {}) => {
  const rt = runtime || join(dir, 'run');
  mkdirSync(rt, { recursive: true });
  chmodSync(rt, 0o700);
  const config = writePortalFreeDbusConfig(dir, { flatpakPortal });
  const socket = join(dir, 'bus');
  const address = `unix:path=${socket}`;
  const env = { ...process.env, XDG_RUNTIME_DIR: rt };
  delete env.DBUS_SESSION_BUS_ADDRESS;
  const proc = spawn('dbus-daemon', [`--config-file=${config}`, '--nofork', `--address=${address}`], {
    env, stdio: 'ignore',
  });
  const ok = await eventually(() => existsSync(socket), 10000);
  if (!ok) {
    proc.kill('SIGTERM');
    throw new Error(`portal-free dbus-daemon failed to bind ${socket}`);
  }
  return { proc, address, socket, config, runtime: rt };
};
