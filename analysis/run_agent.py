"""Runs Claude Code on the ALEXANDRIA agent cases (written by changeimpact.AlexandriaAgentCases) and keeps every answer.

Two conditions per query: 'pure' (the project copy and the seed method) and 'context' (the same plus the tool's
report). Each run happens inside the case's project/ folder, a copy without .git, with read-only tools only:
  --tools Read,Grep,Glob, --allowedTools Read Grep Glob, --permission-mode dontAsk, --restricted (file tools stay in
  the folder), --safe-mode and --strict-mcp-config (no CLAUDE.md, memories, plugins or MCP servers),
  --system-prompt (replaces Claude Code's own), --json-schema (fixed answer format), --no-session-persistence.

Prompts are read from <prompts-dir>: system.txt, pure.txt, context.txt and schema.json. In pure.txt and context.txt,
{{seed}} is replaced by the case's seed.txt and, in context.txt, {{report}} by its report.txt.

For each run, <runs-dir>/<case>/<condition>/<rep>/ gets trajectory.jsonl (the agent's steps, stream-json), answer.json
(the structured answer) and meta.json (versions, prompt hashes, time, tokens, isolation check). A run whose
answer.json exists is skipped, so the script can be stopped and started again. It stops when Claude Code reports a
usage limit. Runs alternate conditions within each case, so a change in Claude Code or the model during a long run
affects both conditions alike.

Usage: python analysis/run_agent.py <queries-csv> <cases-dir> <prompts-dir> <runs-dir>
         [--cases id,id] [--limit N] [--conditions pure,context] [--reps 1] [--model claude-opus-5-5] [--effort medium]
"""
import argparse, csv, datetime, hashlib, json, os, subprocess, sys

ALLOWED_TOOLS = ["Read", "Grep", "Glob"]
# How Claude Code returns the --json-schema answer: not exploration, so neither a problem nor a counted tool call
ANSWER_TOOL = "StructuredOutput"
LIMIT_MARKERS = ("usage limit", "rate limit", "rate_limit", "session limit", "weekly limit", "limit reached", "hit your limit")


def sha(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()[:16]


def read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


def build_prompt(template, case_dir):
    prompt = template.replace("{{seed}}", read(os.path.join(case_dir, "seed.txt")))
    if "{{report}}" in prompt:
        prompt = prompt.replace("{{report}}", read(os.path.join(case_dir, "report.txt")))
    return prompt


def isolation_problems(events, project):
    """Tool calls that are not read-only tools or that point outside the project copy."""
    problems = []
    root = os.path.normcase(os.path.realpath(project))
    for event in events:
        if event.get("type") != "assistant":
            continue
        for block in event.get("message", {}).get("content", []):
            if block.get("type") != "tool_use":
                continue
            name, args = block.get("name"), block.get("input", {})
            if name == ANSWER_TOOL:
                continue
            if name not in ALLOWED_TOOLS:
                problems.append(f"tool {name}")
                continue
            for key in ("file_path", "path"):
                if key in args and args[key]:
                    target = os.path.normcase(os.path.realpath(os.path.join(project, args[key])))
                    if os.path.commonpath([root, target]) != root:
                        problems.append(f"{name} outside the copy: {args[key]}")
    return problems


def exploration_calls(events):
    """Tool calls the agent made to explore the project (the answer tool does not count)."""
    return sum(1 for e in events if e.get("type") == "assistant"
               for b in e.get("message", {}).get("content", [])
               if b.get("type") == "tool_use" and b.get("name") != ANSWER_TOOL)


def run_once(prompt, system, schema, project, args):
    command = ["claude", "-p", "--model", args.model, "--effort", args.effort,
               "--tools", ",".join(ALLOWED_TOOLS), "--allowedTools", *ALLOWED_TOOLS, "--permission-mode", "dontAsk",
               "--restricted", "--safe-mode", "--strict-mcp-config", "--no-session-persistence",
               "--system-prompt", system, "--json-schema", schema,
               "--output-format", "stream-json", "--verbose"]
    started = datetime.datetime.now()
    # The prompt goes through stdin, so it does not show up in the process list
    done = subprocess.run(command, input=prompt, capture_output=True, text=True, encoding="utf-8", cwd=project)
    return done, (datetime.datetime.now() - started).total_seconds(), started


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("queries"); parser.add_argument("cases_dir"); parser.add_argument("prompts_dir")
    parser.add_argument("runs_dir")
    parser.add_argument("--cases", default="", help="comma-separated case ids (default: all)")
    parser.add_argument("--limit", type=int, default=0, help="at most N cases, in file order (0 = all)")
    parser.add_argument("--conditions", default="pure,context")
    parser.add_argument("--reps", type=int, default=1)
    parser.add_argument("--model", default="claude-opus-5-5")
    parser.add_argument("--effort", default="medium")
    args = parser.parse_args()

    system = read(os.path.join(args.prompts_dir, "system.txt"))
    schema = json.dumps(json.loads(read(os.path.join(args.prompts_dir, "schema.json"))))
    templates = {c: read(os.path.join(args.prompts_dir, f"{c}.txt")) for c in args.conditions.split(",")}
    unfinished = [name for name, text in [("system.txt", system), *((f"{c}.txt", t) for c, t in templates.items())]
                  if "TODO" in text]
    if unfinished:
        print("Prompts still have TODO: " + ", ".join(unfinished))
        return 1
    version = subprocess.run(["claude", "--version"], capture_output=True, text=True).stdout.strip()

    queries = list(csv.DictReader(open(args.queries, encoding="utf-8")))
    if args.cases:
        wanted = set(args.cases.split(","))
        queries = [q for q in queries if q["case_id"] in wanted]
    if args.limit:
        queries = queries[:args.limit]

    for q in queries:
        case_dir = os.path.join(args.cases_dir, q["case_id"])
        project = os.path.join(case_dir, "project")
        for rep in range(1, args.reps + 1):
            for condition, template in templates.items():
                out = os.path.join(args.runs_dir, q["case_id"], condition, str(rep))
                if os.path.exists(os.path.join(out, "answer.json")):
                    continue
                prompt = build_prompt(template, case_dir)
                print(f"{q['case_id']} {condition} {rep} ...", end=" ", flush=True)
                done, seconds, started = run_once(prompt, system, schema, project, args)

                events = []
                for line in done.stdout.splitlines():
                    try:
                        events.append(json.loads(line))
                    except json.JSONDecodeError:
                        pass
                result = next((e for e in reversed(events) if e.get("type") == "result"), {})
                text = (done.stdout + done.stderr).lower()
                if result.get("is_error") or done.returncode != 0 or not result:
                    # The plan limit comes back as HTTP 429 ("You've hit your session limit · resets ...")
                    if result.get("api_error_status") == 429 or any(m in text for m in LIMIT_MARKERS):
                        print("usage limit reached; stopping (run again later to continue)")
                        return
                    if "authentication_failed" in text or "failed to authenticate" in text:
                        print("Claude Code is not logged in; stopping (log in with 'claude auth login' and run again)")
                        return
                    os.makedirs(out, exist_ok=True)
                    with open(os.path.join(out, "error.txt"), "w", encoding="utf-8") as f:
                        f.write(f"exit {done.returncode}\n{done.stderr}\n{done.stdout[-5000:]}")
                    print(f"failed (exit {done.returncode}), see error.txt")
                    continue

                os.makedirs(out, exist_ok=True)
                with open(os.path.join(out, "trajectory.jsonl"), "w", encoding="utf-8") as f:
                    f.write(done.stdout)
                answer = result.get("structured_output")
                if answer is None:  # older versions return the JSON as the result text
                    try:
                        answer = json.loads(result.get("result", ""))
                    except json.JSONDecodeError:
                        answer = {"unparsed": result.get("result", "")}
                problems = isolation_problems(events, project)
                tools = exploration_calls(events)
                meta = {
                    "case_id": q["case_id"], "condition": condition, "rep": rep, "claude_code": version,
                    "model": args.model, "effort": args.effort, "started": started.isoformat(timespec="seconds"),
                    "seconds": round(seconds, 1), "num_turns": result.get("num_turns"), "tool_calls": tools,
                    "usage": result.get("usage"), "total_cost_usd": result.get("total_cost_usd"),
                    "system_prompt_sha": sha(system), "prompt_template_sha": sha(template), "prompt_sha": sha(prompt),
                    "schema_sha": sha(schema), "isolation_problems": problems, "valid": not problems,
                }
                with open(os.path.join(out, "meta.json"), "w", encoding="utf-8") as f:
                    json.dump(meta, f, indent=2)
                with open(os.path.join(out, "answer.json"), "w", encoding="utf-8") as f:
                    json.dump(answer, f, indent=2, ensure_ascii=False)
                print(f"{seconds:.0f}s, {tools} tool calls" + (f", INVALID: {problems}" if problems else ""))


if __name__ == "__main__":
    sys.exit(main())
