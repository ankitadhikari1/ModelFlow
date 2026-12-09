import threading
import time
from typing import Dict, List, Optional

from fastapi import FastAPI, HTTPException
from pydantic import BaseModel
import laya

app = FastAPI(title="Laya Decision Service")

# Initialize Laya once. Pinned to CPU: it is a small encoder (~0.2 s per call), and the GPU is
# shared with Ollama on this machine, where Laya's scores for the same message were seen to vary
# (e.g. "hi" scored P(CLOUD) 0.51 on a fresh service vs 0.25 later).
agent = laya.Agent(device="cpu")

QUESTIONS = {
    "model": {
        "type": "choice",
        "instructions": (
            "Choose which language model should answer "
            "the user's request."
        ),
        "criteria": {
            "LOCAL": (
                "Use a local language model for greetings, casual chat, "
                "acknowledgements, definitions, simple factual questions, "
                "short summaries, basic programming syntax, and single-step "
                "local actions like checking the time or opening an app."
            ),
            "CLOUD": (
                "Use a cloud language model for complex reasoning, multi-step "
                "programming or refactoring, difficult debugging, system "
                "architecture, web research synthesis, multi-step file or shell "
                "workflows, and follow-up questions on complex tasks."
            ),
        },
    },
    "complexity": {
        "type": "choice",
        "instructions": (
            "Classify the reasoning, coding, and tool-orchestration "
            "complexity of the user's request."
        ),
        "criteria": {
            "SIMPLE": (
                "A self-contained, straightforward request that can be "
                "answered directly or with a single simple action."
            ),
            "COMPLEX": (
                "Requires deep reasoning, multi-step problem solving, "
                "debugging, architecture design, or synthesizing multiple sources."
            ),
        },
    },
}

MEMORY_QUESTIONS = {
    "save": {
        "type": "choice",
        "instructions": (
            "Read the original user message and decide whether it directly states "
            "information about the user that is useful across future conversations. "
            "Choose SKIP when permanence or future relevance is unclear."
        ),
        "criteria": {
            "SAVE": (
                "A clearly stated identity detail, standing preference, recurring "
                "workflow, or ongoing goal. Examples: My name is Avery. I always "
                "prefer short answers. From now on, use Python for code examples."
            ),
            "SKIP": (
                "A greeting, question, one-off instruction, temporary state, current "
                "task, quoted example, secret, or inferred preference. Examples: "
                "What is Java? Keep this answer short. I need a monitor today. "
                "I prefer short answers for this one."
            ),
        },
    }
}


def _keep_warm(interval_seconds: int = 10):
    """Run a tiny prediction every few seconds.

    On this 8 GB machine macOS compresses/swaps out an idle Laya process, so the first message
    after ~45 s of silence took 4-8 s to classify (0.2 s when warm). Touching the model keeps
    its memory resident.
    """
    while True:
        time.sleep(interval_seconds)
        try:
            agent.predict("hello", QUESTIONS)
        except Exception:
            pass


threading.Thread(target=_keep_warm, daemon=True).start()


class DecisionRequest(BaseModel):
    message: str
    history: Optional[List[Dict[str, str]]] = None


@app.get("/health")
def health():
    return {"status": "UP"}


@app.post("/decide")
def decide(request: DecisionRequest):
    state = request.message
    if request.history:
        state = [*request.history, {"role": "user", "content": request.message}]
    return _predict_route(state)


@app.post("/decide-memory")
def decide_memory(request: DecisionRequest):
    return _predict(request.message, MEMORY_QUESTIONS, "save")


def _predict_route(state):
    try:
        result = agent.predict(state, QUESTIONS)
        answers = result["answers"]
        model_ans = answers["model"]
        comp_ans = answers["complexity"]

        p_cloud = float(model_ans.get("probabilities", {}).get("CLOUD", 0.0))
        p_complex = float(comp_ans.get("probabilities", {}).get("COMPLEX", 0.0))
        blended_cloud = round(0.65 * p_cloud + 0.35 * p_complex, 4)
        blended_local = round(1.0 - blended_cloud, 4)

        return {
            "choice": "CLOUD" if blended_cloud >= 0.5 else "LOCAL",
            "probabilities": {"LOCAL": blended_local, "CLOUD": blended_cloud},
            "confidence": model_ans.get("confidence"),
            "model": result.get("model"),
        }
    except Exception as e:
        raise HTTPException(
            status_code=500,
            detail=f"Laya decision failed: {str(e)}",
        )


def _predict(message: str, questions: dict, key: str):
    try:
        result = agent.predict(message, questions)

        answer = result["answers"][key]

        return {
            "choice": answer["choice"],
            "probabilities": answer.get("probabilities", {}),
            "confidence": answer.get("confidence"),
            "model": result.get("model")
        }

    except Exception as e:
        raise HTTPException(
            status_code=500,
            detail=f"Laya decision failed: {str(e)}"
        )
