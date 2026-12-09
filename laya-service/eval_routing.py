"""Calibration and evaluation script for Laya 3-tier routing (LOCAL / CLOUD_FAST / CLOUD_STRONG)."""

from dataclasses import dataclass
from typing import Dict, List, Optional

import app

CLOUD_FAST_THRESHOLD = 0.41
CLOUD_STRONG_THRESHOLD = 0.56


@dataclass(frozen=True)
class EvalCase:
    prompt: str
    expected: str
    history: Optional[List[Dict[str, str]]] = None


EVAL_CASES = [
    # LOCAL: greetings, simple lookups, definitions, summaries, single-step local actions
    EvalCase("hi", "LOCAL"),
    EvalCase("hello there", "LOCAL"),
    EvalCase("thanks!", "LOCAL"),
    EvalCase("good morning", "LOCAL"),
    EvalCase("ok sounds good", "LOCAL"),
    EvalCase("what time is it right now?", "LOCAL"),
    EvalCase("what is today's date?", "LOCAL"),
    EvalCase("open Finder", "LOCAL"),
    EvalCase("open Terminal", "LOCAL"),
    EvalCase("list files in my Desktop folder", "LOCAL"),
    EvalCase("summarize this: Java is a statically typed compiled language.", "LOCAL"),
    EvalCase("define dependency injection in one paragraph", "LOCAL"),
    # CLOUD_FAST: web search, comparisons, moderate coding, multi-step file lookups
    EvalCase("search the web for the latest Spring Boot 4 release notes and summarize key changes", "CLOUD_FAST"),
    EvalCase("look up today's top AI news and cite the sources", "CLOUD_FAST"),
    EvalCase("compare Java records vs Lombok @Value with pros and cons", "CLOUD_FAST"),
    EvalCase("write a Python script that parses a CSV and groups rows by date", "CLOUD_FAST"),
    EvalCase("find all yaml files in this repo and explain what each configures", "CLOUD_FAST"),
    EvalCase("check current Bitcoin and Ethereum prices and summarize the 24h trend", "CLOUD_FAST"),
    EvalCase("write a SQL query to find duplicate emails and delete older rows safely", "CLOUD_FAST"),
    EvalCase("explain how OAuth2 PKCE flow works step by step", "CLOUD_FAST"),
    EvalCase("convert this bash script into clean Python with error handling", "CLOUD_FAST"),
    EvalCase("search the web for macOS launchctl plist examples and show a minimal template", "CLOUD_FAST"),
    EvalCase("review this REST controller design for pagination and filtering best practices", "CLOUD_FAST"),
    EvalCase("draft a concise README section explaining how to start Ollama and FastAPI", "CLOUD_FAST"),
    # CLOUD_STRONG: debugging, architecture, refactoring, deep analysis
    EvalCase("debug why my Spring Boot WebFlux stream hangs when Ollama times out", "CLOUD_STRONG"),
    EvalCase("design a distributed rate limiter for a multi-region API gateway", "CLOUD_STRONG"),
    EvalCase("refactor ChatService to support streaming tool calls and retry on transient 429s", "CLOUD_STRONG"),
    EvalCase("investigate why macOS swaps out an idle Python process and how to keep latency under 200ms", "CLOUD_STRONG"),
    EvalCase("architect an event-driven order processing system with idempotency and dead-letter queues", "CLOUD_STRONG"),
    EvalCase("diagnose a memory leak in a reactive Netty client under high concurrency", "CLOUD_STRONG"),
    EvalCase("design a zero-downtime database schema migration strategy for a 500M row table", "CLOUD_STRONG"),
    EvalCase("debug race condition in concurrent CompletableFuture callbacks updating shared history", "CLOUD_STRONG"),
    EvalCase("analyze trade-offs between Raft consensus and CRDTs for multi-master replication", "CLOUD_STRONG"),
    EvalCase("refactor a monolithic Spring service into bounded contexts without breaking transactions", "CLOUD_STRONG"),
    EvalCase("find the root cause of intermittent TLS handshake failures behind an nginx reverse proxy", "CLOUD_STRONG"),
    EvalCase("design an automated evaluation pipeline for hybrid local-cloud LLM routing", "CLOUD_STRONG"),
]


def classify(p_cloud: float) -> str:
    if p_cloud < CLOUD_FAST_THRESHOLD:
        return "LOCAL"
    if p_cloud < CLOUD_STRONG_THRESHOLD:
        return "CLOUD_FAST"
    return "CLOUD_STRONG"


def main() -> None:
    exact_matches = 0
    local_vs_cloud_matches = 0

    for case in EVAL_CASES:
        res = app.decide(app.DecisionRequest(message=case.prompt, history=case.history))
        p_cloud = res["probabilities"]["CLOUD"]
        predicted = classify(p_cloud)
        exact = predicted == case.expected
        coarse = (predicted == "LOCAL") == (case.expected == "LOCAL")
        exact_matches += int(exact)
        local_vs_cloud_matches += int(coarse)
        marker = "OK  " if exact else ("TIER" if coarse else "MISS")
        print(f"[{marker}] exp={case.expected:12s} got={predicted:12s} P(CLOUD)={p_cloud:.3f} | {case.prompt[:60]}")

    total = len(EVAL_CASES)
    print(f"\nLocal-vs-Cloud accuracy: {local_vs_cloud_matches}/{total} ({100 * local_vs_cloud_matches / total:.1f}%)")
    print(f"Exact 3-tier accuracy:   {exact_matches}/{total} ({100 * exact_matches / total:.1f}%)")


if __name__ == "__main__":
    main()
