"""Run the browser suites against a private, short-lived loopback build."""

import argparse
import os
import secrets
import shutil
import socket
import subprocess
import tempfile
import time
from pathlib import Path
from urllib.request import ProxyHandler, build_opener

ROOT = Path(__file__).resolve().parents[1]
HIDDEN = getattr(subprocess, "CREATE_NO_WINDOW", 0)


def wait_ready(service, url):
    local = build_opener(ProxyHandler({}))
    for _ in range(100):
        if service.poll() is not None:
            raise RuntimeError("Isolated calendar server exited")
        try:
            with local.open(url + "/api/v1/instance", timeout=1):
                return
        except OSError:
            time.sleep(0.05)
    raise RuntimeError("Isolated calendar server failed to start")


def verify(directory, cli, cases):
    env = {k: v for k, v in os.environ.items() if not k.startswith("TIMEPIN_")}
    server = directory / ("timepin.exe" if os.name == "nt" else "timepin")
    subprocess.run(
        ["go", "build", "-o", server, "./cmd/timepin"],
        cwd=ROOT, check=True, env=env, creationflags=HIDDEN,
    )
    # The existing avatar upload case uses a repository-relative filename.
    (directory / "docs").mkdir()
    avatar = Path("docs/android-month-widget.png")
    shutil.copyfile(ROOT / avatar, directory / avatar)
    session = "-s=tp-" + secrets.token_hex(5)

    def browser(*args):
        result = subprocess.run(
            [cli, session, *args],
            cwd=directory, capture_output=True, text=True, encoding="utf-8",
            errors="replace", timeout=100, env=env, creationflags=HIDDEN,
        )
        # The CLI can return status 0 with a failed run-code expression.
        if result.returncode or "### Error" in result.stdout or (
            args[0] == "run-code" and "### Result" not in result.stdout
        ):
            raise RuntimeError((result.stdout + result.stderr).strip() or "No CLI response")

    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        address = "127.0.0.1:" + str(sock.getsockname()[1])
    url = "http://" + address
    service = subprocess.Popen(
        [server, "-listen", address, "-db", "test.db"],
        cwd=directory, env=dict(env, TIMEPIN_REGISTRATION="open"),
        creationflags=HIDDEN,
    )
    try:
        wait_ready(service, url)
        browser("open", url, "--browser", "chrome")
        try:
            for index, path in enumerate(cases, 1):
                print(f"[{index}/{len(cases)}] {path.name}", flush=True)
                browser("run-code", "--filename", str(path))
        finally:
            browser("close")
    finally:
        service.terminate()
        service.wait(timeout=10)


def main():
    suites = {p.stem: p for p in sorted((ROOT / "scripts").glob("verify_*.cjs"))}
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--playwright-cli", default="playwright-cli", help="Installed Playwright CLI path")
    parser.add_argument("--case", choices=suites, action="append", help="Repeat to select cases by stem")
    args = parser.parse_args()
    cli = shutil.which(args.playwright_cli)
    if not cli:
        parser.error("Playwright CLI not found. See docs/web-acceptance.md.")
    cases = [suites[name] for name in args.case] if args.case else list(suites.values())
    if not cases:
        parser.error("No browser suites found")
    with tempfile.TemporaryDirectory(prefix="timepin-web-") as tmp:
        verify(Path(tmp), Path(cli).absolute(), cases)
    print(f"Passed {len(cases)} browser suites.")


if __name__ == "__main__":
    main()
