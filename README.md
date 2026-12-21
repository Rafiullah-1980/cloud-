# Phone Cloud v2.1

One Android app, two modes. Install it on every phone.

- **Hub**: runs the server (task queue, job splitter, shared files, shared key/value database, dashboard).
- **Worker**: takes tasks from the hub, runs them, sends results back.

## Quick start

1. All phones on the same network (same WiFi, or workers connected to the hub phone's hotspot).
2. Hub phone: choose Hub, set a token, tap Start hub. Note the address shown.
3. Worker phones: choose Worker, same token, "Find hub automatically" or "Use WiFi gateway", then Start worker.
4. On the hub tap "Send test job" and watch the dashboard: `http://HUB-IP:8000/?token=YOUR-TOKEN`.

The dashboard shows every worker (state, speed, free RAM, battery, current task), every job with a progress bar and
recent tasks. Buttons: Pause/Resume and Send work here (per worker), Open/Cancel (per job), Cancel (per task), and a
Send work box with a Run on drop-down and examples. To check the version open `http://HUB-IP:8000/ping?token=T`: it must say 2.1.

## What is automatic in v2

| Feature | How it works |
|---|---|
| Speed test | Each worker benchmarks itself at start (and every 15 min) and reports speed, cores, free RAM, battery, charging. |
| Smart assignment | Heavy tasks go to fast phones first, light tasks to weak ones. A weak phone leaves a clearly heavy task for a stronger phone (for up to 20 s). |
| Automatic chunk size | For jobs, the hub cuts pieces while workers pull. Each phone gets a piece sized to run about 8 s on it, learned from its past results. The first piece is a short probe, later pieces grow at most 8x per step, pieces shrink near the end so everyone finishes together. |
| Heartbeats | A running worker sends "still working" every 3 s. A task goes back to the queue only after 15 s of silence, so a slow phone is never mistaken for a dead one. |
| Slow-worker rescue | If the queue is empty and a slow phone is still working on a task, an idle faster phone starts the same task. First result wins, the other phone is told to stop. |
| Automatic combine | When all pieces are done the hub combines them: sum, count, min, max, list, concat, join, merge. |
| RAM awareness | Tasks with `mem_mb` only go to phones with enough free RAM. Jobs with `mem_per_unit_kb` get smaller pieces on low-RAM phones. A worker that runs out of memory reports it and the hub splits that piece in two and retries. A piece lost twice (for example the app was killed) is also split. |
| Battery policy | A worker pauses itself below a battery percent you set (default 15%) unless charging, optionally works only while charging. The hub also refuses work for phones below 10%. |
| Multi-core | `sum_range` and `count_primes` use all CPU cores of a phone. |
| Retries | A failed task is retried up to 3 times, preferably on another phone. A phone that fails 3 tasks in a row rests for 60 s. |
| Priorities, cancel, pause | Higher `priority` first. Cancel any task or job. Pause or resume a worker from the dashboard. |
| Cleanup | Finished data older than 24 h is removed automatically. |
| Run on one phone | Add `"only":"WORKER-NAME"` (or a list, `"only":["A","B"]`) to any task or job. In the dashboard use the **Run on** drop-down or the **Send work here** button on a worker row. |
| Hub also works | Tick "Hub also runs tasks" on the hub screen and restart the hub: the hub phone then computes tasks like any worker. |

## Job types (the hub splits these by itself)

| Type | Input | Default combine |
|---|---|---|
| `sum_range` | `a`, `b` | sum |
| `count_primes` | `a`, `b` | sum |
| `word_count` | `items` (list of strings) | sum |
| `hash_items` | `items` (list of strings) | concat (list of sha256) |
| `js_map` | `items`, `code` with `function run(item, index)` | concat (list of results, in order) |
| `js_range` | `a`, `b`, `code` with `function run(lo, hi)` | sum |

Options for jobs: `reducer`, `priority`, `min_chunk`, `max_chunk`, `mem_per_unit_kb`, `unit_ms` (hint: how many ms one item
takes on a fast phone, makes the first piece better sized), `timeout_s`, `join_sep`, and `parts` (cut into exactly that many
equal pieces instead of automatic sizes).

## Single tasks

`echo`, `hash_text`, `word_count` (with `text`), `sleep` (with `ms`), and `js` (with `code` defining `function run(input)` and `input`).
Control fields for any task: `priority`, `weight` (how heavy, default 1), `needs`, `mem_mb`, `only` (worker name),
`timeout_s`, `max_attempts`.

## JavaScript tasks

JavaScript runs in Android's built-in WebView engine with network and file access switched off. It must be synchronous
(no promises). Numbers are JavaScript numbers, so integers above 9e15 lose precision. A task that runs longer than its
`timeout_s` (default 300 for jobs, 120 for single tasks) is killed.

**Security:** anyone who has your token can run code on every worker phone that allows JavaScript. Use a long token and a
private network, or untick "Allow JavaScript tasks" on the workers.

## API (header `X-Token: <token>` or `?token=<token>`)

| Method | Path | What |
|---|---|---|
| GET | /status | everything the dashboard shows |
| POST | /jobs | create a job `{"type":"sum_range","a":0,"b":100000000}` |
| GET | /jobs, /jobs/ID | list / progress, per-worker contribution and combined result |
| POST | /jobs/ID/cancel | cancel a job |
| POST | /tasks | add a single task |
| GET | /tasks, /tasks/ID | list / status and result |
| POST | /tasks/ID/cancel | cancel a task |
| GET | /workers | list workers |
| POST | /workers/NAME/pause, /resume | stop or allow a worker |
| GET | /tasks/next | (worker) pull work. Headers X-Worker, X-Speed, X-Cores, X-Ram-Free, X-Battery, X-Charging, X-Caps, X-Paused |
| POST | /tasks/ID/heartbeat, /result, /fail | (worker) |
| GET, POST, PUT | /files, /files/NAME | shared files |
| GET, PUT, POST | /db/KEY | shared JSON values |
| POST | /clear | delete finished tasks and jobs |

Examples:

    curl -X POST "http://HUB:8000/jobs?token=T" -d '{"type":"count_primes","a":0,"b":200000000}'
    curl -X POST "http://HUB:8000/jobs?token=T" -d '{"type":"js_map","code":"function run(x){return x*x}","items":[1,2,3,4,5]}'
    curl "http://HUB:8000/jobs/JOBID?token=T"

## Limits

- A single task that cannot be cut (one big indivisible computation) runs on one phone, the best one available.
- RAM is not shared between phones. The total usable memory is the sum of what each phone holds for its own piece.
- The hub is one phone: if it stops, the cloud stops. Running jobs continue after a hub restart (workers' lost tasks are re-queued).
- Everyone with the token has full access.

## Build

Push to GitHub. The Actions workflow "Build APK" builds it. Download artifact `PhoneCloud-APK` from the finished run.
Installing v2 over v1 is fine: old queued tasks are dropped, the shared key/value data is kept.
