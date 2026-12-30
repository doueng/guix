Public keys and firewall rules for the remote builder (`modules/engstrand/system/{builder,builder-keys,asahi}.scm`, `infra/hetzner.edn`).

- `deploy.pub`: root/prebuild SSH keys (`~/.config/guix-builder/deploy_ed25519`, `~/.ssh/guix-builder.pub`)
- `offload.pub`: laptop offload key (`/etc/guix/offload/id_ed25519.pub`)
- `second-brain.pub`: push key for `modules/engstrand/features/second-brain.scm` (`~/.config/guix-builder/second-brain_ed25519`)
- `host-key.pub`: builder SSH host key (`ssh-keyscan`)
- `builder-signing.pub`: builder `/etc/guix/signing-key.pub`
- `laptop-signing.pub`: laptop `/etc/guix/signing-key.pub`
- `nftables.conf`: builder firewall ruleset
