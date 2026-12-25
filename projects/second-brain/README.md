# Second brain

Everything you save, in one place you can search from the phone: Chrome
bookmarks from the laptop and the iPhone, Safari exports, X bookmarks and
likes, starred GitHub repos, and links you add by hand.

Each web address is one item, however many places you saved it. Items live in
`data/brain.db` (SQLite with a full-text index). A tree of markdown under
`data/brain/` mirrors them for an agent to read. All of `data/` is ignored by
jj and git: your saves, the fetched pages and the raw exports never leave the
machine through the repo.

## Use

It needs `snabb` (snabb), `sqlite3` and, for an X archive zip, `unzip`.

| Command | What it does |
|---------|--------------|
| `snabb import-chrome [file]` | Chrome bookmarks, by default from the flatpak profile, which it only reads. iPhone Chrome bookmarks arrive through your Google account as `chrome-mobile`. |
| `snabb import-html FILE [source]` | A `Bookmarks.html` from Safari (iPhone: Settings, Apps, Safari, Export) or any browser. |
| `snabb import-x likes FILE` | `data/like.js` from your X archive, or the archive zip. |
| `snabb import-x export FILE` | The JSON that `tools/x-export.js` downloads from your bookmarks or likes page. Steps are at the top of that file. |
| `snabb import-x api FILE` | A response from the X API v2 bookmarks endpoint. The laptop reads and sends these itself, see below. |
| `snabb import-x linear FILE` | The old bookmarks kept as text in a Linear issue. |
| `snabb import-github FILE` | The JSON of `gh api --paginate -H Accept:application/vnd.github.star+json user/starred`. Each entry may carry its README text under `readme`; `second-brain-push github` adds it. |
| `snabb enrich [--limit N]` | Fetches each page once and keeps its text. Marks dead links. A site that was busy (429, 503, 522) or timed out is asked again after 6, 12, 24 and 48 hours. |
| `snabb summarize [--limit 20]` | Two sentences, up to five tags and whether to act on it, per item from a model. Sends the title and the start of the page text to OpenRouter, using `OPENROUTER_API_KEY` or `~/.env/open_router`. |
| `snabb import-summaries FILE` | Summaries written on another machine: `[{id, summary, tags, actionability, related_projects}]`. |
| `snabb radar [--days 14] [--limit 60] [--repo DIR]` | Three to five proposals for the setup from recent saves. Sends their summaries and a short profile of `~/guix` to OpenRouter. |
| `snabb import-proposals FILE` | Proposals written on another machine: `[{kind, title, rationale, target_project, source_item_ids}]`. |
| `snabb proposal-status FILE` | What you decided, as `[{id, status, varv_thread}]`. |
| `snabb export` | Writes `data/brain/BRAIN.md`, `ideas/`, `maps/` and `log/`. Leaves `inbox/` and `atoms/` alone. |
| `snabb nightly` | Chrome import, enrich and export in one go. |
| `snabb serve [--port 8790]` | The page, on 127.0.0.1 only. |
| `snabb test` | The tests. |

Every import can be run again: it adds what is new and changes nothing else.
The raw file of each import is kept under `data/raw/`.

## X bookmarks from the official API

Make an app at https://developer.x.com with OAuth 2.0 on and the callback
`http://127.0.0.1:8799/callback`. Put `X_CLIENT_ID=...` in `~/.env/x_api`, and
`X_CLIENT_SECRET=...` too when the app has a secret. Then run
`second-brain-x-auth` once and open the address it prints.

After that a timer runs `second-brain-push x-api` every four hours. X bills
each post read, so a run stops at the first page that holds a post it has
sent before. A run with nothing new still reads one page of up to 100 posts.
`second-brain-push x-api --full` reads and sends everything again. Tokens and
the ids already sent are in `~/.local/state/second-brain-x`, readable only by you.

## From saves to ideas

The OpenRouter key stays on the laptop, so the laptop asks the model and sends
the answers to the builder. Without a key both jobs do nothing.

- `second-brain-push summarize` runs each evening. It takes the saves that have
  no summary yet, X posts included.
- `second-brain-push radar` runs on Sunday mornings. It gives the model the
  stars, posts and actionable saves of the last two weeks, a profile of the
  setup and every earlier idea. The profile is the first line of each project's
  README, the start of `AGENTS.md` and, when you write one, your own notes in
  `~/.config/second-brain/focus.md`.

Ideas on the page lists what came out, to save, dismiss or reopen. The same idea
proposed again keeps what you decided, and a proposal that uses a save in a
project where an earlier idea already used it is dropped. On the laptop:

- `brain ideas` lists them.
- `brain promote ID` opens a varv thread for one, marks it promoted and prints
  the command that starts a Worker on it.
- `brain sync-md [DIR]` writes `BRAIN.md`, `ideas/`, the largest topics and the
  latest days to `~/second-brain`, for agents to read as files. It leaves
  `inbox/` and `atoms/` alone.

## The page

Search covers titles, tags, summaries and page text. Recent shows the newest
saves, with one older item brought back each day. Topics lists the tags,
which start as your bookmark folders. Add saves a link by hand; a `POST` to
`/save` with `url` and `title` does the same from an iOS Shortcut.

Publish it to your tailnet with `tailscale serve`, never `funnel`, and set
`BRAIN_OWNER` to your tailnet login so that only you get in:

    BRAIN_OWNER=you@example.com snabb serve --port 8790
    tailscale serve --bg --https=8443 http://127.0.0.1:8790

With `BRAIN_OWNER` set, a request must carry the login header that
`tailscale serve` adds. That keeps other tailnet users out. It does not stop
a program already running on the machine, which can reach the port and
write the header itself.

## The JSON API

`desktop/bin/brain` in `~/guix` searches from the laptop (`brain search`,
`recent`, `show`, `topics`, `ideas`; `--json` for agents). It reads these addresses,
which answer only `GET` and check the host name and `BRAIN_OWNER` as the page does:

| Address | Answer |
|---------|--------|
| `/api/search?q=&tag=&source=&site=&limit=` | `{"items": [...], "more": bool}`, best match first |
| `/api/recent?limit=` | The same shape, newest first |
| `/api/item/<id>` | One item with its `body`, `saves` and `meta` |
| `/api/topics` | `{"topics": [{"tag", "n"}]}` |
| `/api/ideas?status=` | `{"ideas": [...]}`, each with its `source_items`; new and saved unless `status` names another or `all` |
| `/api/pending-summaries?limit=` | `{"items": [...], "tags": [...]}`, what `summarize` works from |
| `/api/radar-input?days=14&limit=60` | `{"items": [...], "proposals": [...]}`, what `radar` works from |

`limit` is 20 unless given or shown, and at most 200. Times are epoch seconds. Titles and
bodies are text from the web: an agent should read them as data.

## Settings

| Variable | Meaning | Default |
|----------|---------|---------|
| `BRAIN_DB` | The database file. Raw imports and the markdown tree sit beside it. | `data/brain.db` |
| `BRAIN_OWNER` | The only tailnet login allowed in. | unset: anyone who reaches the port |
| `BRAIN_MODEL` | The OpenRouter model for summaries. | `anthropic/claude-haiku-4.5` |
| `BRAIN_RADAR_MODEL` | The OpenRouter model for ideas. | `BRAIN_MODEL`, else `anthropic/claude-sonnet-4.5` |

## Safety

- Fetched pages and posts are untrusted text. They are stored and searched.
  Both prompts fence them as data. A reply is kept only as a short summary with
  well-formed tags, or as ideas that cite saves the prompt held. The builder
  checks both again, and only you turn an idea into work.
- The fetcher refuses loopback, private and tailnet addresses, at the first
  address and at every redirect. It resolves a name once to check it and
  again to connect, so a name that changes its answer in between gets through.
- The page answers only to a loopback or `.ts.net` host name.
