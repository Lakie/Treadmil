"""Entry point: ``python3 -m companion_control`` (configured by /etc/companion/companion.conf)."""

from __future__ import annotations

import asyncio
import logging
import os
import signal

from .audio import AudioRouter
from .browser import Browser
from .server import ControlServer, ServerConfig
from .uinput import create_keyboard, create_touchscreen


def _env_int(name: str, default: int) -> int:
    value = os.environ.get(name, "").strip()
    return int(value) if value else default


def config_from_env() -> ServerConfig:
    return ServerConfig(
        host=os.environ.get("COMPANION_LISTEN", "192.168.77.2"),
        port=_env_int("COMPANION_CONTROL_PORT", 5601),
        width=_env_int("COMPANION_WIDTH", 1280),
        height=_env_int("COMPANION_HEIGHT", 720),
        stream_port=_env_int("COMPANION_STREAM_PORT", 5600),
        audio_codec=os.environ.get("COMPANION_AUDIO_CODEC", "opus"),
        token=os.environ.get("COMPANION_TOKEN", "").strip(),
    )


async def _main() -> None:
    config = config_from_env()
    touch = create_touchscreen(config.width, config.height)
    keys = create_keyboard()
    browser = Browser(os.environ.get("COMPANION_HOME_URL", "https://www.youtube.com/"),
                      _env_int("COMPANION_CDP_PORT", 9222))
    server = ControlServer(config, touch, keys, AudioRouter(), browser)
    loop = asyncio.get_running_loop()
    stop = asyncio.Event()
    for sig in (signal.SIGTERM, signal.SIGINT):
        loop.add_signal_handler(sig, stop.set)
    await server.start()
    logging.info("control listening on %s:%d", config.host, server.port)
    try:
        await stop.wait()
    finally:
        await server.stop()
        touch.close()
        keys.close()


def main() -> None:
    logging.basicConfig(level=os.environ.get("COMPANION_LOG_LEVEL", "INFO"),
                        format="%(levelname)s %(name)s: %(message)s")
    asyncio.run(_main())


if __name__ == "__main__":
    main()
