"""Run both Shii Gateway listeners in one process."""

from __future__ import annotations

import asyncio
import logging

import uvicorn

from .app import admin_app, internal_app, public_app, settings


def main() -> None:
    logging.basicConfig(
        level=logging.INFO,
        format="%(asctime)s %(levelname)s %(name)s: %(message)s",
    )
    public_config = uvicorn.Config(
        public_app,
        host=settings.public_host,
        port=settings.public_port,
        log_level="info",
        access_log=True,
    )
    internal_config = uvicorn.Config(
        internal_app,
        host=settings.internal_host,
        port=settings.internal_port,
        log_level="info",
        access_log=False,
    )
    admin_config = uvicorn.Config(
        admin_app,
        host=settings.admin_host,
        port=settings.admin_port,
        log_level="info",
        access_log=False,
    )

    async def serve() -> None:
        public_server = uvicorn.Server(public_config)
        internal_server = uvicorn.Server(internal_config)
        admin_server = uvicorn.Server(admin_config)
        await asyncio.gather(public_server.serve(), internal_server.serve(), admin_server.serve())

    asyncio.run(serve())


if __name__ == "__main__":
    main()
