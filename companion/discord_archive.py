"""Read thread metadata through the launch profile's already connected Discord bot."""

import asyncio
import re
from time import monotonic


def _channels(adapter):
    # Match Hermes's channel directory: use the running adapter's client,
    # never bootstrap a second login or resolve a token in the Webapp.
    client = adapter._client
    if not client or not client.is_ready():
        return {}
    allowed = adapter._get_allowed_channels()
    ignored = adapter._get_ignored_channels()
    if "*" in ignored:
        return {}
    if not allowed or "*" in allowed:
        allowed = allowed | adapter._discord_free_response_channels()
        home = adapter.config.home_channel
        if home:
            allowed = allowed | {str(home.chat_id)}
    channels = {}
    for key in sorted(allowed - ignored):
        if not re.fullmatch(r"[1-9][0-9]{0,19}", key):
            continue
        channel = client.get_channel(int(key))
        if (channel and str(channel.id) == key and hasattr(channel, "archived_threads")
                and not {channel.name, "#" + channel.name} & ignored):
            channels[channel.id] = channel
    return channels


class DiscordArchive:
    def __init__(self, authority):
        self._authority = authority
        self._lock = asyncio.Lock()
        self._expires = 0
        self._scope = None
        self._cache = {}

    async def statuses(self, known):
        if not known:
            return {}
        async with self._lock:
            try:
                from gateway.config import Platform

                adapter = self._authority.runner.adapters.get(Platform.DISCORD)
                if not adapter:
                    return {}
                channels = _channels(adapter)
                ignored = adapter._get_ignored_channels()
                known = known - ignored
                scope = (id(adapter._client), frozenset(channels), frozenset(ignored))
            except Exception:
                # Optional adapter absent, disconnected or incompatible.
                return {}
            if self._scope != scope or monotonic() >= self._expires:
                result = {}
                try:
                    async with asyncio.timeout(3):
                        await self._list(channels, known, result)
                except Exception:
                    # Never surface bot exceptions. Cache only confirmed hits,
                    # even after a timeout, to prevent a request per refresh.
                    pass
                self._cache = result
                self._scope = scope
                self._expires = monotonic() + 60
            return {key: value for key, value in self._cache.items() if key in known}

    @staticmethod
    async def _list(channels, known, result):
        # discord.py owns rate-limit waits and archive timestamp pagination.
        for guild in {ch.guild.id: ch.guild for ch in channels.values()}.values():
            try:
                for thread in await guild.active_threads():
                    if (thread.parent_id in channels and str(thread.id) in known
                            and thread.archived is False):
                        result[str(thread.id)] = False
            except Exception as error:
                if getattr(error, "status", None) not in (403, 404):
                    raise
        for channel in channels.values():
            if len(result) == len(known):
                break
            try:
                async for thread in channel.archived_threads(limit=1000):
                    if (thread.parent_id == channel.id and str(thread.id) in known
                            and thread.archived is True):
                        result[str(thread.id)] = True
                        if len(result) == len(known):
                            return
            except Exception as error:
                if getattr(error, "status", None) not in (403, 404):
                    raise
