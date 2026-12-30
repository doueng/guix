# Thread list and keys

## Sub-features
- Attention sections: Stopped on you, Waiting on you, Sent, Working, Done unread.
- Keyboard navigation (`j`/`k` moving `.list a.row.sel`, `?` help, `Esc` dismiss), hash routes (`location.hash`).
- JetBrains Mono font loading and laptop/phone responsive layout (`detail_layout_e2e.clj`, `thumb_reach_e2e.clj`).

## How to get to it (user POV)
- Open the varv Inbox page on laptop or phone; press `j`/`k` to step through threads without moving focus out of the list.

## Driving it with varv E2E / Chrome
Run `cd projects/varv && snabb test:inbox-keys-e2e` (dispatches real CDP `Input.dispatchKeyEvent` `j`/`k`/`Escape`/`?` against a throwaway controller on a random loopback port).

## Gotchas
- `j` and `k` typed while a composer/input field has focus must insert literal characters, not navigate the thread list.
- Always inject `tailscale-user-login` header in loopback tests; unauthenticated requests land on the login screen (`at-login-screen?`).
