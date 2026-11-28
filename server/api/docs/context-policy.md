# Agent context policy

Agent conversations require at least 64,000 tokens of working context. The 64K minimum is an eligibility requirement, not a cap on a verified larger serving window. MLX uses its verified dynamic model maximum; fixed runners use their actual loaded allocation. Explicit operator limits remain deliberate overrides. Smaller configured budgets and models with a known smaller maximum fail eligibility rather than silently changing the setting.

This minimum follows `MINIMUM_CONTEXT_LENGTH` in NousResearch/hermes-agent, [`agent/model_metadata.py`](https://github.com/NousResearch/hermes-agent/blob/main/agent/model_metadata.py) (MIT; policy observed on 2026-11-08, independently of the pinned compressor snapshot). It is a working-space requirement, not a claim that increasing the window fixes factual mistakes.

Codex Auth uses the live model catalog. KNU Ollama requests send native `num_ctx`, use `/api/show` for the model maximum, and inspect `/api/ps` after completion. A previous fixed 32K allocation must not silently become a 64K capacity claim.

Ollama 0.40.15 MLX is a special case established from its source, not a model-name heuristic: `mlxrunner/client.go` `reportedContextLength` can return a soft recommendation; `mlxrunner/pipeline.go` `Runner.Prepare` enforces the dynamic model maximum and does not use `options.num_ctx` as a hard cap. For a runner explicitly reported as `mlx`, the reported soft recommendation and the dynamic serving maximum are recorded separately; the default working window is that verified maximum. Test reports must not call this a strict 64K server limit. Other runners must report at least the requested allocation after a successful call.

Compression remains enabled at 50% of the selected host budget. Durable original tool records and bounded optional `context_recall` reads remain available; the presence of a remaining cursor does not require reading to the end of a record.

Input capacity is the selected serving window minus the requested output reservation (normally 4,096 tokens). The former 68% input gate has been removed, including active-summary fit checks. Tool schemas, instructions and source content are counted as input; cached input still occupies context. Counts used for preflight packing are estimates, not exact serving token counts. Reports retain actual prompt/evaluation counts separately.

Automatic compression now summarizes bounded evidence fragments into a running
checkpoint instead of re-reading the entire eviction transcript in one model
request. Each request fits 12,000 estimated input tokens, including previous
summary and instructions, with at most 2,048 output tokens. Exact serving sizes
and latency must still be measured. Recent unread fitting tool results remain
raw. Originals, tool arguments, explicit execution state and archive locations
remain separate from the lossy summary.

Prepared checkpoints record the completed-block cursor and running summary
after every successful block. The same task may resume it only after validating
owner/scope, identical original messages and the summary-plan hash. A new task
head is not inferred from arbitrary user input. The bridge deadline is 360
seconds per callback; Ollama's individual summary deadline is still 240 seconds.
There is no total 360-second cap across the whole rolling transaction.

Native Ollama answer generation has independent operational deadlines: up to
600 seconds for first meaningful output, 120 seconds of idle time after actual
text or a valid tool call, and a 900-second total safety ceiling. Empty heartbeat
events do not reset progress. This replaces the old unconditional 240-second
answer deadline which canceled healthy decoding after long prefill. These are
transport time limits, not context-window or input-token caps. Auxiliary bounded
summaries retain their separate 240-second generation deadline.
