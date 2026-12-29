"""Read thread metadata through the launch profile's already connected Discord bot."""

import asyncio
import re
from time import monotonic

_WAIT_SECONDS = 3


def _channels(adapter, known, ignored):
    # Match Hermes's channel directory: use the running adapter's client,
    # never bootstrap a second login or resolve a token in the Webapp.
    client = adapter._client
    if not client or not client.is_ready():
        return {}
    allowed = set(adapter._get_allowed_channels())
    if "*" in ignored:
        return {}
    unrestricted = not allowed or "*" in allowed
    if unrestricted:
        allowed.update(adapter._discord_free_response_channels())
        # A restart evicts archived threads from the gateway cache. Use
        # persisted parents as hints, never as authority to bypass a list.
        for key in known:
            if key in ignored or not re.fullmatch(r"[1-9][0-9]{0,19}", key):
                continue
            parent = known.get(key) if isinstance(known, dict) else None
            if not parent or str(parent) == key:
                cached = client.get_channel(int(key))
                if cached and str(cached.id) == key:
                    parent = getattr(cached, "parent_id", None)
            if parent:
                allowed.add(str(parent))
        home = adapter.config.home_channel
        if home:
            allowed.add(str(home.chat_id))
    channels = {}
    guilds = {}
    for key in sorted(allowed - ignored):
        if not re.fullmatch(r"[1-9][0-9]{0,19}", key):
            continue
        channel = client.get_channel(int(key))
        if channel and str(channel.id) == key and hasattr(channel, "guild"):
            channels[channel.id] = channel
            guilds[channel.guild.id] = channel.guild
    # Parent IDs can be missing from older history. Discover sibling channels
    # only in the workspace's own guilds, not every server the bot has joined.
    if unrestricted:
        for guild in guilds.values():
            for channel in getattr(guild, "channels", ()):
                channels[channel.id] = channel
    readable = {}
    for channel in channels.values():
        if not hasattr(channel, "archived_threads") or {str(channel.id), channel.name, "#" + channel.name} & ignored:
            continue
        member = getattr(channel.guild, "me", None)
        if member and hasattr(channel, "permissions_for"):
            permissions = channel.permissions_for(member)
            if not permissions.view_channel or not permissions.read_message_history:
                continue
        readable[channel.id] = channel
    return readable


async def _archived(channel):
    # Bound each iterator so a non-advancing cursor can't loop forever.
    # discord.py requests pages of 100 and accepts a datetime for before.
    before = None
    while True:
        options = {"before": before} if before else {}
        count = 0
        async for thread in channel.archived_threads(limit=1000, **options):
            yield thread
            count += 1
        if count < 1000:
            return
        cursor = thread.archive_timestamp
        if before is not None and cursor >= before:
            return
        before = cursor


class DiscordArchive:
    def __init__(self, authority):
        self._authority = authority
        self._lock = asyncio.Lock()
        self._scan = None
        self._expires = 0
        self._scope = None
        self._cache = {}
        self.names = {}

    async def close(self):
        async with self._lock:
            if self._scan is not None:
                self._scan.cancel()
                await asyncio.gather(self._scan, return_exceptions=True)
                self._scan = None
            self.names = {}
            self._cache = {}

    async def statuses(self, known):
        """Accept a set of thread IDs or a dict of thread ID to parent ID or None."""
        async with self._lock:
            self.names = {}
            if not known:
                return {}
            try:
                from gateway.config import Platform

                adapter = self._authority.runner.adapters.get(Platform.DISCORD)
                if not adapter:
                    return {}
                ignored = adapter._get_ignored_channels()
                channels = _channels(adapter, known, ignored)
                known = set(known) - ignored
                scope = (id(adapter._client), frozenset(channels), frozenset(ignored))
            except Exception:
                # Optional adapter absent, disconnected or incompatible.
                return {}
            if (self._scan is None or self._scope != scope
                    or (self._scan.done() and monotonic() >= self._expires)):
                if self._scan is not None:
                    self._scan.cancel()
                if self._scope != scope:
                    self._cache = {}
                self._scope = scope
                # Publish progressive results only on a cold start. Keep the
                # previous list during pagination when the scope is unchanged.
                result = {} if self._cache else self._cache
                self._scan = asyncio.create_task(self._refresh(adapter._client, channels, known, result, ignored))
                # Bound the first response, not the scan. Refreshes during a
                # rate-limit wait read confirmed hits without restarting it.
                await asyncio.wait({self._scan}, timeout=_WAIT_SECONDS)
            hits = {key: value for key, value in self._cache.items() if key in known}
            self.names = {key: name for key, (_, name) in hits.items() if name}
            return {key: archived for key, (archived, _) in hits.items()}

    async def _refresh(self, client, channels, known, result, ignored):
        try:
            if known:
                await self._list(client, channels, known, result, ignored)
        except Exception:
            # Optional bot metadata must not surface adapter exceptions.
            pass
        if self._scan is asyncio.current_task():
            self._cache = result
            self._expires = monotonic() + 60

    @staticmethod
    async def _list(client, channels, known, result, ignored):
        def record(thread):
            name = getattr(thread, "name", None)
            if not isinstance(name, str):
                name = None
            if name and {name, "#" + name} & ignored:
                return
            result[str(thread.id)] = (thread.archived, name)

        # discord.py owns rate-limit waits and archive timestamp pagination.
        for guild in {ch.guild.id: ch.guild for ch in channels.values()}.values():
            try:
                for thread in await guild.active_threads():
                    if (thread.parent_id in channels and str(thread.id) in known
                            and thread.archived is False):
                        record(thread)
            except Exception:
                # Missing metadata is unknown. Keep hits and try the next source.
                continue
        for channel in channels.values():
            if len(result) == len(known):
                break
            try:
                async for thread in _archived(channel):
                    if (thread.parent_id == channel.id and str(thread.id) in known
                            and thread.archived is True):
                        record(thread)
                        if len(result) == len(known):
                            return
            except Exception:
                # Missing metadata is unknown. Keep hits and try the next source.
                continue
        # Public archives omit private threads. Resolve a small remainder by
        # exact known ID, never a per-chat crawl if a whole page is missing.
        missing = known - result.keys()
        if channels and 0 < len(missing) <= 8:
            for key in sorted(missing):
                if not re.fullmatch(r"[1-9][0-9]{0,19}", key):
                    continue
                try:
                    thread = await client.fetch_channel(int(key))
                    if (str(thread.id) == key and thread.parent_id in channels
                            and isinstance(thread.archived, bool)):
                        record(thread)
                except Exception:
                    continue