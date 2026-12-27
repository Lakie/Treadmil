"""Open a URL in the kiosk Chromium through the DevTools HTTP endpoint on localhost.

Chromium is started with ``--remote-debugging-address=127.0.0.1 --remote-debugging-port=9222``
and a dedicated ``--user-data-dir`` (see bin/companion-session). Only the HTTP part of the
DevTools protocol is used (stdlib urllib): open a new tab with the URL, close the others.
"""

from __future__ import annotations

import json
import urllib.error
import urllib.parse
import urllib.request
from typing import Callable, Tuple

Http = Callable[[str, str], Tuple[int, str]]


def http_request(method: str, url: str) -> Tuple[int, str]:
    req = urllib.request.Request(url, method=method)
    try:
        with urllib.request.urlopen(req, timeout=3) as resp:  # noqa: S310 - localhost only
            return resp.status, resp.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as exc:
        return exc.code, ""
    except (urllib.error.URLError, OSError):
        return 0, ""


class BrowserError(Exception):
    def __init__(self, code: str) -> None:
        super().__init__(code)
        self.code = code


class Browser:
    def __init__(self, home_url: str, port: int = 9222, http: Http = http_request) -> None:
        self.home_url = home_url
        self._base = f"http://127.0.0.1:{port}"
        self._http = http

    def _pages(self) -> list:
        status, body = self._http("GET", self._base + "/json/list")
        if status != 200:
            raise BrowserError("browser_unreachable")
        try:
            items = json.loads(body)
        except ValueError as exc:
            raise BrowserError("browser_bad_reply") from exc
        return [p for p in items if isinstance(p, dict) and p.get("type") == "page"]

    def open(self, url: str) -> None:
        old = self._pages()
        status, body = self._http("PUT", self._base + "/json/new?" + urllib.parse.quote(url, safe=""))
        if status != 200:
            raise BrowserError("browser_open_failed")
        try:
            new_id = json.loads(body).get("id")
        except (ValueError, AttributeError):
            new_id = None
        for page in old:
            page_id = page.get("id")
            if isinstance(page_id, str) and page_id != new_id:
                self._http("GET", self._base + "/json/close/" + urllib.parse.quote(page_id, safe=""))

    def home(self) -> None:
        self.open(self.home_url)
