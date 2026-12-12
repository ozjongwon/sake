# Example Coding Agent — SAKE Domain Pack

A working example of an agent built on **SAKE** (Secure Agent Kernel Environment).
It demonstrates how a Domain Pack extends the kernel with tools, skills/persona,
and how an agent host wires seams to drive `sake.core-loop/process-turn`.

## What's here

| Path | Purpose |
|---|---|
| `src/sake/coding/pack.clj` | Domain Pack `sake.coding` — manifest + 4 tool declarations |
| `src/sake/example/coding_host.clj` | Agent host — seam wiring, process-turn loop, interactive Ask |
| `test/sake/coding/pack_test.clj` | 12 tests: manifest, declarations, tool execution |
| `test/sake/example/coding_host_test.clj` | 8 tests: response parsing, initial run state |

## Prerequisites

- Clojure CLI 1.12.8, Java 21 (SAKE kernel requirements)
- For live LLM calls: a `DEEPSEEK_API_KEY` environment variable (DeepSeek worked cleanly in the #63 eval; NVIDIA is rate-limited/content-safety-blocked)

## Running the tests (no network needed)

```bash
cd /home/jc/Work/moca

# Example agent tests only
clojure -M:test -e "(require 'sake.coding.pack-test 'sake.example.coding-host-test)
                     (println (select-keys (clojure.test/run-tests 'sake.coding.pack-test 'sake.example.coding-host-test) [:test :pass :fail :error]))"

# Full kernel + example suite
clojure -M:test
# expect {:test 494, :pass 1374, :fail 0, :error 0}
```

## Running in a REPL

```bash
cd /home/jc/Work/moca

# Start a REPL with example paths on the classpath
clojure -M:dev
```

```clojure
;; Load namespaces
user=> (require '[sake.example.coding-host :as host])
nil
user=> (require '[sake.coding.pack :as coding])
nil

;; Inspect the pack
user=> (:id coding/coding-pack)
"sake.coding"
user=> (map :name (:tools coding/coding-pack))
("read_file" "write_file" "grep" "list_dir")
user=> (coding/tool-by-name "write_file")

;; Test response parsing
user=> (host/parse-llm-response "FINAL: hello world")
{:kind :sake.response/FINAL_ANSWER, :answer "hello world"}

user=> (host/parse-llm-response "CALL: coding.read_file {\"path\": \"README.md\"}")
{:kind :sake.response/TOOL_CALL, :call {:id "...", :tool "read_file", :args {:path "README.md"}, :risk :sake.tool/WRITE}, ...}

;; Build an initial context item
user=> (require '[sake.context-manager :as cm])
nil
user=> (def item (cm/make-context-item
              {:id "user-1" :role :user
               :content "List files in examples/coding"
               :trust :sake.trust/USER
               :taint-sources #{}
               :provenance {:source-type :user-input}
               :sensitivity :sake.sensitivity/INTERNAL}))
#'user/item

;; Run the full agent (returns [result rs ctx])
user=> (def [result rs ctx] (host/run-agent [item] "repl-run-1" "user" "default"))
[LLM] calling deepseek-chat (15s timeout)...
#'user/[result rs ctx]
user=> result
"I wrote hello.py..."
user=> (:status rs)
:sake.run/COMPLETED

## Running via CIDER nREPL

Start an nREPL server with CIDER middleware:

```bash
cd /home/jc/Work/moca

clojure -M:nrepl
```

This starts an nREPL server on port 7888 with `cider.nrepl/cider-nrepl-handler` and `cider.pprint/pprint-middleware`.

In Emacs/CIDER:

```elisp
M-x cider-connect
;; Host: 127.0.0.1, Port: 7888
```

Or `M-x cider-jack-in` if you want CIDER to manage the process.

Once connected, the `user` namespace auto-loads with helper functions:

```clojure
user=> (coding-agent "Write hello.py that prints hello world")
[LLM] calling deepseek-chat (15s timeout)...
;=> {:result "I created hello.py...", :run-state #sake.types.RunState{...}, :context [...]}}

user=> (coding-agent)  ; interactive multi-turn loop
SAKE Coding Agent — Interactive Mode
...

user=> (coding-turn "Add goodbye function" ctx)  ; multi-turn with existing ctx
```

## Multi-turn from REPL (context accumulates)

```clojure
;; Continue the conversation — ctx carries prior tool results
user=> (def item2 (cm/make-context-item
              {:id "user-2" :role :user
               :content "Now add a goodbye function to the same file"
               :trust :sake.trust/USER
               :taint-sources #{}
               :provenance {:source-type :user-input}
               :sensitivity :sake.sensitivity/INTERNAL}))
#'user/item2
user=> (def [result2 rs2 ctx2] (host/run-agent (conj ctx item2) "repl-run-1" "user" "default"))
[LLM] calling deepseek-chat (15s timeout)...
#'user/[result2 rs2 ctx2]
```

## Tracing the call path

The agent runs through four seams. Trace them individually:

| Seam | Function | What it does |
|---|---|---|
| `:build-request` | `host/build-request` | Serializes context + tools into LLM prompt |
| `:llm-call` | `host/llm-call` → `provider/complete-deepseek` | Calls DeepSeek API |
| `:dispatch-call` | `host/dispatch-call` → `dispatcher/dispatch` | Validates → authorizes → executes tool |
| `:append-result` | `host/append-result` | Adds tool result to context as UNTRUSTED |

Add a trace print to a seam:

```clojure
user=> (defn traced-build-request [ctx rs]
         (println "[TRACE] build-request: items=" (count ctx))
         (host/build-request ctx rs))
#'user/traced-build-request
```

For full function tracing, add `clojure.tools.trace` to `deps.edn`:

```clojure
{:deps {org.clojure/clojure {:mvn/version "1.12.8"}
        org.clojure/tools.trace {:mvn/version "1.2.0"}}}
```

```clojure
user=> (require '[clojure.tools.trace :as trace])
user=> (trace/trace-vars (var host/build-request)
                         (var host/llm-call)
                         (var host/dispatch-call)
                         (var host/append-result))
```

```

## Running as a standalone agent (requires DEEPSEEK_API_KEY)

```bash
cd /home/jc/Work/moca

export DEEPSEEK_API_KEY="your-deepseek-api-key"

clojure -M:test -m sake.example.coding-host \
  "Create a file called /tmp/sake-hello.clj with a hello-world function"
```

The agent will:
1. Send the prompt + tool definitions to DeepSeek
2. Parse the response (`FINAL:` or `CALL:`)
3. Dispatch tool calls through the SAKE dispatcher (validate → authorize → execute)
4. Prompt you via stdin for `write_file` approvals (`y`/`n`)
5. Loop until a final answer or terminal state

## Interactive multi-turn mode (no args)

```bash
cd /home/jc/Work/moca

export DEEPSEEK_API_KEY="your-deepseek-api-key"

clojure -M:test -m sake.example.coding-host
```

Starts a REPL-style loop:

```
SAKE Coding Agent — Interactive Mode
Type your request, or 'quit' / 'exit' / Ctrl-D to stop.
---

> List files in examples/coding
Agent: ...

> Create a hello-world function in hello.clj
--- APPROVAL REQUIRED ---
Call:  {:id "call-...", :tool "write_file", :args {:path "/tmp/hello.clj", :content "..."}, :risk :sake.tool/WRITE}
Reason: permission-denied
Approve? (y/n): y
Agent: ...

> quit
Goodbye.
```

Context accumulates across turns, so the agent remembers prior tool results.
Type `quit`, `exit`, or press `Ctrl-D` to stop.

## Tool set (all sandboxed)

| Tool | Risk | Operation | Schema |
|---|---|---|---|
| `coding.read_file` | READ_ONLY | :read | `{:path string}` |
| `coding.write_file` | WRITE | :write | `{:path string, :content string}` |
| `coding.grep` | READ_ONLY | :read | `{:pattern string, :path? string}` |
| `coding.list_dir` | READ_ONLY | :read | `{:path? string}` |

## Design decisions

- Pack name: `sake.coding`, tools namespaced `coding.*`
- Code location: `examples/coding/` at repo root (separate from kernel `src/sake/`)
- Host namespace: `sake.example.coding-host`
- LLM provider: DeepSeek (`sake.provider/complete-deepseek`)
- Ask handling: interactive stdin (`y`/`n`)
- Kernel change: `sake.pack-registry/make-tool-declaration` now accepts `:operation` key

## Tests

20 tests total across 2 namespaces, all passing as part of the full suite
(`{:test 494, :pass 1374, :fail 0, :error 0}`).

## Related tickets

- GitHub issue #1 (ozjongwon/sake): "Example coding agent + Domain Pack (SAKE)"
- #98: OpenAI-compatible client library research
- #99: LLM management requirements grilling
