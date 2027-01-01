"""Optional host adapter inside the original Temporal game installation.
The game owns the simulation, consent, model calls and immutable snapshots.
The Java processes own all Managed Runtime state, Git and agent traffic.
"""
import argparse
import json
import os
from pathlib import Path
import subprocess
import signal
import secrets
import threading
import time
from urllib.request import urlopen

from tools import local_temporal_twin as local
from nginx_qa.temporal_twin_native import marker
from nginx_qa.temporal_twin_game import expected_physiology

TWIN = local.TWIN
BUILD = Path(__file__).resolve().parents[1] / "build"


def require(test, error):
    if not test:
        raise RuntimeError(error)


class GameHost:
    consent = local.LocalRuntime.consent
    bind_mode = local.LocalRuntime.bind_mode
    choose = local.LocalRuntime.choose

    def __init__(self, root, port):
        self.state = root
        self.port = port
        self.audit = root / "decisions"
        local.make_private_dir(self.audit)
        if not (root / "game").exists():
            local.init_game(root / "game")
        self.game = local.Game(local.game_store(root / "game"))
        self.game.ready()
        self.policy = local.policy_loader(root / "game" / "policy.json")
        self.engine = local.DecisionEngine("llm")
        repo, _ = local.task_repository(root)
        java = root / "java"
        self.config = java / "config.json"
        self.runtime = ["java", "-jar", str(BUILD / "runtime.jar")]
        if not java.exists():
            subprocess.run(self.runtime + ["setup", str(java), local.PROJECT, local.REPOSITORY,
                           "https://" + local.REMOTE + ".git", str(repo), ",".join(local.PHONES.values())], check=True)
            config = json.loads(self.config.read_bytes())
            config["port"] = port
            config["repositories"][local.REPOSITORY]["game"] = True
            self.config.write_text(json.dumps(config))
        require(json.loads(self.config.read_bytes())["port"] == port, "PORT_CHANGED")
        self.server = self.bridge = None

    def start(self):
        nonce = secrets.token_hex(24)
        self.server = subprocess.Popen(self.runtime + ["serve", str(self.config), str(self.state / "java/data")],
                                       env=dict(os.environ, QA_STARTUP_ID=nonce))
        for _ in range(100):
            require(self.server.poll() is None, "RUNTIME_START_FAILED")
            try:
                with urlopen(f"http://127.0.0.1:{self.port}/healthz", timeout=3) as response:
                    health = json.load(response)
                    require(health.get("startup_id") == nonce, "RUNTIME_PORT_IN_USE")
                    if health["ready"]:
                        break
            except OSError:
                time.sleep(.1)
        else:
            raise RuntimeError("RUNTIME_TIMEOUT")
        self.bridge = subprocess.Popen(["java", "-cp", str(BUILD / "game-client.jar"), "qa.game.GameBridge",
                                       str(self.state), str(self.port)], stdin=subprocess.PIPE,
                                       stdout=subprocess.PIPE, text=True, encoding="utf-8")

    def close(self):
        if self.bridge:
            self.bridge.stdin.close()
            self.bridge.wait(timeout=20)
            self.bridge = None
        if self.server:
            self.server.terminate()
            self.server.wait(timeout=30)
            self.server = None

    def call(self, op, **args):
        self.bridge.stdin.write(local.canonical(dict(op=op, **args)) + "\n")
        self.bridge.stdin.flush()
        response = json.loads(self.bridge.stdout.readline())
        require("ok" in response, response.get("error", "JAVA_FAILURE"))
        return response["ok"]

    def process(self, ident):
        row = self.game.get(TWIN, ident)
        if row["status"] == "applied":
            return row["result"]
        require(row["status"] in ("pending", "submitted"), "SCENARIO_BLOCKED")
        actor = row["actor"]
        require(self.consent(TWIN, actor), "CONSENT_REQUIRED")
        self.bind_mode(ident)
        expected = marker(row)
        report = expected_physiology(row["proposal"])
        require(report and local.check_calculation(expected, expected) == report, "REPORT_MISMATCH")
        binding = row["binding"]
        if binding is None:
            binding = self.call("submit", marker=expected)
            self.game.bind(TWIN, ident, binding)
        for _ in range(16):
            require(self.consent(TWIN, actor), "CONSENT_REVOKED")
            role = self.call("next", binding=binding)["role"]
            if role == "done":
                proof = self.call("verify", binding=binding, marker=expected, report=report)
                require(self.consent(TWIN, actor), "CONSENT_REVOKED")
                return self.game.apply_verified(TWIN, ident, proof)["result"]
            item = self.call("inspect", binding=binding, role=role)
            task = item["marker"]
            calculated = local.check_calculation(task, expected)
            require(calculated == report and (role == "build" or item["report"] == calculated), "REVIEW_MISMATCH")
            aid = item["aid"]
            decision = self.choose(role, aid, task, calculated, item["candidate"])
            record = local.read_json(self.audit / (local.fingerprint(role + "|" + aid) + ".json"))
            receipt = record["receipt"]
            require(receipt["mode"] == "llm" and receipt["request_sha256"] and receipt["response_sha256"],
                    "MODEL_RECEIPT_REQUIRED")
            print(role, receipt["model"], decision, receipt["reason"], flush=True)
            require(self.consent(TWIN, actor), "CONSENT_REVOKED")
            self.call("decide", binding=binding, role=role, aid=aid, decision=decision,
                      candidate=item["candidate"], reason=receipt["reason"], report=calculated)
        raise RuntimeError("REWORK_BUDGET")

    def course(self, output):
        actual = self.game.store.head(TWIN, "actual")
        base = actual["id"]
        evidence = {"actual":base, "transitions":[], "model":self.engine.models}
        def save():
            evidence["decisions"] = [local.read_json(p) for p in sorted(self.audit.glob("*.json"))
                                     if not p.name.endswith(("-mode.json", "-author.json"))]
            output.write_text(json.dumps(evidence, indent=2))
        try:
            for i in range(1,10):
                scenario = self.game.propose_development(TWIN, "player", {"request_id":f"course-{i}", "base":base})
                result = self.process(scenario["id"])
                base = result["snapshot"]
                stage = self.game.development_info(TWIN, base)["current"]["id"]
                require(self.game.physiology_for_snapshot(TWIN,base)["model"]=="physiology-coupled-v3","V3_REQUIRED")
                evidence["transitions"].append(dict(stage=stage, **result))
                print("Applied", i, stage, flush=True)
                save()
                if i == 4:
                    self.close()
                    self.start()
            require(stage == "adult", "ADULT_REQUIRED")
            correction = local.author_correction(self, "player", {"request_id":"author-1","base":base,"node":"heart"})
            evidence["author"] = correction["receipt"]
            evidence["correction"] = self.process(correction["scenario"])
            require(self.game.store.head(TWIN,"actual")==actual,"ACTUAL_CHANGED")
            save()
            for role in local.PHONES.keys() - {"coordinator"}:
                require(sum(x["binding"]["role"] == role and x["receipt"]["decision"] == "APPROVE"
                            for x in evidence["decisions"]) >= 10,"MISSING_MODEL_RECEIPTS")
            decisions = evidence["decisions"]
            require(len({row["binding"]["assignment_sha256"] for row in decisions}) == len(decisions),
                    "DUPLICATE_ASSIGNMENT")
            require(all(len(row["receipt"][field]) == 64 for row in decisions
                        for field in ("request_sha256", "response_sha256")), "INVALID_RECEIPT")
            evidence["complete"] = True
            print("Verified", len(decisions), "assignment decisions and an author response. Actual unchanged.", flush=True)
        finally:
            save()

    def application(self):
        import asyncio
        from fastapi import Request
        from nginx_qa.temporal_twin import TwinError
        from nginx_qa.temporal_twin_http import request_body
        app = local.create_app(self.game.store, self.policy, self.game)
        lock = threading.Lock()
        self.error = None

        @app.get("/local-runtime/status")
        async def status():
            active = self.engine.active_review
            return dict(mode="llm", models=self.engine.models, independent_model_provenance=False,
                        last_error=self.error, last_transport_failure=self.engine.last_transport_failure,
                        active_model_role=active[0] if active else None,
                        model_call_seconds=int(time.monotonic()-active[1]) if active else None)

        @app.post("/local-runtime/author")
        async def author(request: Request):
            actor, _ = self.policy().authenticate(request.headers.get("authorization"), TWIN, {"player"})
            body = await request_body(request)

            def perform():
                if not lock.acquire(blocking=False):
                    raise TwinError("LOCAL_AUTHOR_BUSY", 409)
                try:
                    return local.author_correction(self, actor, body)
                except local.LocalError as exc:
                    raise TwinError(str(exc), 409) from None
                finally:
                    lock.release()

            return await asyncio.to_thread(perform)

        return app

    def serve(self):
        import uvicorn
        app = self.application()
        stop = threading.Event()
        def worker():
            while not stop.wait(2):
                for row in self.game.list(TWIN):
                    if row["status"] in ("pending","submitted"):
                        try:
                            self.process(row["id"])
                            self.error = None
                        except Exception as exc:
                            code = str(exc) if isinstance(exc, (RuntimeError, local.LocalError)) else ""
                            self.error = code if code.isascii() and code.replace("_", "").isalnum() and len(code)<80 else "SCENARIO_PENDING"
                            print("Pending scenario", self.error, flush=True)
                        break
        thread = threading.Thread(target=worker)
        thread.start()
        try:
            uvicorn.run(app,
                        host="127.0.0.1",port=9081,access_log=False)
        finally:
            stop.set()
            thread.join()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=["serve","course"])
    parser.add_argument("state",type=Path)
    parser.add_argument("--port",type=int,default=9080)
    parser.add_argument("--output",type=Path,default=Path("evidence.json"))
    args = parser.parse_args()
    os.umask(0o077)
    import fcntl
    local.make_private_dir(args.state.resolve())
    lock = (args.state.resolve() / "game-host.lock").open("a")
    fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    def terminate(*_):
        raise SystemExit(0)

    signal.signal(signal.SIGTERM, terminate)
    host = GameHost(args.state.resolve(),args.port)
    try:
        host.start()
        host.course(args.output) if args.mode == "course" else host.serve()
    finally:
        host.close()
