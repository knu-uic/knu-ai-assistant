"""Forward committed academic changes to connected clients, scoped by student."""
import asyncio
import logging
from collections import defaultdict
from contextlib import asynccontextmanager, suppress

from psycopg import AsyncConnection

from db.schema import DB_URL


logger = logging.getLogger(__name__)


class AcademicEvents:
    def __init__(self):
        self.subscribers: dict[str, set[asyncio.Queue]] = defaultdict(set)
        self.listener: asyncio.Task | None = None
        self.ready = asyncio.Event()

    @asynccontextmanager
    async def subscribe(self, student_id: str):
        queue = asyncio.Queue(maxsize=1)
        clients = self.subscribers[student_id]
        clients.add(queue)
        try:
            if self.listener is None or self.listener.done():
                self.ready.clear()
                self.listener = asyncio.create_task(self._listen())
            await self.ready.wait()
            yield queue
        finally:
            clients.discard(queue)
            if not clients:
                self.subscribers.pop(student_id, None)

    async def _listen(self):
        try:
            async with await AsyncConnection.connect(DB_URL, autocommit=True, connect_timeout=5) as conn:
                await conn.execute("LISTEN knu_academic_changes")
                self.ready.set()
                async for notice in conn.notifies():
                    for client in self.subscribers.get(notice.payload, ()):
                        if not client.full():
                            client.put_nowait(True)
        except asyncio.CancelledError:
            raise
        except Exception:
            logger.warning("Academic change listener disconnected", exc_info=True)
        finally:
            for clients in self.subscribers.values():
                for queue in clients:
                    if queue.full():
                        queue.get_nowait()
                    queue.put_nowait(False)
            self.ready.set()

    async def close(self):
        if self.listener is not None:
            self.listener.cancel()
            with suppress(asyncio.CancelledError):
                await self.listener
